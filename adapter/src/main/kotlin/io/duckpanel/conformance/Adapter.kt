package io.duckpanel.conformance

import io.duckpanel.Duckpanel
import io.duckpanel.DuckpanelOptions
import io.duckpanel.SDK_NAME
import io.duckpanel.SDK_VERSION
import io.duckpanel.resolveEndpoint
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
import kotlinx.serialization.json.int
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
            put("contract", "1.2")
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
    val sdk = Duckpanel()
    for (line in System.`in`.bufferedReader().lineSequence()) {
        val command = Json.parseToJsonElement(line).jsonObject
        val result = runCatching { sdk.execute(command) }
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

private fun JsonObject.options(): DuckpanelOptions {
    val defaults = DuckpanelOptions(get("endpoint")?.takeUnless { it == JsonNull }?.jsonPrimitive?.content)
    return defaults.copy(
        storageDirectory = File(System.getenv("DUCKPANEL_CONFORMANCE_STATE_DIR")),
        logger = ::warning,
        flushAt = get("flush_at")?.jsonPrimitive?.int ?: defaults.flushAt,
        flushInterval = get("flush_interval_ms")?.jsonPrimitive?.long ?: defaults.flushInterval,
        maxQueuedEvents = get("max_queued_events")?.jsonPrimitive?.int ?: defaults.maxQueuedEvents,
        optOutByDefault = get("opt_out_by_default")?.jsonPrimitive?.boolean ?: defaults.optOutByDefault,
        ttl = get("ttl"),
        captureErrors = get("capture_errors")?.jsonPrimitive?.boolean ?: defaults.captureErrors,
        environment = get("environment")?.jsonPrimitive?.content ?: defaults.environment,
        release = get("release")?.jsonPrimitive?.content,
        appVersion = get("app_version")?.jsonPrimitive?.content,
    )
}

private fun Duckpanel.execute(command: JsonObject): JsonElement {
    val cmd = command.text("cmd")
    val options = command["options"]?.jsonObject ?: JsonObject(emptyMap())
    when (cmd) {
        "init" -> {
            init(command.text("key"), options.options())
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
        "ttl_days" -> return JsonPrimitive(ttlDays(command.getValue("ttl"), command.getValue("time_ms").jsonPrimitive.long))
    }
    val client = currentClient(::warning) ?: return JsonNull
    val props = command["props"]?.jsonObject ?: JsonObject(emptyMap())
    when (cmd) {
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
        "capture_error" -> client.captureError(Exception(command.text("message")), command["context"]?.jsonObject)
        "flush", "background" -> client.flush().join()
        "close" -> client.close().join()
        else -> error("Unknown command $cmd")
    }
    return JsonNull
}
