@file:OptIn(DuckpanelInternal::class)

package io.duckpanel

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.GZIPOutputStream

enum class AttachOn { UNHANDLED, ALL }

class AttachmentInfo internal constructor(
    val kind: String,
    val screenName: String?,
    val errorType: String,
    val handled: Boolean,
    val fatal: Boolean,
    val lines: MutableList<String>?,
)

@DuckpanelInternal
interface AttachmentSource {
    @JvmSynthetic fun screenshot(mask: Boolean): Screenshot?

    @JvmSynthetic fun log(): List<String>?
}

@DuckpanelInternal
class Screenshot(
    @get:JvmSynthetic val contentType: String,
    @get:JvmSynthetic val encode: (retry: Boolean) -> ByteArray?,
)

internal class HeldAttachment(
    val kind: String,
    val type: String,
    val bytes: ByteArray,
    val capturedAt: Long,
    var attempts: Int = 0,
    var due: Long = 0,
    var token: String? = null,
) {
    fun expired(now: Long) = now - capturedAt >= 86400000L

    fun retry(
        status: Int,
        now: Long,
    ): Boolean {
        if (!retryable(status) || attempts >= 5 || expired(now)) return false
        due = minOf(retryDue(attempts - 1, now), capturedAt + 86400000L)
        return true
    }
}

private fun String.matchesGlob(pattern: String): Boolean {
    val parts = pattern.split('*')
    if (parts.size == 1) return this == pattern
    if (!startsWith(parts.first()) || !endsWith(parts.last())) return false
    var start = parts.first().length
    for (i in 1 until parts.lastIndex) {
        val found = indexOf(parts[i], start)
        if (found < 0) return false
        start = found + parts[i].length
    }
    return start <= length - parts.last().length
}

private fun cappedLines(lines: List<String>): MutableList<String> {
    val result = mutableListOf<String>()
    var remaining = 262144
    for (line in lines.takeLast(500).asReversed()) {
        // One extra character lets us detect a split UTF-8 sequence at the byte limit.
        val bytes = line.take(2049).encodeToByteArray()
        var end = minOf(bytes.size, 2048)
        while (end < bytes.size && bytes[end].toInt() and 0xc0 == 0x80) end--
        if (end > remaining) break
        result.add(bytes.decodeToString(0, end))
        remaining -= end + 1
    }
    result.reverse()
    return result
}

internal fun fitsAttachments(
    items: Collection<HeldAttachment>,
    size: Int,
) = items.size < 10 && items.sumOf { it.bytes.size } + size <= 5242880

internal class Attachments(
    val options: DuckpanelOptions,
) {
    val held = mutableMapOf<String, HeldAttachment>()
    private var lastShot = Double.NEGATIVE_INFINITY

    @Volatile var source: AttachmentSource? = null

    private fun ids(event: JsonObject): List<String> {
        val props = event["props"] as? JsonObject ?: return emptyList()
        val entries = props["\$attachments"] as? JsonArray ?: return emptyList()
        return entries.mapNotNull { ((it as? JsonObject)?.get("id") as? JsonPrimitive)?.content }
    }

    private fun ids(batch: Batch) = (batch.body["events"] as JsonArray).flatMap { if (it is JsonObject) ids(it) else emptyList() }

    fun sweep(queue: DeliveryQueue) {
        if (held.isEmpty()) return
        val live = queue.events.flatMapTo(mutableSetOf()) { ids(it) }
        queue.batches.flatMapTo(live) { ids(it) }
        held.entries.removeAll { it.value.token == null && it.key !in live }
    }

    fun answer(
        batch: Batch,
        body: String,
    ) {
        if (held.isEmpty()) return
        val entries = runCatching { (Json.parseToJsonElement(body) as? JsonObject)?.get("attachments") as? JsonArray }.getOrNull()
        val requested = mutableMapOf<String, String>()
        entries?.forEach {
            val entry = it as? JsonObject ?: return@forEach
            val id = entry["id"] as? JsonPrimitive ?: return@forEach
            val token = entry["token"] as? JsonPrimitive ?: return@forEach
            if (id.isString && token.isString && token.content.isNotEmpty() && token.content.none { c -> c.isISOControl() }) {
                requested[id.content] = token.content
            }
        }
        for (id in ids(batch)) {
            val item = held[id] ?: continue
            item.token = requested[id]
            if (item.token == null) held.remove(id)
        }
    }

    fun canHold(
        size: Int,
        pending: Collection<HeldAttachment> = emptyList(),
    ) = fitsAttachments(held.values + pending, size)

    fun plan(
        report: JsonObject,
        currentScreen: String?,
        now: Double,
    ): List<AttachmentInfo> {
        if (report["\$mechanism"] != JsonPrimitive("exception")) return emptyList()

        fun flag(key: String) = (report[key] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
        val handled = flag("\$handled") ?: return emptyList()
        val fatal = flag("\$fatal") ?: return emptyList()
        if (handled && !fatal && options.attachOn != AttachOn.ALL) return emptyList()
        if (held.size >= 10) return emptyList()
        val screen = (report["\$screen_name"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val type = (report["\$error_type"] as? JsonPrimitive)?.takeIf { it.isString } ?: return emptyList()
        return buildList {
            if (options.attachScreenshot &&
                now - lastShot >= 2000 &&
                options.noScreenshotOn.none { currentScreen == null || currentScreen.matchesGlob(it) }
            ) {
                lastShot = now
                add(AttachmentInfo("screenshot", screen, type.content, handled, fatal, null))
            }
            if (options.attachLogs) add(AttachmentInfo("log", screen, type.content, handled, fatal, mutableListOf()))
        }
    }

    fun capture(
        info: AttachmentInfo,
        time: Long,
    ): HeldAttachment? =
        runCatching {
            if (info.lines != null) {
                info.lines.addAll(cappedLines(source?.log() ?: return null))
                if (options.beforeAttachment?.invoke(info) == false) return null
                val text = cappedLines(info.lines).joinToString("\n")
                if (text.isEmpty()) return null
                val buffer = ByteArrayOutputStream()
                GZIPOutputStream(buffer).use { it.write(text.encodeToByteArray()) }
                return HeldAttachment("log", "text/plain", buffer.toByteArray(), time)
            }
            if (options.beforeAttachment?.invoke(info) == false) return null
            val shot = source?.screenshot(options.mask) ?: return null
            val first = shot.encode(false) ?: return null
            val bytes = if (first.size <= 307200) first else shot.encode(true) ?: return null
            if (bytes.size > 307200 || shot.contentType !in listOf("image/jpeg", "image/png", "image/webp")) return null
            HeldAttachment(info.kind, shot.contentType, bytes, time)
        }.getOrNull()

    fun list(
        items: List<HeldAttachment>,
        report: JsonObject,
        automatic: JsonObject,
        registered: JsonObject,
    ): JsonObject? {
        val added = mutableMapOf<String, HeldAttachment>()
        for (item in items) {
            if (canHold(item.bytes.size, added.values)) added[UUID.randomUUID().toString()] = item
        }
        if (added.isEmpty()) return null
        val listed = listedReport(report, added)
        val fitted = fitReport(listed, automatic, registered) ?: return null
        held.putAll(added)
        return fitted
    }
}

internal fun listedReport(
    report: JsonObject,
    added: Map<String, HeldAttachment>,
): JsonObject {
    val entries =
        added.map { (id, item) ->
            buildJsonObject {
                put("id", id)
                put("kind", item.kind)
                put("bytes", item.bytes.size)
            }
        }
    return JsonObject(report + ("\$attachments" to JsonArray(entries)))
}
