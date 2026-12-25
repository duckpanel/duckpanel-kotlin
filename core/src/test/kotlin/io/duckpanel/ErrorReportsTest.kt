package io.duckpanel

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ErrorReportsTest {
    @Test fun captureErrorsIsOnByDefault() {
        assertTrue(DuckpanelOptions().captureErrors)
    }

    @Test fun plainJvmDefaultLeavesUncaughtHandlerAlone(
        @TempDir dir: File,
    ) {
        val original = Thread.getDefaultUncaughtExceptionHandler()
        val previous = Thread.UncaughtExceptionHandler { _, _ -> }
        Thread.setDefaultUncaughtExceptionHandler(previous)
        try {
            val client = Duckpanel().init("key", DuckpanelOptions("http://127.0.0.1:1", storageDirectory = dir))
            try {
                assertSame(previous, Thread.getDefaultUncaughtExceptionHandler())
            } finally {
                client.close().join()
            }
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(original)
        }
    }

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

    @Test fun platformAndSdkFramesAreOutsideTheApp() {
        val excluded =
            listOf(
                "android.os.MessageQueue",
                "androidx.fragment.app.Fragment",
                "com.android.internal.os.ZygoteInit",
                "dalvik.system.VMStack",
                "libcore.io.Linux",
                "kotlinx.coroutines.DispatchedTask",
                "io.duckpanel.Duckpanel",
            )
        val included = listOf("fixture.shop.Basket", "androidxfoo.Bar", "com.androidapps.Bar", "kotlinxfoo.Bar", "io.duckpanelfan.Bar")
        for (name in excluded + included) {
            val element = StackTraceElement(name, "nativePollOnce", null, -2)
            assertEquals(JsonPrimitive(name in included), frame(element)["in_app"], name)
        }
    }

    @Test fun earlierRunTakesNothingFromNewRun() {
        val reports = ErrorReports(DuckpanelOptions(release = "new"))
        reports.record("tap", JsonObject(emptyMap()), 1)

        fun report(
            run: JsonObject?,
            previous: JsonObject? = null,
        ) = reports.report("ANR", "", "anr", false, true, JsonArray(emptyList()), null, 2, previous = previous, run = run)!!
        val current = report(null)
        assertEquals(JsonPrimitive("new"), current["\$release"])
        assertEquals(1, current.getValue("\$trail").jsonArray.size)
        val older = report(JsonObject(emptyMap()))
        assertFalse("\$release" in older)
        assertEquals(JsonArray(emptyList()), older["\$trail"])
        val saved = JsonArray(listOf(buildJsonObject { put("message", "old") }))
        val run = buildJsonObject { put("\$release", "old") }
        val earlier = report(run, buildJsonObject { put("\$trail", saved) })
        assertEquals(JsonPrimitive("old"), earlier["\$release"])
        assertEquals(saved, earlier["\$trail"])
    }

    @Test fun hangWindowUsesFirstAppFrame() {
        val reports = ErrorReports(DuckpanelOptions())
        val poll = frame(StackTraceElement("android.os.MessageQueue", "nativePollOnce", null, -2))
        val loop = frame(StackTraceElement("android.os.Looper", "loop", null, 12))
        val app = frame(StackTraceElement("fixture.shop.Checkout", "onCreate", null, 24))

        fun hang(vararg frames: JsonObject) = reports.report("Hang", "", "hang", false, false, JsonArray(frames.toList()), null, 1)

        val stack = hang(poll, loop, app)!!.getValue("\$frames").jsonArray
        assertEquals(app, stack.first { it.jsonObject["in_app"] == JsonPrimitive(true) })
        repeat(4) { assertTrue(hang(poll, loop, app) != null) }
        assertTrue(hang(loop, app) == null)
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

    private fun signal(
        reports: ErrorReports,
        sizes: List<Int>,
        padding: Int = 0,
    ): JsonObject? {
        val modules = JsonArray(sizes.mapIndexed { i, n -> buildJsonObject { put("name", "$i" + "a".repeat(n)) } })
        val frames =
            JsonArray(
                (sizes.indices.reversed().toList() + 999).map { i ->
                    buildJsonObject {
                        put("kind", "native")
                        put("module", i)
                        put("function", "x".repeat(padding))
                    }
                },
            )
        return reports.report("SIG", "fault", "signal", false, true, frames, modules, 1)
    }

    @Test fun capAndThrottleSignals() {
        val reports = ErrorReports(DuckpanelOptions())
        repeat(5) {
            val report = signal(reports, List(60) { 1 })!!
            assertEquals(50, report.getValue("\$modules").jsonArray.size)
            assertEquals(50, report.getValue("\$frames").jsonArray.size)
        }
        assertTrue(signal(reports, List(60) { 1 }) == null)
        val small = signal(ErrorReports(DuckpanelOptions()), listOf(600, 1))!!
        assertEquals(1, small.getValue("\$frames").jsonArray.size)
        assertEquals(1, small.getValue("\$modules").jsonArray.size)
        val large = signal(ErrorReports(DuckpanelOptions()), List(50) { 450 })!!
        assertTrue(
            large
                .getValue("\$modules")
                .toString()
                .encodeToByteArray()
                .size <= 16384,
        )
    }

    @Test fun compactModulesAfterFit() {
        val report = signal(ErrorReports(DuckpanelOptions()), List(50) { 400 }, 1024)!!
        val empty = JsonObject(emptyMap())
        val fitted = fitReport(report, empty, empty)!!
        val frames = fitted.getValue("\$frames").jsonArray
        val modules = fitted.getValue("\$modules").jsonArray
        assertTrue(frames.size in 1..49)
        assertEquals(frames.size, modules.size)
        assertEquals(JsonPrimitive(0), frames.last().jsonObject["module"])
        assertEquals(report.getValue("\$modules").jsonArray.last(), modules.last())
        assertTrue(fitted.toString().encodeToByteArray().size <= 65536)
    }
}
