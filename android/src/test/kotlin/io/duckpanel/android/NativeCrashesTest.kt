package io.duckpanel.android

import android.os.Process
import io.duckpanel.DuckpanelOptions
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File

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

    private val app get() = RuntimeEnvironment.getApplication()
    private val options = DuckpanelOptions("http://127.0.0.1:0", captureErrors = true)

    private class Recorder(
        private val fail: Boolean = false,
    ) : NativeCrashes({}) {
        val installs = mutableListOf<File>()
        var stops = 0
        var pushed: ByteArray? = null

        override fun install(path: String): Boolean {
            if (fail) error("install")
            val file = File(path)
            installs.add(file)
            file.writeText("")
            return true
        }

        override fun setContext(bytes: ByteArray) {
            pushed = bytes
        }

        override fun uninstall() {
            stops++
            pushed = null
        }
    }

    @Test fun defaultOptionsInstallChainingAndNativeHandlers() {
        val original = Thread.getDefaultUncaughtExceptionHandler()
        val calls = mutableListOf<Pair<Thread, Throwable>>()
        val previous = Thread.UncaughtExceptionHandler { thread, error -> calls.add(thread to error) }
        Thread.setDefaultUncaughtExceptionHandler(previous)
        try {
            var created = false
            val client =
                Duckpanel.init(
                    app,
                    "key",
                    DuckpanelOptions("http://127.0.0.1:0"),
                    nativeFactory = {
                        created = true
                        Recorder()
                    },
                    sessionClock = System::currentTimeMillis,
                )
            try {
                assertTrue(created)
                val handler = Thread.getDefaultUncaughtExceptionHandler()!!
                assertNotSame(previous, handler)
                val thread = Thread()
                val failure = Exception("crash")
                handler.uncaughtException(thread, failure)
                assertEquals(listOf(thread to failure), calls)
            } finally {
                client.close().join()
            }
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(original)
        }
    }

    @Test fun disabledSkipsNativeCreation() {
        var created = false
        Duckpanel
            .init(
                app,
                "key",
                options.copy(captureErrors = false),
                nativeFactory = {
                    created = true
                    Recorder()
                },
                sessionClock = System::currentTimeMillis,
            ).close()
            .join()
        assertFalse(created)
    }

    @Test fun throwingInstallWarnsOnce() {
        val warnings = mutableListOf<String>()
        val client =
            Duckpanel.init(
                app,
                "key",
                options.copy(logger = { warnings.add(it) }),
                nativeFactory = { Recorder(fail = true) },
                sessionClock = System::currentTimeMillis,
            )
        client.close().join()
        assertEquals(listOf("duckpanel: native crash capture unavailable"), warnings)
    }

    @Test fun contextAndFilesFollowConsentResetAndClose() {
        val native = Recorder()
        val client = Duckpanel.init(app, "key", options, nativeFactory = { native }, sessionClock = System::currentTimeMillis)
        try {
            client.hasOptedOut().join()
            val storage =
                app.filesDir
                    .walk()
                    .single { it.name == "run.json" }
                    .parentFile!!
            val current = storage.resolve("native/${Process.myPid()}.crash")
            assertEquals(listOf(current), native.installs)
            repeat(80) { client.screen("x".repeat(190) + it).join() }
            client.screen("latest").join()
            val bytes = checkNotNull(native.pushed)
            assertEquals(true, bytes.size <= 12288)
            val context = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
            assertEquals("\"latest\"", context["\$screen_name"].toString())
            assertEquals(
                "\"latest\"",
                context
                    .getValue("\$trail")
                    .jsonArray
                    .last()
                    .jsonObject["message"]
                    .toString(),
            )
            val stale = storage.resolve("native/${Process.myPid() + 1}.crash")
            stale.writeText("old")
            client.optOut().join()
            assertEquals(1, native.stops)
            assertFalse(current.exists())
            assertFalse(stale.exists())
            client.reset().join()
            assertFalse(current.exists())
            client.optIn().join()
            assertEquals(listOf(current, current), native.installs)
            assertEquals(true, checkNotNull(native.pushed).decodeToString().contains("latest"))
            stale.writeText("old")
            current.writeText("old")
            client.reset().join()
            assertFalse(stale.exists())
            assertEquals("", current.readText())
            assertEquals(3, native.installs.size)
            checkNotNull(native.pushed)
        } finally {
            client.close().join()
        }
        assertEquals(3, native.stops)
    }
}
