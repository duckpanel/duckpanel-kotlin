package io.duckpanel.android

import android.os.Handler
import android.os.Looper
import android.os.SystemClock

internal class HangWatchdog(
    private val report: (Long) -> Unit,
    private val clock: () -> Long = SystemClock::uptimeMillis,
    private val post: (Runnable) -> Unit = Handler(Looper.getMainLooper())::post,
    private val hangErrorMs: () -> Long? = { null },
    private val onStack: (Array<StackTraceElement>) -> Unit = {},
    private val stack: () -> Array<StackTraceElement> = { Looper.getMainLooper().thread.stackTrace },
    private val isDebugger: () -> Boolean = android.os.Debug::isDebuggerConnected,
    private val onDebugged: () -> Unit = {},
    private val discardStack: () -> Unit = {},
) {
    @Volatile var thread: Thread? = null
        private set

    private var stopped = false

    private class Tick(
        val postedAt: Long,
    ) {
        var sampled = false
    }

    private var pending: Tick? = null

    private inline fun safely(action: () -> Unit) {
        runCatching(action).getOrElse { Unit }
    }

    private fun debugging(): Boolean {
        if (!isDebugger()) return false
        val tick = pending
        pending = null
        safely(onDebugged)
        if (tick?.sampled == true) safely(discardStack)
        return true
    }

    @Synchronized fun check(): Long {
        safely {
            if (stopped || debugging()) return@safely
            val tick = pending
            if (tick == null) {
                val next = Tick(clock())
                pending = next
                runCatching { post { safely { deliver(next) } } }.onFailure { pending = null }
            } else if (!tick.sampled) {
                val threshold = hangErrorMs() ?: return@safely
                if (clock() - tick.postedAt >= threshold) {
                    tick.sampled = true
                    runCatching { onStack(stack()) }.onFailure { pending = null }
                }
            }
        }
        return 100
    }

    @Synchronized private fun deliver(tick: Tick) {
        if (pending !== tick || debugging()) return
        pending = null
        val lag = clock() - tick.postedAt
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
