package io.duckpanel

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ErrorReportsTest {
    @Test fun exceptionMechanismOnWire(
        @TempDir dir: File,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val bodies = LinkedBlockingQueue<String>()
        server.createContext("/v1/batch") { exchange ->
            exchange.use {
                bodies.add(GZIPInputStream(it.requestBody).bufferedReader().readText())
                it.sendResponseHeaders(204, -1)
            }
        }
        server.start()
        try {
            val seen = mutableListOf<JsonObject>()
            val options =
                DuckpanelOptions(
                    "http://127.0.0.1:${server.address.port}",
                    storageDirectory = dir,
                    beforeSend = { it.also(seen::add) },
                )
            val client = Duckpanel().init("key", options)
            try {
                client.captureError(Exception("handled"))
                client.captureFatal(Exception("fatal"))
                client.flush().join()
            } finally {
                client.close().join()
            }
            val events =
                bodies.flatMap {
                    Json
                        .parseToJsonElement(it)
                        .jsonObject
                        .getValue("events")
                        .jsonArray
                }
            val props = events.map { it.jsonObject.getValue("props").jsonObject }
            assertEquals(listOf(JsonPrimitive(false), JsonPrimitive(true)), props.map { it["\$fatal"] })
            assertEquals(2, seen.size)
            for (report in props + seen) assertEquals(JsonPrimitive("exception"), report["\$mechanism"])
        } finally {
            server.stop(0)
        }
    }

    @Test fun jvmFramePositions() {
        val reports = ErrorReports(DuckpanelOptions())
        val error = Exception()
        error.stackTrace = arrayOf(StackTraceElement("a.B", "m", "B.kt", 12), StackTraceElement("a.C", "n", null, -2))
        val frames = reports.capture(error, null, 0)!!.getValue("\$frames").jsonArray
        assertEquals(JsonPrimitive(12), frames[0].jsonObject["line"])
        assertFalse("line" in frames[1].jsonObject)
        assertTrue(frames.none { "column" in it.jsonObject })

        val thrown = runCatching { throw IllegalStateException() }.exceptionOrNull()!!
        val real = reports.capture(thrown, null, 0)!!.getValue("\$frames").jsonArray
        assertTrue(real.isNotEmpty())
        assertTrue(real.none { "column" in it.jsonObject })
    }
}
