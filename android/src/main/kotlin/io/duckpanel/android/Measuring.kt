package io.duckpanel.android

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ViewTreeObserver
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
) : Application.ActivityLifecycleCallbacks {
    private val main = Handler(Looper.getMainLooper())
    private var lastName: String? = null
    private var resumed: Activity? = null
    private var pending: Long? = null
    private var cold = options.appStart && coldCandidate
    private var background = false
    private var startTime: Long? = null
    private val awaitingDraw get() = pending != null || startTime != null
    private var cancel: (() -> Unit)? = null

    @Volatile private var started = 0

    @Volatile private var sampled = true
    private var creating = false

    private inline fun safely(action: () -> Unit) {
        runCatching(action).getOrElse { Unit }
    }

    fun start() {
        if (options.screenLoad) {
            client.sampled().thenAccept { sampled = it }
            client.onScreen {
                val onMain = Looper.myLooper() == main.looper
                if (sampled && (started > 0 || (onMain && creating))) {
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
        started = 0
        resumed = null
        pending = null
        startTime = null
        cancel?.invoke()
        cancel = null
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
                if (from != null && sampled) client.recordScreenLoad((draw - from).toDouble())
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
            if (started > 0) started--
            if (started == 0) {
                pending = null
                cold = false
                startTime = null
                background = options.appStart && !activity.isChangingConfigurations
            }
        }
    }

    override fun onActivityDestroyed(activity: Activity) = Unit

    override fun onActivitySaveInstanceState(
        activity: Activity,
        state: Bundle,
    ) = Unit
}
