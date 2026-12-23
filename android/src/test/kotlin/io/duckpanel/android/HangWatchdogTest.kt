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
