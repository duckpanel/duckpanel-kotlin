package io.duckpanel.android

import android.os.Handler
import android.os.Looper
import android.os.SystemClock

internal class HangWatchdog(
    private val report: (Long) -> Unit,
    private val clock: () -> Long = SystemClock::uptimeMillis,
    private val post: (Runnable) -> Unit = Handler(Looper.getMainLooper())::post,
) {
    @Volatile var thread: Thread? = null
        private set

    private var stopped = false
    private var pending: Any? = null

    private inline fun safely(action: () -> Unit) {
        runCatching(action).getOrElse { Unit }
    }

    @Synchronized fun check(): Long {
        if (!stopped && pending == null) {
            runCatching {
                val postedAt = clock()
                val tick = Any()
                pending = tick
                post { safely { deliver(tick, postedAt) } }
            }.getOrElse { pending = null }
        }
        return 100
    }

    @Synchronized private fun deliver(
        tick: Any,
        postedAt: Long,
    ) {
        if (pending !== tick) return
        pending = null
        val lag = clock() - postedAt
        if (lag >= 250) report(lag)
    }

    @Synchronized fun start() {
        if (thread != null) return
        stopped = false
        thread =
            Thread({
                try {
                    while (thread === Thread.currentThread()) Thread.sleep(check())
                } catch (_: InterruptedException) {
                    // Stopped between ticks.
                }
            }, "duckpanel-watchdog").apply { isDaemon = true }
        thread?.start()
    }

    @Synchronized fun stop() {
        stopped = true
        pending = null
        thread?.interrupt()
        thread = null
    }
}
