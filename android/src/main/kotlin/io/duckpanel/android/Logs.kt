package io.duckpanel.android

import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal fun readLog(runLogcat: (List<String>) -> Process): List<String>? {
    val process = AtomicReference<Process>()
    val task =
        FutureTask {
            val child = runLogcat(listOf("logcat", "-d", "-t", "500", "--pid=${android.os.Process.myPid()}"))
            process.set(child)
            try {
                if (Thread.currentThread().isInterrupted) return@FutureTask null
                val lines = child.inputStream.bufferedReader().use { it.readLines() }
                lines.takeIf { child.waitFor() == 0 }
            } finally {
                child.destroy()
            }
        }
    return try {
        Thread(task, "duckpanel-log").apply {
            isDaemon = true
            start()
        }
        task.get(1000, TimeUnit.MILLISECONDS)
    } catch (failure: Throwable) {
        task.cancel(true)
        runCatching { process.get()?.destroy() }.getOrDefault(Unit)
        if (failure is InterruptedException) Thread.currentThread().interrupt()
        null
    }
}
