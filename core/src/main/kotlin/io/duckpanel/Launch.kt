@file:OptIn(DuckpanelInternal::class)

package io.duckpanel

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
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

    @JvmSynthetic fun finished(previousPid: Int)

    @JvmSynthetic fun crashContext(json: String)
}

internal val crashFields = setOf("\$screen_name", "\$session_id", "\$app_version", "\$release")

internal class Launch(
    private val directory: File,
    private val platform: Platform,
) {
    private val runFile = directory.resolve("run.json")
    private val mark = directory.resolve("crash-mark")
    private val hang = directory.resolve("hang.json")
    private val started = System.currentTimeMillis()
    private var debugged = false
    private var lastContext: String? = null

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
        runFile.write(
            buildJsonObject {
                identity().forEach { (key, value) -> put(key, value) }
                put("start", started)
                put("debugger", debugged)
            },
        )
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

    private fun previousPid(): Int? =
        runCatching {
            require(runFile.length() in 1..1024)
            val fields = Json.parseToJsonElement(runFile.readText()).jsonObject
            require(fields["v"] == JsonPrimitive(1))
            val start = fields.getValue("start").jsonPrimitive.long
            require(start > 0 && fields["start"] == JsonPrimitive(start))
            val debugger = fields.getValue("debugger").jsonPrimitive.boolean
            require(fields["debugger"] == JsonPrimitive(debugger))
            val pid = fields.getValue("pid").jsonPrimitive.int
            require(pid > 0 && fields["pid"] == JsonPrimitive(pid))
            pid
        }.getOrNull()

    fun recover(
        optedOut: Boolean,
        capture: Boolean,
        send: (NativeCrash) -> Boolean,
    ) {
        val previous = previousPid()
        try {
            if (optedOut) clear() else begin()
            if (previous == null) return
            if (!optedOut && capture) {
                val crash = runCatching { platform.nativeCrash(previous) }.getOrNull()
                if (crash != null && !send(crash)) return
            }
            platform.finished(previous)
        } finally {
            hang.delete()
            mark.delete()
        }
    }

    fun publish(
        fields: JsonObject,
        trail: Collection<JsonObject>,
    ) {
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
