package io.duckpanel.android

import androidx.lifecycle.Lifecycle.Event.ON_START
import androidx.lifecycle.Lifecycle.Event.ON_STOP
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ProcessLifecycleOwner
import com.sun.net.httpserver.HttpServer
import io.duckpanel.DuckpanelOptions
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
class BackgroundTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val lifecycle get() = ProcessLifecycleOwner.get().lifecycle as LifecycleRegistry
    private val state get() = app.filesDir.walkTopDown().single { it.name == "state.json" }

    @Test
    fun stopSavesBeforeReturningAndDoesNotWaitForHttp() {
        val timedOut = AtomicBoolean()
        val received = CountDownLatch(1)
        val release = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/batch") { exchange ->
            exchange.use {
                check(it.requestBody.readBytes().isNotEmpty())
                received.countDown()
                if (!release.await(10, SECONDS)) timedOut.set(true)
                it.sendResponseHeaders(204, -1)
            }
        }
        server.start()
        val client = Duckpanel.init(app, "key", DuckpanelOptions("http://127.0.0.1:${server.address.port}"))
        try {
            lifecycle.handleLifecycleEvent(ON_START)
            client.track("pending").join()
            lifecycle.handleLifecycleEvent(ON_STOP)
            assertTrue(state.readText().contains("pending"))
            assertTrue(received.await(3, SECONDS))
            release.countDown()
            client.close().get(5, SECONDS)
            assertTrue(!timedOut.get())
            state.writeText("closed")
            lifecycle.handleLifecycleEvent(ON_START)
            lifecycle.handleLifecycleEvent(ON_STOP)
            assertEquals("closed", state.readText())
        } finally {
            release.countDown()
            client.close().join()
            server.stop(0)
        }
    }

    @Test
    fun foregroundAfterIdleStartsNewSession() {
        var now = 0L
        val client = Duckpanel.init(app, "key", DuckpanelOptions("http://127.0.0.1:0")) { now }

        fun session() =
            Json
                .parseToJsonElement(state.readText())
                .jsonObject
                .getValue("batches")
                .jsonArray
                .last()
                .jsonObject
                .getValue("events")
                .jsonArray
                .single()
                .jsonObject
                .getValue("props")
                .jsonObject
                .getValue("\$session_id")
        try {
            lifecycle.handleLifecycleEvent(ON_START)
            client.track("first").join()
            lifecycle.handleLifecycleEvent(ON_STOP)
            val first = session()
            now = 1800000L
            lifecycle.handleLifecycleEvent(ON_START)
            lifecycle.handleLifecycleEvent(ON_STOP)
            now++
            lifecycle.handleLifecycleEvent(ON_START)
            client.track("boundary").join()
            lifecycle.handleLifecycleEvent(ON_STOP)
            assertEquals(first, session())
            now += 1800001L
            lifecycle.handleLifecycleEvent(ON_START)
            client.track("second").join()
            lifecycle.handleLifecycleEvent(ON_STOP)
            assertNotEquals(first, session())
        } finally {
            client.close().join()
        }
    }
}
