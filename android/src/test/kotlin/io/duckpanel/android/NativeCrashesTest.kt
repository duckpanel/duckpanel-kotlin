package io.duckpanel.android

import io.duckpanel.DuckpanelOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class NativeCrashesTest {
    @Test fun missingLibraryWarnsOnceAndJavaCaptureStillWorks() {
        val warnings = mutableListOf<String>()
        val native = NativeCrashes({ warnings.add(it) }) { throw UnsatisfiedLinkError() }
        repeat(2) { assertFalse(native.install("unused")) }
        native.setContext(byteArrayOf())
        native.uninstall()
        assertEquals(listOf("duckpanel: native crash capture unavailable"), warnings)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        val options = DuckpanelOptions("http://127.0.0.1:0", captureErrors = true)
        val client = Duckpanel.init(RuntimeEnvironment.getApplication(), "key", options)
        try {
            assertNotSame(previous, Thread.getDefaultUncaughtExceptionHandler())
        } finally {
            client.close().join()
        }
    }
}
