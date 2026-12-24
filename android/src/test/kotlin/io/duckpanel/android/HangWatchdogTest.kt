package io.duckpanel.android

import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
class HangWatchdogTest {
    @Test fun samplesMainOnceBeforeRecovery() {
        var now = 0L
        val reports = mutableListOf<Long>()
        val stacks = mutableListOf<Array<StackTraceElement>>()
        val dog = HangWatchdog({ reports.add(it) }, { now }, hangErrorMs = { 2000 }, onStack = { stacks.add(it) })
        dog.check()
        now = 1999
        dog.check()
        assertTrue(stacks.isEmpty())
        now = 2000
        dog.check()
        dog.check()
        assertTrue(stacks.single().any { it.methodName.contains("samplesMainOnceBeforeRecovery") })
        assertTrue(reports.isEmpty())
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(2000L), reports)
    }

    @Test fun disabledAndFailedStackReads() {
        for (threshold in listOf(null, 2000L)) {
            var now = 0L
            var reads = 0
            var stacks = 0
            val reports = mutableListOf<Long>()
            val dog =
                HangWatchdog(
                    { reports.add(it) },
                    { now },
                    hangErrorMs = { threshold },
                    stack = {
                        reads++
                        error("stack unavailable")
                    },
                    onStack = { stacks++ },
                )
            dog.check()
            now = 2100
            dog.check()
            dog.check()
            assertEquals(if (threshold == null) 0 else 1, reads)
            assertEquals(0, stacks)
            assertTrue(reports.isEmpty())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(if (threshold == null) listOf(2100L) else emptyList(), reports)
        }
    }

    @Test fun debuggerInvalidatesPendingTick() {
        var now = 0L
        var attached = false
        var marked = false
        var reads = 0
        var reports = 0
        val dog =
            HangWatchdog(
                { reports++ },
                { now },
                hangErrorMs = { 2000 },
                stack = {
                    reads++
                    emptyArray()
                },
                isDebugger = { attached },
                onDebugged = { marked = true },
            )
        dog.check()
        attached = true
        now = 2100
        dog.check()
        attached = false
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(marked)
        assertEquals(0, reads)
        assertEquals(0, reports)
    }

    @Test fun oneOutstandingTickAndMinimumLag() {
        var now = 0L
        val reports = mutableListOf<Long>()
        val dog =
            HangWatchdog({
                reports.add(it)
                error("recorder failure")
            }, { now })
        for (lag in listOf(600L, 249L, 250L)) {
            assertEquals(100L, dog.check())
            now += lag
            dog.check()
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertEquals(listOf(600L, 250L), reports)
    }

    @Test fun stopInterruptsDaemon() {
        val dog = HangWatchdog({})
        dog.start()
        val worker = checkNotNull(dog.thread)
        assertTrue(worker.isDaemon)
        assertEquals("duckpanel-watchdog", worker.name)
        dog.stop()
        worker.join(5000)
        assertTrue(!worker.isAlive)
    }
}
