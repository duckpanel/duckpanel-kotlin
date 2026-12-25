@file:OptIn(DuckpanelInternal::class)

package io.duckpanel

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.File

/** Not part of the supported API. */
@DuckpanelInternal
class ExitRecord(
    @get:JvmSynthetic val reason: String,
    @get:JvmSynthetic val type: String,
    @get:JvmSynthetic val message: String,
    @get:JvmSynthetic val time: Long,
    @get:JvmSynthetic val probable: Boolean = false,
    @get:JvmSynthetic val stack: List<StackTraceElement> = emptyList(),
)

/** Not part of the supported API. */
@DuckpanelInternal
class NativeCrash(
    @get:JvmSynthetic val type: String,
    @get:JvmSynthetic val message: String,
    @get:JvmSynthetic val time: Long,
    @get:JvmSynthetic val frames: JsonArray,
    @get:JvmSynthetic val modules: JsonArray,
    @get:JvmSynthetic val context: JsonObject,
)

/** Not part of the supported API. */
@DuckpanelInternal
interface Platform {
    @get:JvmSynthetic val pid: Int

    @JvmSynthetic fun nativeCrash(previousPid: Int): NativeCrash?

    @JvmSynthetic fun exitRecord(
        previousPid: Int,
        previousStart: Long,
    ): ExitRecord?

    // A native crash the system recorded when ours is missing (Android 12+); null elsewhere.
    @JvmSynthetic fun systemCrash(
        previousPid: Int,
        previousStart: Long,
    ): NativeCrash? = null

    @JvmSynthetic fun finished(previousPid: Int)

    @JvmSynthetic fun crashContext(json: String)
}

internal fun crashField(
    key: String,
    value: JsonElement,
) = if (key == "\$groups") value is JsonObject else key in crashFields && value is JsonPrimitive && value.isString

private val crashFields = setOf("\$screen_name", "\$session_id", "\$app_version", "\$release", "\$update_id", "\$environment")

internal class Launch(
    private val directory: File,
    private val platform: Platform,
    // The run's \$session_id, \$app_version, \$environment, \$release and \$update_id, for reports about it on the next start.
    private val runFields: () -> JsonObject = { JsonObject(emptyMap()) },
) {
    private val runFile = directory.resolve("run.json")
    private val mark = directory.resolve("crash-mark")
    private val hang = directory.resolve("hang.json")
    private val started = System.currentTimeMillis()
    private var debugged = false
    private var lastContext: String? = null
    private var writtenSession: JsonElement? = null
    private var writtenGroups: JsonElement? = null

    private fun File.write(fields: JsonObject) {
        directory.mkdirs()
        val temp = File.createTempFile(name, ".tmp", directory)
        try {
            temp.writeText(fields.toString())
            check(temp.renameTo(this))
        } finally {
            temp.delete()
        }
    }

    private fun identity() =
        buildJsonObject {
            put("v", 1)
            put("pid", platform.pid)
        }

    fun begin() {
        val fields = runFields()
        runFile.write(
            buildJsonObject {
                identity().forEach { (key, value) -> put(key, value) }
                put("start", started)
                put("debugger", debugged)
                fields.forEach { (key, value) -> put(key, value) }
            },
        )
        writtenSession = fields["\$session_id"]
        writtenGroups = fields["\$groups"]
    }

    fun markDebugged() {
        if (!debugged) {
            debugged = true
            if (runFile.exists()) begin()
        }
    }

    fun markCrash() = mark.write(identity())

    fun clear() {
        lastContext = null
        runFile.delete()
        hang.delete()
        mark.delete()
    }

    fun saveHang(candidate: JsonObject) = hang.write(JsonObject(candidate + identity()))

    fun clearHang() = hang.delete()

    private fun savedHang(pid: Int): JsonObject? =
        runCatching {
            require(hang.length() in 1..1048576)
            val fields = Json.parseToJsonElement(hang.readText()).jsonObject
            require(fields["v"] == JsonPrimitive(1) && fields["pid"] == JsonPrimitive(pid))
            require(fields["\$error_type"] == JsonPrimitive("Hang"))
            require(fields["\$mechanism"] == JsonPrimitive("hang"))
            require(fields["\$fatal"] == JsonPrimitive(true) && fields["\$handled"] == JsonPrimitive(false))
            val message = fields.getValue("\$error_message").jsonPrimitive
            require(message.isString && Regex("Main thread blocked for at least [1-9][0-9]* ms").matches(message.content))
            val time = fields.getValue("time").jsonPrimitive
            require(!time.isString && time.long > 0)
            fields["\$screen_name"]?.let { require(it.jsonPrimitive.isString) }
            val frames = fields.getValue("\$frames") as JsonArray
            require(frames.size <= 100)
            for (item in frames) {
                val frame = item.jsonObject
                require(frame.getValue("function").jsonPrimitive.isString && frame.getValue("file").jsonPrimitive.isString)
                require(frame["in_app"] in listOf(JsonPrimitive(true), JsonPrimitive(false)))
                frame["line"]?.let { require(it == JsonPrimitive(it.jsonPrimitive.int)) }
                require(frame.keys.all { it in setOf("function", "file", "line", "in_app") })
            }
            fields
        }.getOrNull()

    private data class Run(
        val pid: Int,
        val start: Long,
        val debugger: Boolean,
        // Empty for a run.json from an SDK version that did not store them.
        val fields: JsonObject,
    )

    private fun previousRun(): Run? =
        runCatching {
            require(runFile.length() in 1..65536)
            val fields = Json.parseToJsonElement(runFile.readText()).jsonObject
            require(fields["v"] == JsonPrimitive(1))
            val start = fields.getValue("start").jsonPrimitive.long
            require(start > 0 && fields["start"] == JsonPrimitive(start))
            val debugger = fields.getValue("debugger").jsonPrimitive.boolean
            require(fields["debugger"] == JsonPrimitive(debugger))
            val pid = fields.getValue("pid").jsonPrimitive.int
            require(pid > 0 && fields["pid"] == JsonPrimitive(pid))
            val savedFields =
                fields
                    .filter { (key, value) -> key != "\$screen_name" && crashField(key, value) }
                    .mapValues { (_, value) -> if (value is JsonPrimitive) JsonPrimitive(value.content.capped()) else value }
            Run(pid, start, debugger, JsonObject(savedFields))
        }.getOrNull()

    private fun marked(pid: Int): Boolean =
        runCatching {
            require(mark.length() in 1..1024)
            val fields = Json.parseToJsonElement(mark.readText()).jsonObject
            fields["v"] == JsonPrimitive(1) && fields["pid"] == JsonPrimitive(pid)
        }.getOrDefault(false)

    fun recover(
        optedOut: Boolean,
        capture: Boolean,
        sendHang: ((JsonObject, JsonObject) -> Unit)?,
        sendExit: (ExitRecord, JsonObject) -> Unit,
        send: (NativeCrash, JsonObject) -> Boolean,
    ) {
        val previous = previousRun()
        try {
            if (optedOut) clear() else begin()
            if (previous == null) return
            if (!optedOut && capture) {
                val ours = runCatching { platform.nativeCrash(previous.pid) }.getOrNull()
                val unexplained = ours == null && !previous.debugger && !marked(previous.pid)
                val system = if (unexplained) runCatching { platform.systemCrash(previous.pid, previous.start) }.getOrNull() else null
                val crash = ours ?: system
                if (crash != null) {
                    if (!send(crash, previous.fields)) return
                } else if (unexplained) {
                    val exit = runCatching { platform.exitRecord(previous.pid, previous.start) }.getOrNull()
                    if (exit != null) {
                        sendExit(exit, previous.fields)
                    } else if (sendHang != null) {
                        savedHang(previous.pid)?.let { sendHang(it, previous.fields) }
                    }
                }
            }
            platform.finished(previous.pid)
        } finally {
            hang.delete()
            mark.delete()
        }
    }

    fun publish(
        fields: JsonObject,
        trail: Collection<JsonObject>,
    ) {
        if ((fields["\$session_id"] != writtenSession || fields["\$groups"] != writtenGroups) && runFile.exists()) {
            begin()
        }
        val base = JsonObject(fields + ("\$trail" to JsonArray(emptyList())))
        var remaining = 12288 - base.toString().encodeToByteArray().size
        if (remaining < 0) return
        val crumbs = ArrayDeque<JsonObject>()
        for (item in trail.toList().asReversed()) {
            val crumb = if (item.toString().encodeToByteArray().size <= 512) item else JsonObject(item - "data")
            remaining -= crumb.toString().encodeToByteArray().size + if (crumbs.isEmpty()) 0 else 1
            if (remaining < 0) break
            crumbs.addFirst(crumb)
        }
        val json = JsonObject(fields + ("\$trail" to JsonArray(crumbs))).toString()
        if (json != lastContext) {
            platform.crashContext(json)
            lastContext = json
        }
    }
}
