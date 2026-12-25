package io.duckpanel

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

private const val REPORT_BYTES = 65536

internal fun String.capped(limit: Int = 1024): String {
    val bytes = take(limit).encodeToByteArray()
    if (bytes.size <= limit) return bytes.decodeToString()
    var end = limit
    while (bytes[end].toInt() and 0xc0 == 0x80) end--
    return bytes.decodeToString(0, end)
}

private fun JsonObject.bytes() = toString().encodeToByteArray().size

private fun JsonObject.objects(key: String) = (this[key] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

private val platformPrefixes =
    listOf(
        "java.",
        "javax.",
        "jdk.",
        "kotlin.",
        "sun.",
        "android.",
        "androidx.",
        "com.android.",
        "dalvik.",
        "libcore.",
        "kotlinx.",
        "io.duckpanel.",
    )

internal fun frame(element: StackTraceElement) =
    buildJsonObject {
        val name = element.className
        put("function", "$name.${element.methodName}".capped())
        put("file", element.fileName.orEmpty().capped())
        if (element.lineNumber >= 0) put("line", element.lineNumber)
        put("in_app", platformPrefixes.none { name.startsWith(it) })
    }

internal class ErrorReports(
    private val options: DuckpanelOptions,
) {
    val environment = options.environment.ifEmpty { "production" }.capped()
    val releaseFields =
        buildJsonObject {
            options.release?.takeIf { it.isNotEmpty() }?.let { put("\$release", it) }
            options.updateId?.takeIf { it.isNotEmpty() }?.let { put("\$update_id", it) }
            if (environment != "production") put("\$environment", options.environment)
        }
    private val trail = ArrayDeque<JsonObject>()

    val crumbs: Collection<JsonObject> get() = trail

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
    ): JsonObject? =
        report(
            error.javaClass.simpleName.ifEmpty { error.javaClass.name },
            error.message.orEmpty(),
            "exception",
            !fatal,
            fatal,
            JsonArray(error.stackTrace.take(100).map(::frame)),
            null,
            time,
            context,
            screen,
        )

    fun report(
        type: String,
        message: String,
        mechanism: String,
        handled: Boolean,
        fatal: Boolean,
        stack: JsonArray,
        modules: JsonArray?,
        time: Long,
        context: JsonObject? = null,
        screen: String? = null,
        previous: JsonObject? = null,
        probable: Boolean = false,
        run: JsonObject? = null,
    ): JsonObject? {
        val report =
            buildJsonObject {
                put("\$error_type", type.capped())
                put("\$error_message", message.capped(8192))
                put("\$handled", handled)
                put("\$fatal", fatal)
                put("\$mechanism", mechanism)
                if (probable) put("\$probable", true)
                put("\$frames", stack)
                if (modules != null) put("\$modules", modules)
                put("\$trail", JsonArray(previous?.objects("\$trail") ?: if (run == null) trail.toList() else emptyList()))
                if (run == null) {
                    releaseFields.forEach { (key, value) -> put(key, (value as JsonPrimitive).content.capped()) }
                    put("\$environment", environment)
                }
                if (screen != null) put("\$screen_name", screen)
                run?.forEach { (key, value) -> if (key != "\$release" || (value as JsonPrimitive).content.isNotEmpty()) put(key, value) }
                previous?.forEach { (key, value) -> if (key in crashFields && value is JsonPrimitive && value.isString) put(key, value) }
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
        for (key in listOf("\$error_type", "\$error_message", "\$environment", "\$release", "\$update_id")) {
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
        if (modules != null) {
            fields.remove("\$attachments")
            compactModules(fields)
        }
        val top = JsonObject(fields).objects("\$frames").firstOrNull { it["in_app"] == JsonPrimitive(true) }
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

private fun compactModules(fields: MutableMap<String, JsonElement>) {
    val frames = JsonObject(fields).objects("\$frames")

    fun index(frame: JsonObject) = (frame["module"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
    val used = frames.mapNotNull(::index).toSet()
    val indexes = mutableMapOf<Int, Int>()
    val modules = mutableListOf<JsonObject>()
    var bytes = 2
    (fields["\$modules"] as? JsonArray).orEmpty().forEachIndexed { i, item ->
        if (item is JsonObject && i in used && modules.size < 50) {
            val size = item.bytes()
            val total = bytes + size + if (modules.isEmpty()) 0 else 1
            if (size <= 512 && total <= 16384) {
                indexes[i] = modules.size
                modules.add(item)
                bytes = total
            }
        }
    }
    fields["\$modules"] = JsonArray(modules)
    fields["\$frames"] =
        JsonArray(
            frames.mapNotNull { frame ->
                if (frame["kind"] != JsonPrimitive("native") && frame["kind"] != JsonPrimitive("dotnet")) return@mapNotNull frame
                val mapped = indexes[index(frame)] ?: return@mapNotNull null
                JsonObject(frame + ("module" to JsonPrimitive(mapped)))
            },
        )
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
    if ("\$modules" in fields) {
        compactModules(fields)
        size = JsonObject(fields).bytes()
    }
    if (size > REPORT_BYTES) fields.remove("\$context")
    return JsonObject(fields).takeIf { it.bytes() <= REPORT_BYTES }
}
