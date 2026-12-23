package io.duckpanel.android

import android.app.Activity
import android.os.Bundle
import android.os.Looper
import android.view.Window
import com.sun.net.httpserver.HttpServer
import io.duckpanel.DuckpanelClient
import io.duckpanel.DuckpanelOptions
import io.duckpanel.PerformanceOptions
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric.buildActivity
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.LooperMode
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread

class HomeActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setContentView(android.view.View(this))
    }
}

class SecondActivity : Activity()

@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
class MeasuringTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val options =
        DuckpanelOptions(
            "http://127.0.0.1:${server.address.port}",
            captureErrors = true,
            performance = PerformanceOptions(appStart = false),
        )
    private lateinit var client: DuckpanelClient

    @After fun close() {
        if (::client.isInitialized) client.close().join()
        server.stop(0)
    }

    private fun JsonObject.field(key: String) = getValue(key).jsonPrimitive.content

    @Test fun activityNamesAndManualOverride() {
        lateinit var report: JsonObject
        client =
            Duckpanel.init(
                app,
                "key",
                options.copy(beforeSend = {
                    report = it
                    null
                }),
            )

        fun checkScreens(vararg names: String) {
            client.captureError(Exception())
            assertEquals(names.last(), report.field("\$screen_name"))
            assertEquals(names.toList(), report.getValue("\$trail").jsonArray.map { it.jsonObject.field("message") })
        }
        val home = buildActivity(HomeActivity::class.java).create()
        checkScreens("HomeActivity")
        home.start().resume().recreate()
        checkScreens("HomeActivity")
        home.pause()
        val second = buildActivity(SecondActivity::class.java).setup()
        second.pause().stop().destroy()
        home.resume()
        checkScreens("HomeActivity", "SecondActivity", "HomeActivity")
        client.screen("Manual")
        home
            .pause()
            .stop()
            .restart()
            .start()
            .resume()
        checkScreens("HomeActivity", "SecondActivity", "HomeActivity", "Manual")
    }

    private val events = mutableListOf<JsonObject>()

    init {
        server.createContext("/v1/batch") { exchange ->
            exchange.use {
                val body = GZIPInputStream(it.requestBody).reader().readText()
                events.addAll(
                    Json
                        .parseToJsonElement(body)
                        .jsonObject
                        .getValue("events")
                        .jsonArray
                        .map { event -> event.jsonObject },
                )
                it.sendResponseHeaders(202, -1)
            }
        }
        server.start()
    }

    private fun Activity.draw() = window.decorView.viewTreeObserver.dispatchOnDraw()

    private val startsOnly = options.copy(performance = PerformanceOptions(screenLoad = false))

    private fun starts(): List<Pair<String, String>> {
        client.flush().join()
        return events.map {
            assertEquals("\$app_start", it.field("event"))
            val props = it.getValue("props").jsonObject
            props.field("\$start_kind") to props.field("\$duration_ms")
        }
    }

    private fun launch(foreground: () -> Boolean) {
        client = Duckpanel.init(app, "key", startsOnly, { 912L }, 100L, foreground, System::currentTimeMillis)
        val home = buildActivity(HomeActivity::class.java).create().start().resume()
        home.get().draw()
        home.get().draw()
    }

    @Test fun coldOnlyOnFirstDraw() {
        launch { true }
        assertEquals(listOf("cold" to "812"), starts())
    }

    @Test fun backgroundLaunchSkipsCold() {
        launch { false }
        assertTrue(starts().isEmpty())
    }

    @Test fun failedImportanceCheckSkipsCold() {
        launch { error("importance") }
        assertTrue(starts().isEmpty())
    }

    @Test fun initAfterCreationSkipsCold() {
        val home = buildActivity(HomeActivity::class.java).create()
        client = Duckpanel.init(app, "key", startsOnly, { 912L }, 100L, { true }, System::currentTimeMillis)
        home
            .start()
            .resume()
            .get()
            .draw()
        assertTrue(starts().isEmpty())
    }

    @Test fun warmReturnWithNewActivityIncludesCreation() {
        var now = 100L
        client = Duckpanel.init(app, "key", startsOnly, { now }, 100L, { false }, System::currentTimeMillis)
        val home = buildActivity(HomeActivity::class.java).create().start().resume()
        home.pause().stop().destroy()
        now = 5000
        val second = buildActivity(SecondActivity::class.java).create()
        now = 5100
        second.start().resume()
        now = 5300
        second.get().draw()
        assertEquals(listOf("warm" to "300"), starts())
    }

    @Test fun warmOnlyAfterBackground() {
        var now = 100L
        client = Duckpanel.init(app, "key", startsOnly, { now }, 100L, { false }, sessionClock = System::currentTimeMillis)
        val home = buildActivity(HomeActivity::class.java).create().start().resume()
        home.get().draw()
        home.recreate()
        home.get().draw()
        home.pause()
        val second = buildActivity(SecondActivity::class.java).create().start().resume()
        second.get().draw()
        second.pause().stop().destroy()
        home.resume().pause().stop()
        now = 5000
        home.restart().start().resume()
        now = 5300
        home.get().draw()
        assertEquals(listOf("warm" to "300"), starts())
    }

    @Test fun nextDrawTimesOnlyLatestForegroundScreen() {
        var now = 1000L
        client = Duckpanel.init(app, "key", options, { now }, sessionClock = System::currentTimeMillis)
        val home = buildActivity(HomeActivity::class.java).create().start().resume()
        now = 1240
        home.get().draw()
        home.get().draw()
        now = 2000
        client.screen("Cart")
        now = 2100
        home.get().draw()
        client.screen("First")
        now = 2200
        client.screen("Second")
        now = 2250
        home.get().draw()
        home.pause().stop()
        client.screen("Background")
        home.restart().start().resume()
        home.get().draw()
        client.flush().join()
        assertEquals(
            listOf("HomeActivity" to "240", "Cart" to "100", "Second" to "50"),
            events.map {
                assertEquals("\$screen_load", it.field("event"))
                val props = it.getValue("props").jsonObject
                props.field("\$screen_name") to props.field("\$duration_ms")
            },
        )
    }

    private fun Activity.listeners() =
        android.view.ViewTreeObserver::class.java.getDeclaredField("mOnDrawListeners").run {
            isAccessible = true
            (get(window.decorView.viewTreeObserver) as? List<*>)?.size ?: 0
        }

    @Test fun disabledAddsNoListener() {
        client = Duckpanel.init(app, "key", options.copy(performance = PerformanceOptions(screenLoad = false, appStart = false)))
        val home =
            buildActivity(HomeActivity::class.java)
                .create()
                .start()
                .resume()
                .get()
        client.screen("Cart")
        assertEquals(0, home.listeners())
    }

    @Test fun closeDetachesHooks() {
        var reads = 0
        client =
            Duckpanel.init(app, "key", options, {
                ++reads
                0L
            }, sessionClock = System::currentTimeMillis)
        val home =
            buildActivity(HomeActivity::class.java)
                .create()
                .start()
                .resume()
                .get()
        assertEquals(1, home.listeners())
        client.close().join()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, home.listeners())
        val before = reads
        client.screen("Late")
        buildActivity(SecondActivity::class.java).setup()
        assertEquals(before, reads)
        val callbacks = android.app.Application::class.java.getDeclaredField("mActivityLifecycleCallbacks")
        callbacks.isAccessible = true
        assertTrue((callbacks.get(app) as List<*>).none { it is Measuring })
    }

    @Test fun throwingClockCannotBreakLifecycle() {
        var calls = 0
        client =
            Duckpanel.init(app, "key", options, {
                calls++
                error("clock")
            }, sessionClock = System::currentTimeMillis)
        val home = buildActivity(HomeActivity::class.java).create().start().resume()
        home.get().draw()
        home.pause().stop().destroy()
        assertTrue(calls > 0)
    }

    @Test fun mainCallbacksReturnWhileWorkerIsBlocked() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val released =
            java.util.concurrent.atomic
                .AtomicBoolean()
        client =
            Duckpanel.init(
                app,
                "key",
                options.copy(beforeSend = {
                    entered.countDown()
                    released.set(release.await(10, SECONDS))
                    null
                }),
            )
        val worker = thread { client.captureError(Exception()) }
        try {
            assertTrue(entered.await(10, SECONDS))
            buildActivity(HomeActivity::class.java)
                .create()
                .start()
                .resume()
                .get()
                .draw()
        } finally {
            release.countDown()
            worker.join()
        }
        assertTrue(released.get())
    }

    @Test fun failedDrawClockDoesNotDisableLaterLoads() {
        var now = 1L
        client =
            Duckpanel.init(app, "key", options, {
                check(now > 0)
                now
            }, sessionClock = System::currentTimeMillis)
        val home =
            buildActivity(HomeActivity::class.java)
                .create()
                .start()
                .resume()
                .get()
        now = 0
        home.draw()
        now = 10
        client.screen("Retry")
        now = 20
        home.draw()
        client.flush().join()
        assertEquals(
            "Retry",
            events
                .single()
                .getValue("props")
                .jsonObject
                .field("\$screen_name"),
        )
    }
}
