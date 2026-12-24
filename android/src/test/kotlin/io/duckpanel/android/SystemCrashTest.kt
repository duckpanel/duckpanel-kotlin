package io.duckpanel.android

import android.app.ActivityManager
import android.app.Application
import com.sun.net.httpserver.HttpServer
import io.duckpanel.DuckpanelOptions
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager.ApplicationExitInfoBuilder
import org.robolectric.shadows.ShadowProcess
import java.io.File
import java.io.InputStream
import java.net.InetSocketAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.zip.GZIPInputStream
import android.app.ApplicationExitInfo as Info

// Android's own record of a native crash (API 31+) replaces our handler's stack only when it is the same death.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class SystemCrashTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val segfault = javaClass.getResource("/tombstone-arm64.pb")!!.readBytes()
    private val abort = javaClass.getResource("/tombstone-arm64-abort.pb")!!.readBytes()

    // What today's code sends for the record below: the handler's three libdemo frames, its module without a build id.
    private val ourFrames =
        Json.parseToJsonElement(
            """[{"kind":"native","addr":"0x71cee3071c","module":0,"in_app":false},
                {"kind":"native","addr":"0x71cee30734","module":0,"in_app":false},
                {"kind":"native","addr":"0x71cee3074c","module":0,"in_app":false}]""",
        )
    private val ourModules = Json.parseToJsonElement("""[{"name":"libdemo.so","base":"0x71cee30000"}]""")

    // The segfault tombstone followed by one unknown field (99, length-delimited) up to `size` bytes; still readable.
    private fun padded(size: Int): InputStream {
        val length = size - segfault.size - 6
        check(length in (1 shl 21) until (1 shl 28))
        val header = byteArrayOf(0x9a.toByte(), 0x06) + ByteArray(4) { (length ushr (7 * it) and 0x7f or if (it < 3) 0x80 else 0).toByte() }
        return (segfault + header + ByteArray(length)).inputStream()
    }

    private var times = emptyList<JsonElement?>()

    private fun add(
        pid: Int,
        reason: Int = Info.REASON_CRASH_NATIVE,
        trace: InputStream? = null,
        time: Long = System.currentTimeMillis(),
    ) {
        val builder =
            ApplicationExitInfoBuilder
                .newBuilder()
                .setPid(pid)
                .setTimestamp(time)
                .setProcessName(Application.getProcessName())
                .setReason(reason)
        if (trace != null) builder.setTraceInputStream(trace)
        shadowOf(app.getSystemService(ActivityManager::class.java)).addApplicationExitInfo(builder.build())
    }

    private fun record(
        pid: Int,
        tid: Int,
        signal: Int,
    ): String {
        val context = "{\"\$screen_name\":\"crashed\",\"\$trail\":[{\"kind\":\"screen\",\"message\":\"crashed\",\"t\":1}]}"
        return "duckpanel-native 1\npid $pid\ntid $tid\nsignal $signal\ncode 1\nfault 0x0\ntime 10\n" +
            "context ${context.length}\n$context\n" +
            "frame 0x71cee3071c\nframe 0x71cee30734\nframe 0x71cee3074c\nframes-end\nmaps\n" +
            "71cee30000-71cee31000 r-xp 00000000 00:01 1 /app/libdemo.so\nmaps-end\n"
    }

    // Two launches: the first one crashes as `pid` and leaves our record; returns the `$error` props the second one sent.
    private fun replay(
        pid: Int = 6182,
        tid: Int = pid,
        signal: Int = 11,
        options: DuckpanelOptions.() -> DuckpanelOptions = { this },
        ours: (String) -> String? = { it },
        native: (((String) -> Unit) -> NativeCrashes)? = null,
        exits: () -> Unit,
    ): List<JsonObject> {
        ShadowProcess.setPid(pid)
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
            val options = DuckpanelOptions("http://127.0.0.1:" + server.address.port, captureErrors = true).options()
            if (native == null) {
                Duckpanel.init(app, "key", options).close().join()
            } else {
                Duckpanel.init(app, "key", options, nativeFactory = native, sessionClock = System::currentTimeMillis).close().join()
            }
            exits()
            val storage =
                app.filesDir
                    .walk()
                    .single { it.name == "run.json" }
                    .parentFile!!
            val previous = File(storage.resolve("native").apply { mkdirs() }, "$pid.crash")
            ours(record(pid, tid, signal))?.let(previous::writeText)
            bodies.clear()
            ShadowProcess.setPid(pid + 1)
            Duckpanel.init(app, "key", options).close().join()
            assertFalse(previous.exists())
            val events =
                bodies.flatMap { body ->
                    Json
                        .parseToJsonElement(body)
                        .jsonObject
                        .getValue("events")
                        .jsonArray
                        .map { it.jsonObject }
                }
            assertEquals(events.size, events.count { it["event"] == JsonPrimitive("\$error") })
            times = events.map { it["time"] }
            return events.map { it.getValue("props").jsonObject }
        } finally {
            server.stop(0)
        }
    }

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

    private fun assertOurs(props: List<JsonObject>) {
        val crash = props.single()
        assertEquals("signal", crash.text("\$mechanism"))
        assertEquals("SIGSEGV", crash.text("\$error_type"))
        assertEquals("Invalid memory access", crash.text("\$error_message"))
        assertEquals(ourFrames, crash["\$frames"])
        assertEquals(ourModules, crash["\$modules"])
    }

    @Test fun matchingRecordGivesOneReportWithAndroidsStack() {
        val props = replay { add(6182, trace = segfault.inputStream()) }
        val crash = props.single()
        assertEquals("signal", crash.text("\$mechanism"))
        assertEquals("SIGSEGV", crash.text("\$error_type"))
        assertEquals("Invalid memory access", crash.text("\$error_message"))
        assertEquals(listOf(JsonPrimitive(10)), times)
        assertEquals("crashed", crash.text("\$screen_name"))
        assertEquals(
            "crashed",
            crash
                .getValue("\$trail")
                .jsonArray
                .single()
                .jsonObject
                .text("message"),
        )
        val frames = crash.getValue("\$frames").jsonArray
        assertEquals(28, frames.size)
        assertEquals("0x71cee3071c", frames[0].jsonObject.text("addr"))
        assertEquals("crash_c", frames[0].jsonObject.text("function"))
        assertEquals(
            buildJsonObject {
                put("name", "libdemo.so")
                put("base", "0x71cee30000")
                put("arch", "arm64")
                put("debug_id", "3bceb05c275096e34107589fc02e6498cceae603")
            },
            crash.getValue("\$modules").jsonArray[0],
        )
        assertEquals(8, crash.getValue("\$modules").jsonArray.size)
    }

    @Test fun recordOfAnotherPidKeepsOurs() {
        assertOurs(replay { add(6100, trace = segfault.inputStream()) })
    }

    @Test fun otherTidKeepsOurs() {
        assertOurs(replay(tid = 6183) { add(6182, trace = segfault.inputStream()) })
    }

    @Test fun otherSignalKeepsOurs() {
        val crash = replay(signal = 7) { add(6182, trace = segfault.inputStream()) }.single()
        assertEquals("SIGBUS", crash.text("\$error_type"))
        assertEquals(ourFrames, crash["\$frames"])
        assertEquals(ourModules, crash["\$modules"])
    }

    @Test fun recordWithoutTraceKeepsOurs() {
        assertOurs(replay { add(6182) })
    }

    @Test fun traceThatThrowsKeepsOurs() {
        val broken =
            object : InputStream() {
                override fun read(): Int = error("unavailable")
            }
        assertOurs(replay { add(6182, trace = broken) })
    }

    @Test fun traceOverEightMiBKeepsOurs() {
        assertOurs(replay { add(6182, trace = padded(8 * 1024 * 1024 + 1)) })
    }

    @Test fun traceOfExactlyEightMiBIsUsed() {
        val props = replay { add(6182, trace = padded(8 * 1024 * 1024)) }
        assertEquals(
            28,
            props
                .single()
                .getValue("\$frames")
                .jsonArray.size,
        )
    }

    @Test fun garbageTraceKeepsOurs() {
        assertOurs(replay { add(6182, trace = ByteArray(64) { -1 }.inputStream()) })
    }

    @Test fun onlyAnAnrKeepsOurs() {
        assertOurs(replay { add(6182, reason = Info.REASON_ANR, trace = segfault.inputStream()) })
    }

    @Test fun abortMessageBecomesTheMessage() {
        val crash = replay(pid = 7422, signal = 6) { add(7422, trace = abort.inputStream()) }.single()
        assertEquals("SIGABRT", crash.text("\$error_type"))
        assertEquals("demo abort: invariant broken", crash.text("\$error_message"))
        assertEquals(27, crash.getValue("\$frames").jsonArray.size)
    }

    @Test fun abortMessageGoesThroughBeforeSend() {
        val edit: DuckpanelOptions.() -> DuckpanelOptions = {
            copy(beforeSend = { JsonObject(it + ("\$error_message" to JsonPrimitive("edited: " + it.text("\$error_message")))) })
        }
        val crash = replay(pid = 7422, signal = 6, options = edit) { add(7422, trace = abort.inputStream()) }.single()
        assertEquals("edited: demo abort: invariant broken", crash.text("\$error_message"))
    }

    @Test
    @Config(sdk = [30])
    fun api30KeepsOurs() {
        assertOurs(replay { add(6182, trace = segfault.inputStream()) })
    }

    @Test fun captureOffReadsAndSendsNothing() {
        var read = false
        val watched =
            object : InputStream() {
                override fun read(): Int {
                    read = true
                    return -1
                }
            }
        assertEquals(emptyList<JsonObject>(), replay(options = { copy(captureErrors = false) }) { add(6182, trace = watched) })
        assertFalse(read)
    }

    // Without a record of ours (the handler did not run), Android's record alone gives the report, in the new run's context.
    private fun assertAndroids(
        props: List<JsonObject>,
        time: Long,
    ) {
        val crash = props.single()
        assertEquals("signal", crash.text("\$mechanism"))
        assertEquals("SIGSEGV", crash.text("\$error_type"))
        assertEquals("Invalid memory access", crash.text("\$error_message"))
        assertEquals(listOf(JsonPrimitive(time)), times)
        assertFalse("\$screen_name" in crash)
        assertEquals(0, crash.getValue("\$trail").jsonArray.size)
        val frames = crash.getValue("\$frames").jsonArray
        assertEquals(28, frames.size)
        assertEquals("crash_c", frames[0].jsonObject.text("function"))
        assertEquals(
            "libdemo.so",
            crash
                .getValue("\$modules")
                .jsonArray[0]
                .jsonObject
                .text("name"),
        )
    }

    private fun assertExit(props: List<JsonObject>) {
        val crash = props.single()
        assertEquals("exit", crash.text("\$mechanism"))
        assertEquals("CRASH_NATIVE", crash.text("\$error_type"))
        assertFalse("\$modules" in crash)
    }

    private val later = System.currentTimeMillis() + 60_000

    @Test fun noRecordOfOursUsesAndroidsRecord() {
        assertAndroids(replay(ours = { null }) { add(6182, trace = segfault.inputStream(), time = later) }, later)
    }

    @Test fun unreadableRecordOfOursUsesAndroidsRecord() {
        assertAndroids(replay(ours = { "duckpanel-native 2\n" }) { add(6182, trace = segfault.inputStream(), time = later) }, later)
    }

    @Test fun excludedLibraryStillGetsAndroidsRecord() {
        val excluded: ((String) -> Unit) -> NativeCrashes = { NativeCrashes(it, load = { error("excluded") }) }
        assertAndroids(replay(ours = { null }, native = excluded) { add(6182, trace = segfault.inputStream(), time = later) }, later)
    }

    @Test fun noRecordOfOursAbortUsesItsMessage() {
        val crash = replay(pid = 7422, ours = { null }) { add(7422, trace = abort.inputStream()) }.single()
        assertEquals("signal", crash.text("\$mechanism"))
        assertEquals("SIGABRT", crash.text("\$error_type"))
        assertEquals("demo abort: invariant broken", crash.text("\$error_message"))
        assertEquals(27, crash.getValue("\$frames").jsonArray.size)
    }

    @Test fun noRecordOfOursAndNoTraceSendsExit() {
        assertExit(replay(ours = { null }) { add(6182) })
    }

    @Test fun noRecordOfOursAndGarbageTraceSendsExit() {
        assertExit(replay(ours = { null }) { add(6182, trace = ByteArray(64) { -1 }.inputStream()) })
    }

    @Test fun noRecordOfOursAndAnotherPidInTheTombstoneSendsExit() {
        assertExit(replay(pid = 6100, ours = { null }) { add(6100, trace = segfault.inputStream()) })
    }

    @Test fun recordBeforeTheRunStartedIsNotUsed() {
        assertEquals(emptyList<JsonObject>(), replay(ours = { null }) { add(6182, trace = segfault.inputStream(), time = 1) })
    }

    @Test
    @Config(sdk = [30])
    fun api30WithoutRecordOfOursSendsExit() {
        assertExit(replay(ours = { null }) { add(6182, trace = segfault.inputStream()) })
    }

    @Test fun captureOffWithoutRecordOfOursReadsAndSendsNothing() {
        var read = false
        val watched =
            object : InputStream() {
                override fun read(): Int {
                    read = true
                    return -1
                }
            }
        val props = replay(options = { copy(captureErrors = false) }, ours = { null }) { add(6182, trace = watched) }
        assertEquals(emptyList<JsonObject>(), props)
        assertFalse(read)
    }
}
