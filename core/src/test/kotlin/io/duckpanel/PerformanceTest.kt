package io.duckpanel

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit.SECONDS
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertEquals

internal val reservedNames =
    listOf("\$error", "\$timing", "\$app_start", "\$screen_load", "\$web_vitals", "\$hang", "\$frame_stats", "\$network_stats")

class PerformanceTest {
    @Test
    fun onlySdkCanSendReservedEvents(
        @TempDir dir: File,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val names = mutableListOf<String>()
        server.createContext("/v1/batch") { exchange ->
            exchange.use {
                val body = GZIPInputStream(it.requestBody).reader(Charsets.UTF_8).readText()
                val batch = Json.parseToJsonElement(body).jsonObject
                val events = batch.getValue("events").jsonArray
                names.addAll(events.map { event -> event.jsonObject["event"]!!.jsonPrimitive.content })
                it.sendResponseHeaders(202, -1)
            }
        }
        server.start()
        try {
            val options = DuckpanelOptions("http://127.0.0.1:${server.address.port}/", storageDirectory = dir)
            val client = Duckpanel().init("key", options)
            for (name in reservedNames) client.track(name)
            client.track("valid")
            client.identify("u")
            val props = Json.parseToJsonElement("""{"level":1}""").jsonObject
            client.setUserProperties(props)
            client.setOnce(props)
            client.increment("n")
            client.captureError(Exception("test"))
            client.close().get(10, SECONDS)
        } finally {
            server.stop(0)
        }
        assertEquals(listOf("valid", "\$identify", "\$set", "\$set_once", "\$add", "\$error"), names)
    }
}
