package io.duckpanel

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.File
import java.util.UUID

internal fun saveCrash(
    directory: File,
    event: JsonObject,
    items: List<HeldAttachment>,
) {
    directory.mkdirs()
    val name = UUID.randomUUID()
    val temp = directory.resolve("$name.tmp")
    val written = mutableListOf(temp)
    try {
        val entries =
            items.map { item ->
                val id = UUID.randomUUID().toString()
                val file = directory.resolve("$id.bin")
                written.add(file)
                file.writeBytes(item.bytes)
                buildJsonObject {
                    put("id", id)
                    put("kind", item.kind)
                    put("type", item.type)
                }
            }
        val manifest =
            buildJsonObject {
                put("event", event)
                put("captured_at", items.first().capturedAt)
                put("items", JsonArray(entries))
            }
        temp.writeText(manifest.toString())
        check(temp.renameTo(directory.resolve("$name.json")))
    } catch (_: Throwable) {
        written.forEach { it.delete() }
    }
}

internal fun Attachments.recover(
    directory: File,
    queue: DeliveryQueue,
    optedOut: Boolean,
) {
    val files = directory.listFiles() ?: return
    if (!optedOut) {
        for (file in files) {
            if (file.extension == "json") runCatching { recoverManifest(file, queue) }.getOrElse { Unit }
        }
    }
    files.forEach { it.delete() }
}

private fun Attachments.recoverManifest(
    file: File,
    queue: DeliveryQueue,
) {
    val data = Json.parseToJsonElement(file.readText()).jsonObject
    val time = data.getValue("captured_at").jsonPrimitive.long
    val now = System.currentTimeMillis()
    if (time > now || time <= now - 86400000L) return
    val event = data.getValue("event").jsonObject
    val index = queue.events.indexOf(event)
    val batchIndex = if (index >= 0) -1 else queue.batches.indexOfFirst { event in it.body.getValue("events").jsonArray }
    if (index < 0 && batchIndex < 0) return

    val added = mutableMapOf<String, HeldAttachment>()
    for (entry in data.getValue("items").jsonArray) {
        val item = entry.jsonObject
        val id = item.getValue("id").jsonPrimitive.content
        if (UUID.fromString(id).toString() != id || id in held || id in added) continue
        val kind = item.getValue("kind").jsonPrimitive.content
        val type = item.getValue("type").jsonPrimitive.content
        val enabled =
            when (kind) {
                "screenshot" -> options.attachScreenshot && type in listOf("image/jpeg", "image/png", "image/webp")
                "log" -> options.attachLogs && type == "text/plain"
                else -> false
            }
        if (!enabled) continue
        val bin = file.resolveSibling("$id.bin")
        if (!bin.isFile || bin.length() > 307200) continue
        val bytes = bin.readBytes()
        if (canHold(bytes.size, added.values)) added[id] = HeldAttachment(kind, type, bytes, time)
    }
    if (added.isEmpty()) return
    val props = listedReport(event.getValue("props").jsonObject, added)
    if (props.toString().encodeToByteArray().size > 65536) return
    val listed = JsonObject(event + ("props" to props))
    if (index >= 0) {
        queue.events[index] = listed
    } else {
        val body = queue.batches[batchIndex].body
        val events = body.getValue("events").jsonArray.toMutableList()
        events[events.indexOf(event)] = listed
        queue.batches[batchIndex] = Batch(JsonObject(body + ("events" to JsonArray(events))))
    }
    held.putAll(added)
}
