package io.duckpanel.android

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.ViewTreeObserver
import android.view.Window
import io.duckpanel.DuckpanelClient
import io.duckpanel.DuckpanelInternal
import io.duckpanel.PerformanceOptions

@OptIn(DuckpanelInternal::class)
internal class Measuring(
    private val app: Application,
    private val client: DuckpanelClient,
    private val options: PerformanceOptions,
    private val clock: () -> Long = SystemClock::uptimeMillis,
    private val processStart: Long,
    coldCandidate: Boolean,
    isDebugger: () -> Boolean = android.os.Debug::isDebuggerConnected,
    post: (Runnable) -> Unit = Handler(Looper.getMainLooper())::post,
) : Application.ActivityLifecycleCallbacks {
    private val main = Handler(Looper.getMainLooper())
    val watchdog =
        if (options.hangs) {
            HangWatchdog(
                { client.recordHang(it.toDouble()) },
                clock,
                post,
                hangErrorMs = client::hangErrorMs,
                onStack = client::hangStack,
                isDebugger = isDebugger,
                onDebugged = client::markDebugged,
                // A duration below both thresholds clears the saved candidate without emitting events.
                discardStack = { client.recordHang(0.0) },
            )
        } else {
            null
        }
    private var optedOut = true

    @Synchronized private fun updateWatchdog(choice: Boolean? = null) {
        if (choice != null) optedOut = choice
        if (started > 0 && !optedOut) watchdog?.start() else watchdog?.stop()
    }

    private var frameHandler: Handler? = null
    private val windows = mutableSetOf<Window>()
    private val frameListener =
        Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
            safely { client.recordFrame(metrics.getMetric(FrameMetrics.TOTAL_DURATION) / 1e6) }
        }

    private var lastName: String? = null
    private var resumed: Activity? = null
    private var pending: Long? = null
    private var cold = options.appStart && coldCandidate
    private var background = false
    private var startTime: Long? = null
    private val awaitingDraw get() = pending != null || startTime != null
    private var cancel: (() -> Unit)? = null

    @Volatile private var started = 0

    @Volatile private var sampled: Boolean? = null
    private var creating = false

    private inline fun safely(action: () -> Unit) {
        runCatching(action).getOrElse { Unit }
    }

    private var nativeConsent: ((Boolean) -> Unit)? = null

    fun start(nativeConsent: ((Boolean) -> Unit)? = null) {
        this.nativeConsent = nativeConsent
        if (options.hangs || nativeConsent != null) {
            client.onConsent { choice ->
                if (options.hangs) safely { updateWatchdog(choice) }
                safely { nativeConsent?.invoke(choice) }
            }
        }
        if (options.screenLoad || options.frames) {
            client.sampled().thenAccept { enabled ->
                main.post {
                    sampled = enabled
                    if (enabled) windows.forEach { safely { addFrames(it) } } else windows.clear()
                }
            }
        }
        if (options.screenLoad) {
            client.onScreen {
                val onMain = Looper.myLooper() == main.looper
                if (sampled != false && (started > 0 || (onMain && creating))) {
                    val time = clock()
                    if (onMain) begin(time) else main.post { safely { if (started > 0) begin(time) } }
                }
            }
        }
        app.registerActivityLifecycleCallbacks(this)
    }

    fun stop() {
        app.unregisterActivityLifecycleCallbacks(this)
        client.onScreen(null)
        windows.toList().forEach { removeFrames(it) }
        frameHandler?.looper?.quit()
        frameHandler = null
        started = 0
        if (options.hangs) client.onConsent(nativeConsent)
        updateWatchdog()
        resumed = null
        pending = null
        startTime = null
        cancel?.invoke()
        cancel = null
    }

    private fun addFrames(window: Window) {
        val handler =
            frameHandler ?: Handler(HandlerThread("duckpanel-frames").apply { start() }.looper)
                .also { frameHandler = it }
        window.addOnFrameMetricsAvailableListener(frameListener, handler)
    }

    private fun removeFrames(window: Window) {
        if (windows.remove(window) && frameHandler != null) {
            safely { window.removeOnFrameMetricsAvailableListener(frameListener) }
        }
    }

    private fun begin(time: Long) {
        pending = time
        resumed?.let { watch(it) }
    }

    private fun watch(activity: Activity) {
        if (!awaitingDraw || cancel != null) return
        cancel =
            whenDrawn(activity) { draw ->
                cancel = null
                val from = pending
                pending = null
                val start = startTime
                startTime = null
                if (start != null) {
                    val kind = if (cold) "cold" else "warm"
                    cold = false
                    safely { client.recordAppStart((draw - start).toDouble(), kind) }
                }
                if (from != null && sampled != false) client.recordScreenLoad((draw - from).toDouble())
            }
    }

    internal fun whenDrawn(
        activity: Activity,
        action: (Long) -> Unit,
    ): (() -> Unit)? {
        val view = activity.window.peekDecorView() ?: return null
        var active = true
        val listener =
            object : ViewTreeObserver.OnDrawListener {
                override fun onDraw() {
                    if (!active) return
                    val draw = runCatching(clock).getOrNull() ?: return
                    active = false
                    main.post { safely { view.viewTreeObserver.removeOnDrawListener(this) } }
                    safely { action(draw) }
                }
            }
        view.viewTreeObserver.addOnDrawListener(listener)
        return {
            active = false
            main.post { safely { view.viewTreeObserver.removeOnDrawListener(listener) } }
        }
    }

    private fun name(activity: Activity) {
        val name = activity.javaClass.simpleName
        if (lastName != name) {
            lastName = name
            client.screen(name)
        }
    }

    override fun onActivityCreated(
        activity: Activity,
        state: Bundle?,
    ) {
        safely {
            if (cold) startTime = processStart
            if (background) startTime = clock()
            creating = true
            try {
                name(activity)
            } finally {
                creating = false
            }
        }
    }

    override fun onActivityStarted(activity: Activity) {
        safely {
            if (started++ == 0) {
                updateWatchdog()
                if (startTime == null) cold = false
                if (background) {
                    background = false
                    if (startTime == null) startTime = clock()
                }
            }
        }
    }

    override fun onActivityResumed(activity: Activity) {
        safely {
            resumed = activity
            name(activity)
            watch(activity)
            if (awaitingDraw && cancel == null) main.post { safely { if (resumed === activity) watch(activity) } }
            val window = activity.window
            if (options.frames && sampled != false && window.peekDecorView() != null && windows.add(window) && sampled == true) {
                addFrames(window)
            }
        }
    }

    override fun onActivityPaused(activity: Activity) {
        safely {
            if (resumed === activity) {
                resumed = null
                cancel?.invoke()
                cancel = null
            }
        }
    }

    override fun onActivityStopped(activity: Activity) {
        safely {
            removeFrames(activity.window)
            if (started > 0) started--
            if (started == 0) {
                updateWatchdog()
                pending = null
                cold = false
                startTime = null
                background = options.appStart && !activity.isChangingConfigurations
            }
        }
    }

    override fun onActivityDestroyed(activity: Activity) {
        safely { removeFrames(activity.window) }
    }

    override fun onActivitySaveInstanceState(
        activity: Activity,
        state: Bundle,
    ) = Unit
}
