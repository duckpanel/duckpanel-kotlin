package io.duckpanel.android

import com.sun.net.httpserver.HttpServer
import io.duckpanel.AttachmentSource
import io.duckpanel.DuckpanelInternal
import io.duckpanel.DuckpanelOptions
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.net.InetSocketAddress
import java.util.concurrent.CancellationException
import java.util.concurrent.LinkedBlockingQueue
import java.util.zip.GZIPInputStream

@OptIn(DuckpanelInternal::class)
@RunWith(RobolectricTestRunner::class)
class CrashTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val original = Thread.getDefaultUncaughtExceptionHandler()
    private val calls = mutableListOf<Pair<Thread, Throwable>>()
    private var snapshot: String? = null
    private val previous =
        Thread.UncaughtExceptionHandler { thread, error ->
            calls.add(thread to error)
            snapshot =
                app.filesDir
                    .walkTopDown()
                    .firstOrNull { it.name == "state.json" }
                    ?.readText()
        }
    private val options = DuckpanelOptions("http://127.0.0.1:0", captureErrors = true)

    @Before fun install() = Thread.setDefaultUncaughtExceptionHandler(previous)

    @After fun restore() = Thread.setDefaultUncaughtExceptionHandler(original)

    @Test fun savesBeforeCaptureAndChainsAfterFiles() {
        var saved = false
        var files = emptyList<String>()
        Thread.setDefaultUncaughtExceptionHandler { _, _ ->
            files =
                app.filesDir
                    .walk()
                    .filter { it.parentFile?.name == "attachments" }
                    .map { it.extension }
                    .sorted()
                    .toList()
        }
        val client = Duckpanel.init(app, "key", options.copy(attachLogs = true))
        try {
            client.attachmentSource(
                object : AttachmentSource {
                    override fun screenshot(mask: Boolean) = null

                    override fun log(): List<String> {
                        saved = app.filesDir.walk().any { it.name == "state.json" && it.readText().contains("outer crash") }
                        return listOf("line")
                    }
                },
            )
            Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(Thread(), Exception("outer crash"))
            assertEquals(true, saved)
            assertEquals(listOf("bin", "json"), files)
        } finally {
            client.close().join()
        }
    }

    @Test fun nestedCrashAndThrowingSourceStillChain() {
        val client = Duckpanel.init(app, "key", options.copy(attachLogs = true))
        try {
            val handler = Thread.getDefaultUncaughtExceptionHandler()!!
            val thread = Thread()
            val outer = Exception("outer")
            val inner = Exception("inner")
            var reads = 0
            client.attachmentSource(
                object : AttachmentSource {
                    override fun screenshot(mask: Boolean) = null

                    override fun log(): Nothing {
                        if (++reads == 1) handler.uncaughtException(thread, inner)
                        error("failed")
                    }
                },
            )
            handler.uncaughtException(thread, outer)
            assertEquals(listOf(thread to inner, thread to outer), calls)
            assertEquals(1, reads)
        } finally {
            client.close().join()
        }
    }

    @Test fun disabled() {
        val client = Duckpanel.init(app, "key", options.copy(captureErrors = false))
        try {
            assertSame(client, Duckpanel.init(app, "key", options))
            assertSame(previous, Thread.getDefaultUncaughtExceptionHandler())
        } finally {
            client.close().join()
        }
    }

    @Test fun installsOnce() {
        val client = Duckpanel.init(app, "key", options)
        try {
            val handler = Thread.getDefaultUncaughtExceptionHandler()
            assertNotSame(previous, handler)
            assertSame(client, Duckpanel.init(app, "key", options))
            assertSame(handler, Thread.getDefaultUncaughtExceptionHandler())
        } finally {
            client.close().join()
        }
    }

    @Test fun chainsOnFailure() {
        val client = Duckpanel.init(app, "key", options.copy(beforeSend = { error("failed") }))
        try {
            val failure = Exception()
            val thread = Thread()
            Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(thread, failure)
            assertEquals(listOf(thread to failure), calls)
        } finally {
            client.close().join()
        }
    }

    @Test fun persistsBeforeChainingAndReplaysOnce() {
        checkReplay(Exception("crash"), reported = true)
    }

    @Test fun chainsCancellationWithoutReporting() {
        checkReplay(CancellationException("x"), reported = false)
    }

    @Test fun chainsCancellationSubclassWithoutReporting() {
        checkReplay(object : CancellationException("x") {}, reported = false)
    }

    @Test fun reportsWrappedCancellation() {
        checkReplay(RuntimeException("outer", CancellationException("inner")), reported = true)
    }

    private fun checkReplay(
        failure: Throwable,
        reported: Boolean,
    ) {
        val client = Duckpanel.init(app, "key", options)
        val thread = Thread()
        try {
            Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(thread, failure)
            assertEquals(listOf(thread to failure), calls)
        } finally {
            client.close().join()
        }
        assertEquals(reported, snapshot.orEmpty().contains("\$error"))
        // Restore exactly the bytes present at crash time, before graceful close.
        snapshot?.let { state ->
            app.filesDir
                .walkTopDown()
                .single { it.name == "state.json" }
                .writeText(state)
        }
        val bodies = LinkedBlockingQueue<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/batch") { exchange ->
            exchange.use {
                bodies.add(GZIPInputStream(it.requestBody).bufferedReader().readText())
                it.sendResponseHeaders(204, -1)
            }
        }
        server.start()
        try {
            val endpoint = "http://127.0.0.1:" + server.address.port
            repeat(2) {
                Duckpanel.init(app, "key", options.copy(endpoint = endpoint)).close().join()
            }
            if (!reported) {
                assertEquals(0, bodies.size)
                return
            }
            val event =
                Json
                    .parseToJsonElement(bodies.single())
                    .jsonObject
                    .getValue("events")
                    .jsonArray
                    .single()
                    .jsonObject
            assertEquals("\"\$error\"", event["event"].toString())
            val props = event.getValue("props").jsonObject
            assertEquals("\"exception\"", props["\$mechanism"].toString())
            assertEquals("true", props["\$fatal"].toString())
            assertEquals("false", props["\$handled"].toString())
        } finally {
            server.stop(0)
        }
    }
}
