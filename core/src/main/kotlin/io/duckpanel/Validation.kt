package io.duckpanel

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

internal val RESERVED_EVENTS: Set<String> =
    setOf(
        "\$frustration",
        "\$group_set",
        "\$error",
        "\$timing",
        "\$app_start",
        "\$screen_load",
        "\$web_vitals",
        "\$hang",
        "\$frame_stats",
        "\$network_stats",
    )

internal val RESERVED_PROPERTIES =
    setOf("\$session_start", "\$groups", "\$referrer_host", "\$utm_source", "\$utm_medium", "\$utm_campaign", "\$utm_term", "\$utm_content")

internal fun validTrack(
    event: String,
    props: JsonObject,
    warn: (String) -> Unit,
): Boolean {
    if (event in RESERVED_EVENTS) {
        val kind = if (event == "\$error") "report" else "event"
        warn("duckpanel: $event is the SDK's own $kind name, ignored")
        return false
    }
    return validEvent(event, props, warn)
}

internal fun validEvent(
    event: String,
    props: JsonObject,
    warn: (String) -> Unit,
): Boolean {
    val reason =
        when {
            event.codePointCount(0, event.length) !in 1..255 -> "event name must contain 1 to 255 characters"
            props.size > 255 -> "event exceeds 255 properties"
            props.values.any { !validValue(it, 3) } -> "property exceeds depth 3 or contains an invalid number"
            props.values.any { it.toString().encodeToByteArray().size > 8192 } -> "property exceeds 8192 bytes"
            else -> return true
        }
    warn("duckpanel: $reason, ignored")
    return false
}

internal fun validValue(
    value: JsonElement,
    remaining: Int,
): Boolean =
    when (value) {
        is JsonArray -> remaining > 0 && value.all { validValue(it, remaining - 1) }
        is JsonObject -> remaining > 0 && value.values.all { validValue(it, remaining - 1) }
        is JsonPrimitive -> value is JsonNull || value.isString || value.booleanOrNull != null || value.doubleOrNull?.isFinite() == true
    }
