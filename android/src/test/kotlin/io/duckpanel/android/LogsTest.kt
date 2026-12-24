package io.duckpanel.android

import io.duckpanel.DuckpanelOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = ScreenshotsTest.App::class)
class LogsTest {
    private class Child(
        private val status: Int = 0,
        private val hangs: Boolean = false,
    ) : Process() {
        val destroyed = CountDownLatch(1)

        override fun getInputStream() = "one\ntwo\n".byteInputStream()

        override fun getErrorStream() = "".byteInputStream()

        override fun getOutputStream() = ByteArrayOutputStream()

        override fun waitFor(): Int {
            if (hangs) destroyed.await()
            return status
        }

        override fun exitValue() = status

        override fun destroy() = destroyed.countDown()
    }

    @Test fun preservesInterruptWhileWaitingForLog() {
        val result =
            FutureTask {
                Thread.currentThread().interrupt()
                assertNull(readLog { Child(hangs = true) })
                Thread.currentThread().isInterrupted
            }
        Thread(result).start()
        assertTrue(result.get(2, TimeUnit.SECONDS))
    }

    @Test fun ownProcessOnDaemon() {
        var command = emptyList<String>()
        var worker: Thread? = null
        val lines =
            readLog { args ->
                worker = Thread.currentThread()
                command = args
                Child()
            }
        assertEquals(listOf("one", "two"), lines)
        assertEquals(listOf("logcat", "-d", "-t", "500", "--pid=${android.os.Process.myPid()}"), command)
        assertEquals("duckpanel-log", worker?.name)
        assertTrue(worker!!.isDaemon)
    }

    @Test(timeout = 5000)
    fun failuresDiscardOutputAndDestroyChild() {
        for (child in listOf(Child(1), Child(hangs = true))) {
            assertNull(readLog { child })
            assertEquals(0L, child.destroyed.count)
        }
        assertNull(readLog { error("unavailable") })
    }

    @Test fun logsOnlyNeverRegistersScreenshotsAndDisabledNeverRuns() {
        val app = RuntimeEnvironment.getApplication() as ScreenshotsTest.App
        for (enabled in listOf(false, true)) {
            var runs = 0
            val client =
                Duckpanel.init(
                    app,
                    "key",
                    DuckpanelOptions("http://127.0.0.1:0", attachLogs = enabled, attachOn = io.duckpanel.AttachOn.ALL),
                    runLogcat = {
                        runs++
                        Child()
                    },
                    sessionClock = System::currentTimeMillis,
                )
            try {
                client.captureError(Exception())
                assertEquals(if (enabled) 1 else 0, runs)
                assertEquals(0, app.registrations)
            } finally {
                client.close().join()
            }
        }
    }
}
