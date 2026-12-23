package io.duckpanel

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val REPORT_BYTES = 65536

private fun String.capped(limit: Int = 1024): String {
    val bytes = take(limit).encodeToByteArray()
    if (bytes.size <= limit) return bytes.decodeToString()
    var end = limit
    while (bytes[end].toInt() and 0xc0 == 0x80) end--
    return bytes.decodeToString(0, end)
}

private fun JsonObject.bytes() = toString().encodeToByteArray().size

private fun JsonObject.objects(key: String) = (this[key] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

private fun frame(element: StackTraceElement) =
    buildJsonObject {
        val name = element.className
        put("function", "$name.${element.methodName}".capped())
        put("file", element.fileName.orEmpty().capped())
        if (element.lineNumber >= 0) put("line", element.lineNumber)
        put("in_app", listOf("java.", "javax.", "jdk.", "kotlin.", "sun.").none { name.startsWith(it) })
    }

internal class ErrorReports(
    private val options: DuckpanelOptions,
) {
    private val trail = ArrayDeque<JsonObject>()

    private class Window {
        val times = ArrayDeque<Long>()
        var repeats = 0
    }

    // Access order counts every sighting, including suppressed repeats.
    private val windows = LinkedHashMap<List<Any?>, Window>(16, 0.75f, true)
    internal val trackedKeys get() = windows.size

    fun clear() {
        trail.clear()
        windows.clear()
    }

    fun record(
        event: String,
        props: JsonObject,
        time: Long,
    ) {
        addCrumb("event", event, time, props)
    }

    fun screen(
        name: String,
        time: Long,
    ) {
        addCrumb("screen", name, time)
    }

    private fun addCrumb(
        kind: String,
        message: String,
        time: Long,
        props: JsonObject? = null,
    ) {
        val crumb =
            buildJsonObject {
                put("t", time)
                put("kind", kind)
                put("message", message)
                if (props != null) put("data", props)
            }
        if (trail.size == 100) trail.removeFirst()
        trail.addLast(if (crumb.bytes() <= 2048) crumb else JsonObject(crumb - "data"))
    }

    fun capture(
        error: Throwable,
        context: JsonObject?,
        time: Long,
        fatal: Boolean = false,
        screen: String? = null,
    ): JsonObject? {
        val report =
            buildJsonObject {
                put(
                    "\$error_type",
                    error.javaClass.simpleName
                        .ifEmpty { error.javaClass.name }
                        .capped(),
                )
                put("\$error_message", error.message.orEmpty().capped(8192))
                put("\$handled", !fatal)
                put("\$fatal", fatal)
                put("\$mechanism", "exception")
                put("\$frames", JsonArray(error.stackTrace.take(100).map(::frame)))
                put("\$trail", JsonArray(trail.toList()))
                put("\$environment", options.environment.ifEmpty { "production" }.capped())
                options.release?.takeIf { it.isNotEmpty() }?.let { put("\$release", it.capped()) }
                if (screen != null) put("\$screen_name", screen)
                if (context != null) put("\$context", context)
            }
        val hook = options.beforeSend
        val edited = if (hook == null) report else hook(report) ?: return null
        val fields = edited.toMutableMap()
        // Context has no normal event depth limit, but numbers must still be finite.
        if (fields["\$context"]?.let { it !is JsonObject || !validValue(it, Int.MAX_VALUE) } == true) {
            fields.remove("\$context")
            options.warn("duckpanel: invalid error context, omitted")
        }
        if (hook != null && JsonObject(fields).bytes() > REPORT_BYTES) {
            fields.keys.retainAll(report.keys + "\$context")
        }
        for (key in listOf("\$error_type", "\$error_message", "\$environment", "\$release")) {
            val value = fields[key] as? JsonPrimitive ?: continue
            fields[key] = JsonPrimitive(value.content.capped(if (key == "\$error_message") 8192 else 1024))
        }
        val frames =
            edited.objects("\$frames").take(100).map {
                JsonObject(
                    it.mapValues { (_, value) ->
                        if (value is JsonPrimitive && value.isString) JsonPrimitive(value.content.capped()) else value
                    },
                )
            }
        fields["\$frames"] = JsonArray(frames)
        fields["\$trail"] =
            JsonArray(
                edited
                    .objects("\$trail")
                    .takeLast(100)
                    .filter { it.bytes() <= 2048 },
            )
        if (hook != null && !validValue(JsonObject(fields), Int.MAX_VALUE)) {
            options.warn("duckpanel: non-finite number in edited error report, ignored")
            return null
        }
        val top = frames.firstOrNull { it["in_app"] == JsonPrimitive(true) }
        val key = listOf(fields["\$error_type"], fields["\$error_message"], top)
        if (key !in windows && windows.size >= 1000) {
            windows.values.removeAll { time - it.times.last() >= 60000 }
            if (windows.size >= 1000) windows.remove(windows.keys.first())
        }
        val window = windows.getOrPut(key) { Window() }
        while (window.times.isNotEmpty() && time - window.times.first() >= 60000) window.times.removeFirst()
        if (window.times.size >= 5) {
            window.repeats++
            return null
        }
        window.times.addLast(time)
        fields["\$repeats"] = JsonPrimitive(window.repeats)
        window.repeats = 0
        return JsonObject(fields)
    }
}

// Count the actual merged JSON, including escaping and separators.
internal fun fitReport(
    report: JsonObject,
    automatic: JsonObject,
    registered: JsonObject,
): JsonObject? {
    val fields = (automatic + report).toMutableMap()
    val full = JsonObject(registered + fields)
    if (full.bytes() <= REPORT_BYTES) return full
    var size = JsonObject(fields).bytes()
    for (key in listOf("\$trail", "\$frames")) {
        val items = ArrayDeque(report.objects(key))
        while (size > REPORT_BYTES && items.isNotEmpty()) {
            val removed = if (key == "\$trail") items.removeFirst() else items.removeLast()
            size -= removed.bytes() + if (items.isEmpty()) 0 else 1
        }
        fields[key] = JsonArray(items)
    }
    if (size > REPORT_BYTES) fields.remove("\$context")
    return JsonObject(fields).takeIf { it.bytes() <= REPORT_BYTES }
}
