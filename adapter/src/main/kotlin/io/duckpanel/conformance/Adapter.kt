@file:OptIn(DuckpanelInternal::class)

package io.duckpanel.conformance

import io.duckpanel.AttachOn
import io.duckpanel.AttachmentInfo
import io.duckpanel.AttachmentSource
import io.duckpanel.Duckpanel
import io.duckpanel.DuckpanelInternal
import io.duckpanel.DuckpanelOptions
import io.duckpanel.ExitRecord
import io.duckpanel.PerformanceOptions
import io.duckpanel.Platform
import io.duckpanel.SDK_NAME
import io.duckpanel.SDK_VERSION
import io.duckpanel.Screenshot
import io.duckpanel.endpointName
import io.duckpanel.resolveEndpoint
import io.duckpanel.routeName
import io.duckpanel.ttlDays
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.File

fun main() {
    val hello =
        buildJsonObject {
            put("sdk", SDK_NAME)
            put("version", SDK_VERSION)
            put("contract", "1.3")
            put(
                "capabilities",
                buildJsonArray {
                    add("device_info")
                    add("storage")
                    add("sync_storage")
                    add("gzip")
                    add("exceptions")
                    add("instances")
                    add("await_flush")
                    add("app_start")
                    add("session_start")
                    add("screen_on_events")
                    add("groups")
                    add("rage_click")
                    add("release_on_events")
                    add("screen_load")
                    add("frames")
                    add("network")
                    add("hangs")
                    add("hang_errors")
                    add("exit_reasons")
                    add("previous_run")
                    add("screenshot")
                    add("masking")
                    add("logs")
                },
            )
            put(
                "skips",
                buildJsonObject {
                    put("C-PLAT-5", "The JVM core has no application package version.")
                    put("C-PLAT-13", "The JVM core has no local page or editor signal.")
                    put("C-PLAT-8", "The headless core has no app lifecycle callbacks.")
                    put("C-PLAT-9", "Native apps have no page lifecycle.")
                    put("C-PLAT-11", "The headless core supports manual capture only.")
                },
            )
        }
    println(buildJsonObject { put("hello", hello) })
    var now = 0.0
    val sdk = Duckpanel(monotonicClock = { now })
    for (line in System.`in`.bufferedReader().lineSequence()) {
        val command = Json.parseToJsonElement(line).jsonObject
        val result =
            runCatching {
                if (command.text("cmd") == "clock") {
                    now += command.getValue("advance_ms").jsonPrimitive.double
                    sdk.currentClient {}?.checkDue()
                    JsonNull
                } else {
                    sdk.execute(command)
                }
            }
        println(
            buildJsonObject {
                put("id", command.getValue("id"))
                put("ok", result.isSuccess)
                result.fold({ put("value", it) }, { put("error", it.toString()) })
            },
        )
        if (command.text("cmd") == "close") return
    }
}

private fun warning(line: String) = println(buildJsonObject { put("warning", line) })

private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

private fun testAttachment(info: AttachmentInfo): Boolean {
    val lines = info.lines ?: return false
    val summary =
        buildJsonObject {
            put("kind", info.kind)
            put("screen_name", info.screenName)
            put("error_type", info.errorType)
            put("handled", info.handled)
            put("fatal", info.fatal)
            put("count", lines.size)
        }
    lines.clear()
    lines.add(summary.toString())
    return true
}

private var marked = false

private class FakeSource(
    private val command: JsonObject,
) : AttachmentSource {
    override fun screenshot(mask: Boolean): Screenshot? {
        if (marked || (mask && command["masking"] == JsonPrimitive("unavailable"))) return null
        val shot = command["screenshot"] as? JsonObject ?: return null
        return Screenshot("image/${shot.text("format")}") { retry ->
            val key = if (retry) "reencoded_bytes" else "bytes"
            shot[key]
                ?.takeUnless { it == JsonNull }
                ?.jsonPrimitive
                ?.int
                ?.let { ByteArray(it) }
        }
    }

    override fun log() = (command["log"] as? kotlinx.serialization.json.JsonArray)?.map { it.jsonPrimitive.content }
}

private fun JsonObject.options(): DuckpanelOptions {
    val defaults = DuckpanelOptions(get("endpoint")?.takeUnless { it == JsonNull }?.jsonPrimitive?.content)
    val performance = get("performance")?.jsonObject
    val rate = get("performance_sample_rate")
    return defaults.copy(
        frustration = get("frustration")?.jsonPrimitive?.boolean ?: defaults.frustration,
        performance =
            PerformanceOptions(
                appStart = performance?.get("app_start")?.jsonPrimitive?.boolean ?: true,
                screenLoad = performance?.get("screen_load")?.jsonPrimitive?.boolean ?: true,
                webVitals = performance?.get("web_vitals")?.jsonPrimitive?.boolean ?: true,
                hangs = performance?.get("hangs")?.jsonPrimitive?.boolean ?: true,
                frames = performance?.get("frames")?.jsonPrimitive?.boolean ?: true,
                network = performance?.get("network")?.jsonPrimitive?.boolean ?: true,
            ),
        performanceSampleRate =
            when {
                rate == null -> defaults.performanceSampleRate
                rate is JsonPrimitive && !rate.isString -> rate.doubleOrNull ?: Double.NaN
                else -> Double.NaN
            },
        storageDirectory = File(System.getenv("DUCKPANEL_CONFORMANCE_STATE_DIR")),
        hangErrorMs = get("hang_error_ms")?.jsonPrimitive?.double?.toLong() ?: defaults.hangErrorMs,
        hangThresholdMs = get("hang_threshold_ms")?.jsonPrimitive?.double?.toLong() ?: defaults.hangThresholdMs,
        networkName =
            if (get("network_name") == JsonPrimitive("test")) {
                { url, _, name ->
                    when {
                        "/drop/" in url -> null
                        "/rename/" in url -> "renamed"
                        else -> name
                    }
                }
            } else {
                null
            },
        attachScreenshot = get("attach_screenshot")?.jsonPrimitive?.boolean ?: false,
        attachLogs = get("attach_logs")?.jsonPrimitive?.boolean ?: false,
        attachOn = if (get("attach_on") == JsonPrimitive("all")) AttachOn.ALL else AttachOn.UNHANDLED,
        noScreenshotOn = get("no_screenshot_on")?.jsonArray.orEmpty().map { it.jsonPrimitive.content },
        mask = get("mask")?.jsonPrimitive?.boolean ?: true,
        beforeAttachment = if (get("before_attachment") == JsonPrimitive("test")) ::testAttachment else null,
        logger = ::warning,
        flushAt = get("flush_at")?.jsonPrimitive?.int ?: defaults.flushAt,
        flushInterval = get("flush_interval_ms")?.jsonPrimitive?.long ?: defaults.flushInterval,
        maxQueuedEvents = get("max_queued_events")?.jsonPrimitive?.int ?: defaults.maxQueuedEvents,
        optOutByDefault = get("opt_out_by_default")?.jsonPrimitive?.boolean ?: defaults.optOutByDefault,
        ttl = get("ttl"),
        captureErrors = get("capture_errors")?.jsonPrimitive?.boolean ?: true,
        environment = get("environment")?.jsonPrimitive?.content ?: defaults.environment,
        updateId = get("update_id")?.jsonPrimitive?.content,
        release = get("release")?.jsonPrimitive?.content,
        appVersion = get("app_version")?.jsonPrimitive?.content,
    )
}

private object AdapterPlatform : Platform {
    private val file = File(System.getenv("DUCKPANEL_CONFORMANCE_STATE_DIR"), "adapter-exit")
    override val pid = ProcessHandle.current().pid().toInt()

    override fun nativeCrash(previousPid: Int) = null

    fun lastExit(reason: String) {
        file.parentFile.mkdirs()
        file.writeText("$reason\n${System.currentTimeMillis()}")
    }

    override fun exitRecord(
        previousPid: Int,
        previousStart: Long,
    ): ExitRecord? {
        if (!file.isFile) return null
        val record = file.readLines()
        if (!file.delete()) return null
        val time = record.getOrNull(1)?.toLongOrNull() ?: return null
        val reason = record.first()
        return when (reason) {
            "anr" -> ExitRecord("anr", "ANR", reason, time)
            "oom", "oom_probable" -> ExitRecord("oom", "OutOfMemory", reason, time, probable = reason == "oom_probable")
            "exit" -> ExitRecord("exit", "exit", reason, time)
            else -> null
        }
    }

    override fun finished(previousPid: Int) = Unit

    override fun crashContext(json: String) = Unit
}

private fun Duckpanel.execute(command: JsonObject): JsonElement {
    val cmd = command.text("cmd")
    val options = command["options"]?.jsonObject ?: JsonObject(emptyMap())
    when (cmd) {
        "init" -> {
            init(command.text("key"), options.options(), emptyMap(), "production", AdapterPlatform)
            return JsonNull
        }
        "endpoint" -> {
            val value = command["endpoint"]
            val input =
                when {
                    value == JsonNull -> null
                    value is JsonPrimitive && value.isString -> value.content
                    else -> value
                }
            return JsonPrimitive(resolveEndpoint(input, ::warning))
        }
        "endpoint_name" -> return JsonPrimitive(endpointName(command.text("url")))
        "route_name" -> return JsonPrimitive(routeName(command.text("route")))
        "ttl_days" -> return JsonPrimitive(ttlDays(command.getValue("ttl"), command.getValue("time_ms").jsonPrimitive.long))
    }
    val client = currentClient(::warning) ?: return JsonNull
    if (cmd == "click") {
        if (command["no_frustration"]?.jsonPrimitive?.boolean == true) return JsonNull
        val target = command.getValue("target").jsonObject
        val type =
            when (target.text("kind")) {
                "button" -> "android.widget.Button"
                "link" -> "android.widget.TextView"
                "canvas" -> "android.view.View"
                else -> return JsonNull
            }
        val id = target["id"]?.takeUnless { it == JsonNull }
        val name = type + id?.let { "#${it.jsonPrimitive.content}" }.orEmpty()
        client.recordClick(command.text("x").toDouble(), command.text("y").toDouble(), 2000.0, 1000.0, name).join()
        return JsonNull
    }
    if (cmd == "group") {
        val properties = command["props"]
        // The adapter stands in for the compiler, which rejects arrays for JsonObject?.
        if (properties != null && properties !is JsonObject) {
            warning("duckpanel: group properties must be an object, ignored")
        } else {
            val id =
                command
                    .getValue("group_id")
                    .takeUnless { it == JsonNull }
                    ?.jsonPrimitive
                    ?.content
            client.group(command.text("type"), id, properties).join()
        }
        return JsonNull
    }
    val props = command["props"]?.jsonObject ?: JsonObject(emptyMap())
    when (cmd) {
        "last_exit" -> AdapterPlatform.lastExit(command.text("reason"))
        "attachment_source" -> client.attachmentSource(FakeSource(command))
        "mark_no_capture" -> marked = command.getValue("on").jsonPrimitive.boolean
        "perf_start" -> client.recordAppStart(command.getValue("duration_ms").jsonPrimitive.double, command.text("kind"))
        "perf_screen" -> client.recordScreenLoad(command.getValue("duration_ms").jsonPrimitive.double)
        "perf_hang" -> {
            val duration = command.getValue("duration_ms").jsonPrimitive.double
            val threshold = client.hangErrorMs()
            if (threshold != null && duration >= threshold) client.hangStack(Thread.currentThread().stackTrace)
            if (command["recovers"]?.jsonPrimitive?.boolean != false) client.recordHang(duration)
        }
        "perf_calls" ->
            command.getValue("calls").jsonArray.forEach {
                val call = it.jsonObject
                client.recordRequest(
                    call.text("url"),
                    call.text("method"),
                    call.getValue("duration_ms").jsonPrimitive.double,
                    call["status"]?.takeUnless { value -> value == JsonNull }?.jsonPrimitive?.int,
                )
            }
        "perf_frames" -> command.getValue("durations_ms").jsonArray.forEach { client.recordFrame(it.jsonPrimitive.double) }
        "screen" -> client.screen(command.text("name")).join()
        "route" -> client.screen(routeName(command.text("path"))).join()
        "time" -> client.time(command.text("name")).join()
        "time_end" -> client.timeEnd(command.text("name"), props).join()
        "track" -> client.track(command.text("event"), props, options["ttl"]).join()
        "identify" -> client.identify(command.text("user_id")).join()
        "set" -> client.setUserProperties(props).join()
        "set_once" -> client.setOnce(props).join()
        "add" -> props.forEach { (name, value) -> client.increment(name, value.jsonPrimitive.content.toBigDecimal()).join() }
        "register" -> client.register(props).join()
        "reset" -> client.reset().join()
        "opt_out" -> client.optOut().join()
        "opt_in" -> client.optIn().join()
        "has_opted_out" -> return JsonPrimitive(client.hasOptedOut().join())
        "capture_error" -> {
            val error = Exception(command.text("message"))
            if (command["unhandled"]?.jsonPrimitive?.boolean == true) {
                client.captureFatal(error)
            } else {
                client.captureError(error, command["context"]?.jsonObject)
            }
        }
        "flush", "background" -> client.flush().join()
        "close" -> client.close().join()
        else -> error("Unknown command $cmd")
    }
    // Wait for the worker to run the recorder's task so its warnings precede the reply.
    when (cmd) {
        "perf_start", "perf_screen", "perf_hang", "perf_frames", "perf_calls" -> client.hasOptedOut().join()
    }
    return JsonNull
}
