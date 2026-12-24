package io.duckpanel.android

import android.app.ActivityManager
import android.app.Application
import android.os.Process
import com.sun.net.httpserver.HttpServer
import io.duckpanel.DuckpanelInternal
import io.duckpanel.DuckpanelOptions
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager.ApplicationExitInfoBuilder
import org.robolectric.shadows.ShadowProcess
import java.io.InputStream
import java.net.InetSocketAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.zip.GZIPInputStream
import android.app.ApplicationExitInfo as Info

@OptIn(DuckpanelInternal::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class ExitRecordsTest {
    private val app get() = RuntimeEnvironment.getApplication()

    private fun add(
        reason: Int,
        pid: Int = 42,
        time: Long = 10,
        process: String = Application.getProcessName(),
        importance: Int = 400,
        description: String = "details",
        trace: InputStream? = null,
    ) {
        val builder =
            ApplicationExitInfoBuilder
                .newBuilder()
                .setPid(pid)
                .setTimestamp(time)
                .setProcessName(process)
                .setReason(reason)
                .setImportance(importance)
                .setDescription(description)
        if (trace != null) builder.setTraceInputStream(trace)
        shadowOf(app.getSystemService(ActivityManager::class.java)).addApplicationExitInfo(builder.build())
    }

    @Test fun mapsReportableReasons() {
        val cases =
            listOf(
                Triple(Info.REASON_ANR, "anr", "ANR"),
                Triple(Info.REASON_LOW_MEMORY, "oom", "OutOfMemory"),
                Triple(Info.REASON_CRASH, "exit", "CRASH"),
                Triple(Info.REASON_CRASH_NATIVE, "exit", "CRASH_NATIVE"),
                Triple(Info.REASON_EXCESSIVE_RESOURCE_USAGE, "exit", "EXCESSIVE_RESOURCE_USAGE"),
                Triple(Info.REASON_INITIALIZATION_FAILURE, "exit", "INITIALIZATION_FAILURE"),
            )
        cases.forEach { (code, reason, type) ->
            add(code, pid = code, importance = if (code == Info.REASON_LOW_MEMORY) 100 else 400)
            val record = checkNotNull(ExitRecords(app).read(code, 10))
            assertEquals(reason, record.reason)
            assertEquals(type, record.type)
            assertEquals("details", record.message)
            assertEquals(10L, record.time)
            assertEquals(false, record.probable)
        }
        add(Info.REASON_LOW_MEMORY, importance = 200, description = "")
        assertEquals("LOW_MEMORY", ExitRecords(app).read(42, 10)?.message)
    }

    @Test fun ignoresBackgroundMemoryAndOtherExits() {
        for (code in listOf(Info.REASON_LOW_MEMORY, Info.REASON_SIGNALED, Info.REASON_USER_REQUESTED)) {
            add(code, pid = code)
            assertNull(ExitRecords(app).read(code, 10))
        }
    }

    @Test fun selectsNewestMatchingRun() {
        val records = ExitRecords(app)
        add(Info.REASON_ANR, pid = 43, time = 30)
        add(Info.REASON_ANR, process = "other", time = 40)
        add(Info.REASON_ANR, time = 9)
        assertNull(records.read(42, 10))
        add(Info.REASON_CRASH, time = 20)
        add(Info.REASON_ANR)
        assertEquals("CRASH", records.read(42, 10)?.type)
        assertNull(ExitRecords(app, 29).read(42, 10))
    }

    private fun stack(trace: InputStream) =
        run {
            add(Info.REASON_ANR, trace = trace)
            checkNotNull(ExitRecords(app).read(42, 10)).stack
        }

    @Test fun readsOnlyMainFrames() {
        val trace =
            """
            "worker"
              at a.B.skip(B.java:1)

            "main" tid=1
              at a.B.run(B.java:12)
              at a.C.wait(Native Method)
              at a.D.call(Unknown Source)

            "other"
              at a.E.skip(E.java:1)
            """.trimIndent()
        assertEquals(
            listOf(
                StackTraceElement("a.B", "run", "B.java", 12),
                StackTraceElement("a.C", "wait", null, -2),
                StackTraceElement("a.D", "call", null, -1),
            ),
            stack(trace.byteInputStream()),
        )
    }

    @Test fun limitsFrames() {
        assertEquals(100, stack(("\"main\"\n" + "  at a.B.run(B.java:1)\n".repeat(101)).byteInputStream()).size)
    }

    @Test fun limitsBytes() {
        assertEquals(0, stack((" ".repeat(512 * 1024) + "\n\"main\"\n  at a.B.run(B.java:1)").byteInputStream()).size)
    }

    @Test fun missingMain() {
        assertEquals(0, stack("\"worker\"\n  at a.B.run(B.java:1)".byteInputStream()).size)
    }

    @Test fun unreadableTrace() {
        val broken =
            object : InputStream() {
                override fun read(): Int = error("unavailable")
            }
        assertEquals(0, stack(broken).size)
    }

    @Test fun nextLaunchReportsAnr() {
        replay(Info.REASON_ANR, "ANR", "anr")
    }

    @Test fun nativeCrashWinsOverAnr() {
        replay(Info.REASON_ANR, "SIGSEGV", "signal")
    }

    @Test fun invalidNativeRecordFallsBackToExit() {
        replay(Info.REASON_CRASH_NATIVE, "CRASH_NATIVE", "exit")
    }

    private fun replay(
        reason: Int,
        type: String,
        mechanism: String,
    ) {
        ShadowProcess.setPid(42)
        val bodies = LinkedBlockingQueue<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/batch") { exchange ->
            exchange.use {
                bodies.add(GZIPInputStream(it.requestBody).bufferedReader().readText())
                it.sendResponseHeaders(204, -1)
            }
        }
        server.start()
        try {
            val endpoint = "http://127.0.0.1:" + server.address.port
            val options = DuckpanelOptions(endpoint, captureErrors = true)
            Duckpanel.init(app, "key", options).close().join()
            add(reason, pid = Process.myPid(), time = System.currentTimeMillis())
            val storage =
                app.filesDir
                    .walk()
                    .single { it.name == "run.json" }
                    .parentFile!!
            val directory = storage.resolve("native").apply { mkdirs() }
            val previous = directory.resolve("42.crash")
            val stale = directory.resolve("41.crash")
            if (mechanism == "signal") {
                stale.writeText("old")
                val context = "{\"\$screen_name\":\"old\",\"\$trail\":[{\"kind\":\"screen\",\"message\":\"old\",\"t\":1}]}"
                previous.writeText(
                    "duckpanel-native 1\npid 42\ntid 42\nsignal 11\ncode 1\nfault 0x0\ntime 10\n" +
                        "context ${context.length}\n$context\nframe 0x1001\nframes-end\nmaps\n" +
                        "1000-2000 r-xp 00000000 00:01 1 /app/libsample.so\nmaps-end\n",
                )
            } else if (mechanism == "exit") {
                previous.writeText("duckpanel-native 2\n")
            }
            val current = directory.resolve("43.crash")
            current.writeText("")
            ShadowProcess.setPid(43)
            Duckpanel.init(app, "key", options).close().join()
            val event =
                Json
                    .parseToJsonElement(bodies.single())
                    .jsonObject
                    .getValue("events")
                    .jsonArray
                    .single()
                    .jsonObject
            assertEquals("\"\$error\"", event["event"].toString())
            val props = event.getValue("props").jsonObject
            assertEquals("\"$type\"", props["\$error_type"].toString())
            assertEquals("\"$mechanism\"", props["\$mechanism"].toString())
            assertEquals(true, current.exists())
            assertEquals(false, previous.exists())
            assertEquals(false, stale.exists())
            if (mechanism == "signal") {
                assertEquals("\"old\"", props["\$screen_name"].toString())
                assertEquals(
                    "\"old\"",
                    props
                        .getValue("\$trail")
                        .jsonArray
                        .single()
                        .jsonObject["message"]
                        .toString(),
                )
                assertEquals(
                    "\"native\"",
                    props
                        .getValue("\$frames")
                        .jsonArray
                        .single()
                        .jsonObject["kind"]
                        .toString(),
                )
                assertEquals(
                    "\"libsample.so\"",
                    props
                        .getValue("\$modules")
                        .jsonArray
                        .single()
                        .jsonObject["name"]
                        .toString(),
                )
            }
            assertEquals("true", props["\$fatal"].toString())
            assertEquals("false", props["\$handled"].toString())
        } finally {
            server.stop(0)
        }
    }
}
