package io.duckpanel

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import java.util.Calendar
import java.util.Date
import java.util.GregorianCalendar
import java.util.TimeZone

private const val MAX_DAYS = 3650
private const val TTL_WARNING =
    "duckpanel: ttl must be { months, weeks, days } in whole numbers, adding up to 1 to 3650 days; ignored"

internal data class Ttl(
    val months: Int,
    val weeks: Int,
    val days: Int,
) {
    fun daysAt(time: Long): Int {
        if (months == 0) return weeks * 7 + days
        val calendar = GregorianCalendar(TimeZone.getTimeZone("UTC"))
        calendar.gregorianChange = Date(Long.MIN_VALUE)
        calendar.timeInMillis = time
        calendar.add(Calendar.MONTH, months)
        return ((calendar.timeInMillis - time) / 86400000L).toInt() + weeks * 7 + days
    }

    fun eventDays(time: Long): Int = daysAt(time).coerceIn(1, MAX_DAYS)
}

internal fun parseTtl(raw: JsonElement): Ttl? {
    if (raw !is JsonObject || raw.isEmpty()) return null
    val parts =
        raw.mapValues { (key, value) ->
            if (key !in setOf("months", "weeks", "days") || value !is JsonPrimitive || value.isString) return null
            val number = value.doubleOrNull ?: return null
            if (number !in 0.0..MAX_DAYS.toDouble() || number % 1 != 0.0) return null
            number.toInt()
        }
    return Ttl(parts["months"] ?: 0, parts["weeks"] ?: 0, parts["days"] ?: 0)
}

internal fun validTtl(
    raw: JsonElement?,
    now: Long,
    warn: (String) -> Unit,
): Ttl? {
    if (raw == null) return null
    val ttl = parseTtl(raw)
    if (ttl != null && ttl.daysAt(now) in 1..MAX_DAYS) return ttl
    warn(TTL_WARNING)
    return null
}

fun ttlDays(
    raw: JsonElement,
    timeMs: Long,
): Int? = parseTtl(raw)?.daysAt(timeMs)
