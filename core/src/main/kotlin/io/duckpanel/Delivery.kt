package io.duckpanel

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.GZIPOutputStream
import kotlin.random.Random

internal class Batch(
    val body: JsonObject,
) {
    val count =
        body
            .getValue("events")
            .jsonArray.size
            .also { require(it in 1..500) }
    var attempts = 0
    var due = 0L
    val bytes by lazy {
        val buffer = ByteArrayOutputStream()
        GZIPOutputStream(buffer).use { it.write(body.toString().encodeToByteArray()) }
        buffer.toByteArray()
    }

    fun retry() {
        due = retryDue(attempts)
        attempts = minOf(9, attempts + 1)
    }
}

internal class DeliveryQueue(
    saved: JsonObject? = null,
) {
    val events = ArrayDeque<JsonObject>()
    val batches = ArrayDeque<Batch>()
    val sample = (saved?.get("sample") as? JsonPrimitive)?.doubleOrNull?.takeIf { it in 0.0..1.0 } ?: Random.nextDouble()
    var sequence = saved?.get("sequence")?.jsonPrimitive?.long ?: 0L
    private var batched = 0
    var dropped = 0
    var anonymous = saved?.get("anonymous")?.jsonPrimitive?.content ?: UUID.randomUUID().toString()
    var distinct = saved?.get("distinct")?.jsonPrimitive?.content ?: anonymous
    var groups = saved?.get("groups")?.jsonObject ?: JsonObject(emptyMap())
    var registered = saved?.get("super")?.jsonObject ?: JsonObject(emptyMap())
    var choice = saved?.get("out")?.jsonPrimitive?.boolean

    fun discard() {
        events.clear()
        batches.clear()
        batched = 0
        dropped = 0
    }

    init {
        if (saved != null) {
            events.addAll(saved.getValue("events").jsonArray.map { it.jsonObject })
            batches.addAll(saved.getValue("batches").jsonArray.map { Batch(it.jsonObject) })
            batched = batches.sumOf { it.count }
            dropped = saved.getValue("dropped").jsonPrimitive.int
        }
    }

    fun trim(cap: Int) {
        var excess = events.size + batched - cap
        while (excess > 0) {
            val lost =
                batches.removeFirstOrNull()?.also { batched -= it.count }?.count ?: run {
                    events.removeFirst()
                    1
                }
            dropped += lost
            excess -= lost
        }
    }

    fun build(limit: Int) {
        val items = List(minOf(limit, events.size)) { events.removeFirst() }
        batched += items.size
        batches.add(Batch(wireBatch(UUID.randomUUID(), items, dropped)))
        dropped = 0
    }

    fun delivered(batch: Batch) {
        if (batches.remove(batch)) batched -= batch.count
    }

    fun snapshot() =
        buildJsonObject {
            put("sample", sample)
            put("sequence", sequence)
            put("anonymous", anonymous)
            put("distinct", distinct)
            put("super", registered)
            put("groups", groups)
            choice?.let { put("out", it) }
            put("events", JsonArray(events))
            put("batches", JsonArray(batches.map { it.body }))
            put("dropped", dropped)
        }
}

internal class Storage(
    key: String,
    private val options: DuckpanelOptions,
) {
    private val directory by lazy {
        options.storageDirectory ?: run {
            val hash = MessageDigest.getInstance("SHA-256").digest(key.encodeToByteArray()).joinToString("") { "%02x".format(it) }
            File(System.getProperty("user.home"), ".duckpanel/$hash")
        }
    }
    private val cap = options.maxQueuedEvents.coerceIn(100, 100000)
    val attachmentDirectory get() = directory.resolve("attachments")
    private val file get() = directory.resolve("state.json")

    private val journal get() = directory.resolve("events.jsonl")

    private var journaling = true

    fun append(
        queue: DeliveryQueue,
        event: JsonObject,
    ) {
        if (!journaling) return
        queue.sequence++
        journal.appendText("${queue.sequence}\t$event\n")
    }

    fun read(): DeliveryQueue {
        val queue = if (!file.exists()) DeliveryQueue() else DeliveryQueue(Json.parseToJsonElement(file.readText()).jsonObject)
        if (!journal.exists()) return queue
        // A rename can succeed just before a kill prevents journal truncation.
        val records = journal.readBytes()
        val end = records.lastIndexOf('\n'.code.toByte()) + 1
        if (end < records.size && journaling) {
            // A failed snapshot must not leave the next append joined to a torn record.
            runCatching { RandomAccessFile(journal, "rw").use { it.setLength(end.toLong()) } }.onFailure {
                journaling = false
                options.warn("duckpanel: unable to truncate journal, disabling appends")
            }
        }
        for (line in records.decodeToString(endIndex = end).lineSequence()) {
            val sequence = line.substringBefore('\t').toLongOrNull() ?: continue
            if (sequence <= queue.sequence) continue
            val event = runCatching { Json.parseToJsonElement(line.substringAfter('\t')).jsonObject }.getOrNull() ?: continue
            queue.events.add(event)
            queue.distinct = event.getValue("distinct_id").jsonPrimitive.content
            queue.sequence = sequence
            queue.trim(cap)
        }
        return queue
    }

    fun save(queue: DeliveryQueue) {
        directory.mkdirs()
        val temp = File.createTempFile("state", ".tmp", directory)
        try {
            temp.writeText(queue.snapshot().toString())
            check(temp.renameTo(file))
            if (journal.exists()) check(journal.delete())
        } finally {
            temp.delete()
        }
    }
}

internal class Transport(
    private val key: String,
    private val options: DuckpanelOptions,
) {
    fun post(
        batch: Batch,
        complete: (Int, String) -> Unit,
    ) {
        kotlin.concurrent.thread(isDaemon = true, name = "duckpanel-http") {
            val result = runCatching { send("batch", batch.bytes, "application/json", null) }.getOrDefault(0 to "")
            complete(result.first, result.second)
        }
    }

    fun put(
        id: String,
        item: HeldAttachment,
        complete: (Int) -> Unit,
    ) {
        val token = checkNotNull(item.token)
        kotlin.concurrent.thread(isDaemon = true, name = "duckpanel-http") {
            complete(runCatching { send("attachments/$id", item.bytes, item.type, token).first }.getOrDefault(0))
        }
    }

    private fun send(
        path: String,
        bytes: ByteArray,
        type: String,
        token: String?,
    ): Pair<Int, String> {
        val query = URLEncoder.encode(key, "UTF-8").replace("+", "%20")
        val url = URI.create("${checkNotNull(options.endpoint)}/v1/$path?key=$query").toURL()
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = options.requestTimeout.toInt()
            connection.readTimeout = options.requestTimeout.toInt()
            connection.requestMethod = if (token == null) "POST" else "PUT"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", type)
            if (token == null) {
                connection.setRequestProperty("Content-Encoding", "gzip")
            } else {
                connection.setRequestProperty("Authorization", "Bearer $token")
            }
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
            val status = connection.responseCode.coerceAtLeast(0)
            if (token != null || status !in 200..299) return status to ""
            val body =
                runCatching {
                    connection.inputStream.use { input ->
                        val buffer = ByteArray(65536)
                        var size = 0
                        while (size < buffer.size) {
                            val count = input.read(buffer, size, buffer.size - size)
                            if (count < 0) break
                            size += count
                        }
                        buffer.decodeToString(endIndex = size, throwOnInvalidSequence = true)
                    }
                }.getOrDefault("")
            return status to body
        } finally {
            connection.disconnect()
        }
    }
}

internal fun retryDue(
    attempt: Int,
    now: Long = System.currentTimeMillis(),
): Long {
    val base = minOf(300000L, 1000L shl attempt)
    return now + (base * Random.nextDouble(0.8, 1.2)).toLong()
}

internal fun retryable(status: Int) = status == 0 || status == 429 || status in 500..599
