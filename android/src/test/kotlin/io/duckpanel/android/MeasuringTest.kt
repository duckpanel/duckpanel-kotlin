package io.duckpanel.android

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.FrameMetrics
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
import org.robolectric.shadows.FrameMetricsBuilder
import org.robolectric.shadows.ShadowWindow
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

@OptIn(io.duckpanel.DuckpanelInternal::class)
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

    private fun Thread.assertStopped() {
        join(5000)
        assertTrue(!isAlive)
    }

    private fun debugged(): String {
        client.hasOptedOut().join()
        val run = app.filesDir.walk().single { it.name == "run.json" }
        return Json.parseToJsonElement(run.readText()).jsonObject.field("debugger")
    }

    @Test fun debuggerAtLaunchMarksRun() {
        client = Duckpanel.init(app, "key", options, isDebugger = { true }, sessionClock = System::currentTimeMillis)
        assertEquals("true", debugged())
    }

    private fun heldTick(debug: Boolean) {
        var now = 0L
        var attached = false
        client = Duckpanel.init(app, "key", options, { now }, isDebugger = { attached }, sessionClock = System::currentTimeMillis)
        client.hasOptedOut().join()
        buildActivity(HomeActivity::class.java).create().start()
        val dog = checkNotNull(measuring().watchdog)
        dog.check()
        attached = debug
        now = 2100
        dog.check()
        shadowOf(Looper.getMainLooper()).idle()
        client.flush().join()
    }

    @Test fun debuggerAfterSamplingClearsSavedHang() {
        var now = 0L
        var attached = false
        client = Duckpanel.init(app, "key", options, { now }, isDebugger = { attached }, sessionClock = System::currentTimeMillis)
        client.hasOptedOut().join()
        buildActivity(HomeActivity::class.java).create().start()
        val dog = checkNotNull(measuring().watchdog)
        dog.check()
        now = 2100
        dog.check()
        client.hasOptedOut().join()
        val saved = app.filesDir.walk().single { it.name == "hang.json" }
        attached = true
        dog.check()
        shadowOf(Looper.getMainLooper()).idle()
        client.flush().join()
        assertTrue(!saved.exists())
        assertTrue(events.isEmpty())
    }

    @Test fun recoveredHangSendsNumberAndError() {
        heldTick(false)
        assertEquals(1, events.count { it.field("event") == "\$hang" })
        val props = events.map { it.getValue("props").jsonObject }
        assertEquals(1, props.count { it["\$error_type"]?.jsonPrimitive?.content == "Hang" })
    }

    @Test fun debuggerDuringHangMarksRunAndSuppressesBothEvents() {
        heldTick(true)
        assertEquals("true", debugged())
        assertTrue(events.isEmpty())
    }

    @Test fun watchdogFollowsActivityAndConsent() {
        var now = 0L
        var posts = 0
        val posted = CountDownLatch(1)
        val main = Handler(Looper.getMainLooper())
        client = io.duckpanel.Duckpanel().init("key", options.copy(storageDirectory = app.cacheDir))
        val hook =
            Measuring(app, client, options.performance, { now }, 0, false) {
                posts++
                main.post(it)
                posted.countDown()
            }
        hook.start()
        try {
            client.hasOptedOut().join()
            val dog = checkNotNull(hook.watchdog)
            val home = buildActivity(HomeActivity::class.java).create()
            assertEquals(null, dog.thread)
            home.start()
            val first = checkNotNull(dog.thread)
            assertTrue(posted.await(5, SECONDS))
            now = 800
            shadowOf(main.looper).idle()
            client.flush().join()
            val props = events.single { it.field("event") == "\$hang" }.getValue("props").jsonObject
            assertEquals("800", props.field("\$duration_ms"))
            assertEquals("HomeActivity", props.field("\$screen_name"))
            home.resume().pause().stop()
            first.assertStopped()
            shadowOf(main.looper).idle()
            val count = posts
            dog.check()
            assertEquals(count, posts)
            home.restart().start()
            val second = checkNotNull(dog.thread)
            client.optOut().join()
            second.assertStopped()
            client.optIn().join()
            assertTrue(checkNotNull(dog.thread).isAlive)
        } finally {
            val last = hook.watchdog?.thread
            hook.stop()
            last?.assertStopped()
        }
    }

    @Test fun savedOptOutAndDisabledHangsPreventStartupAndCloseStopsWorker() {
        client = Duckpanel.init(app, "key", options.copy(performance = PerformanceOptions(hangs = false)))
        buildActivity(HomeActivity::class.java).create().start()
        assertEquals(null, measuring().watchdog)
        client.optOut().join()
        client.close().join()
        shadowOf(Looper.getMainLooper()).idle()
        client = Duckpanel.init(app, "key", options)
        buildActivity(HomeActivity::class.java).create().start()
        assertTrue(client.hasOptedOut().join())
        val dog = checkNotNull(measuring().watchdog)
        assertEquals(null, dog.thread)
        client.optIn().join()
        val worker = checkNotNull(dog.thread)
        client.close().join()
        shadowOf(Looper.getMainLooper()).idle()
        worker.assertStopped()
    }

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

    private fun Window.frameListeners() =
        ShadowWindow::class.java.getDeclaredField("onFrameMetricsAvailableListeners").run {
            isAccessible = true
            (get(shadowOf(this@frameListeners)) as Set<*>).size
        }

    private fun Window.frame(ms: Long) {
        val metrics = FrameMetricsBuilder().setMetric(FrameMetrics.DRAW_DURATION, ms * 1_000_000).build()
        assertEquals(ms * 1_000_000, metrics.getMetric(FrameMetrics.TOTAL_DURATION))
        shadowOf(this).reportOnFrameMetricsAvailable(metrics, 2)
    }

    private fun Measuring.frameHandler() =
        Measuring::class.java.getDeclaredField("frameHandler").run {
            isAccessible = true
            get(this@frameHandler) as Handler?
        }

    private fun measuring(): Measuring {
        val callbacks = android.app.Application::class.java.getDeclaredField("mActivityLifecycleCallbacks")
        callbacks.isAccessible = true
        return (callbacks.get(app) as List<*>).filterIsInstance<Measuring>().single()
    }

    private val framesOnly = PerformanceOptions(appStart = false, screenLoad = false)

    @Test fun framesSummarizeDeliveredDurationsAndSurviveRecorderFailure() {
        var now = 0.0
        client =
            io.duckpanel
                .Duckpanel(monotonicClock = {
                    check(now >= 0)
                    now
                })
                .init("key", options.copy(performance = framesOnly, storageDirectory = app.cacheDir))
        client.sampled().join()
        val hook = Measuring(app, client, framesOnly, processStart = 0, coldCandidate = false)
        hook.start()
        try {
            val home = buildActivity(HomeActivity::class.java).create().start().resume()
            val window = home.get().window
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, window.frameListeners())
            now = -1.0
            window.frame(9)
            now = 0.0
            window.frame(3)
            window.frame(16)
            window.frame(701)
            client.hasOptedOut().join()
            now = 60_001.0
            client.checkDue()
            client.flush().join()
            assertEquals("\$frame_stats", events.single().field("event"))
            val props = events.single().getValue("props").jsonObject
            assertEquals("HomeActivity", props.field("\$scene"))
            assertEquals("[1,0,0,1,0,0,0,0,0,0,0,0,0,1,0,0]", props.getValue("\$buckets").toString())
            home.pause().stop()
            assertEquals(0, window.frameListeners())
        } finally {
            hook.stop()
        }
    }

    @Test fun closeStopsFrameThreadAndDetachesWindow() {
        client = Duckpanel.init(app, "key", options.copy(performance = framesOnly))
        client.sampled().join()
        val home = buildActivity(HomeActivity::class.java).create().start().resume()
        shadowOf(Looper.getMainLooper()).idle()
        val window = home.get().window
        assertEquals(1, window.frameListeners())
        val looper = checkNotNull(measuring().frameHandler()).looper
        assertTrue(looper !== Looper.getMainLooper())
        assertEquals("duckpanel-frames", looper.thread.name)
        client.close().join()
        shadowOf(Looper.getMainLooper()).idle()
        looper.thread.join(10_000)
        assertTrue(!looper.thread.isAlive)
        assertEquals(0, window.frameListeners())
    }

    @Test fun disabledOrSampledOutFramesInstallNothing() {
        for (enabled in listOf(false, true)) {
            val config = options.copy(performance = framesOnly.copy(frames = enabled), performanceSampleRate = if (enabled) 0.0 else 1.0)
            client = Duckpanel.init(app, "key", config)
            client.sampled().join()
            val home = buildActivity(HomeActivity::class.java).create().start().resume()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(0, home.get().window.frameListeners())
            assertEquals(null, measuring().frameHandler())
            client.close().join()
            shadowOf(Looper.getMainLooper()).idle()
        }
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
        client = Duckpanel.init(app, "key", startsOnly, { 912L }, 100L, foreground, sessionClock = System::currentTimeMillis)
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
        client = Duckpanel.init(app, "key", startsOnly, { 912L }, 100L, { true }, sessionClock = System::currentTimeMillis)
        home
            .start()
            .resume()
            .get()
            .draw()
        assertTrue(starts().isEmpty())
    }

    @Test fun warmReturnWithNewActivityIncludesCreation() {
        var now = 100L
        client = Duckpanel.init(app, "key", startsOnly, { now }, 100L, { false }, sessionClock = System::currentTimeMillis)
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
