@file:OptIn(DuckpanelInternal::class)

package io.duckpanel

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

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
)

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

internal class Attachments(
    private val options: DuckpanelOptions,
) {
    val held = mutableMapOf<String, HeldAttachment>()
    private var lastShot = Double.NEGATIVE_INFINITY

    @Volatile var source: AttachmentSource? = null

    fun canHold(size: Int) = held.size < 10 && held.values.sumOf { it.bytes.size } + size <= 5242880

    fun plan(
        report: JsonObject,
        currentScreen: String?,
        now: Double,
    ): AttachmentInfo? {
        if (report["\$mechanism"] != JsonPrimitive("exception")) return null

        fun flag(key: String) = (report[key] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
        val handled = flag("\$handled") ?: return null
        val fatal = flag("\$fatal") ?: return null
        if (handled && !fatal && options.attachOn != AttachOn.ALL) return null
        if (!options.attachScreenshot || held.size >= 10 || now - lastShot < 2000) return null
        val screen = (report["\$screen_name"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (options.noScreenshotOn.any { currentScreen == null || currentScreen.matchesGlob(it) }) return null
        val type = (report["\$error_type"] as? JsonPrimitive)?.takeIf { it.isString } ?: return null
        lastShot = now
        return AttachmentInfo("screenshot", screen, type.content, handled, fatal, null)
    }

    fun capture(
        info: AttachmentInfo,
        time: Long,
    ): HeldAttachment? =
        runCatching {
            if (options.beforeAttachment?.invoke(info) == false) return null
            val shot = source?.screenshot(options.mask) ?: return null
            val first = shot.encode(false) ?: return null
            val bytes = if (first.size <= 307200) first else shot.encode(true) ?: return null
            if (bytes.size > 307200 || shot.contentType !in listOf("image/jpeg", "image/png", "image/webp")) return null
            HeldAttachment(info.kind, shot.contentType, bytes, time)
        }.getOrNull()

    fun list(
        item: HeldAttachment,
        report: JsonObject,
        automatic: JsonObject,
        registered: JsonObject,
    ): JsonObject? {
        if (!canHold(item.bytes.size)) return null
        val id = UUID.randomUUID().toString()
        val entry =
            buildJsonObject {
                put("id", id)
                put("kind", item.kind)
                put("bytes", item.bytes.size)
            }
        val listed = JsonObject(report + ("\$attachments" to JsonArray(listOf(entry))))
        val fitted = fitReport(listed, automatic, registered) ?: return null
        held[id] = item
        return fitted
    }
}
