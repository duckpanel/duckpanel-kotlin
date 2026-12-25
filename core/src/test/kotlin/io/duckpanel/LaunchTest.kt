package io.duckpanel

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(DuckpanelInternal::class)
class LaunchTest {
    @TempDir lateinit var dir: File
    private val files = listOf("run.json", "hang.json", "crash-mark")

    private fun read(name: String) = Json.parseToJsonElement(dir.resolve(name).readText()).jsonObject

    private val options get() =
        DuckpanelOptions(
            "http://127.0.0.1:1",
            storageDirectory = dir,
            captureErrors = true,
            release = "new",
            environment = "production",
            appVersion = "2",
            attachLogs = true,
            attachScreenshot = true,
            attachOn = AttachOn.ALL,
        )
    private val context =
        buildJsonObject {
            for (key in listOf("\$screen_name", "\$session_id", "\$app_version", "\$release")) put(key, "old")
            put("\$environment", "staging")
            put("\$trail", JsonArray(listOf(buildJsonObject { put("message", "old") })))
        }
    private val crash =
        NativeCrash(
            "SIG",
            "fault",
            123,
            JsonArray(
                listOf(
                    buildJsonObject {
                        put("kind", "native")
                        put("module", 0)
                        put("addr", "0x1")
                    },
                ),
            ),
            JsonArray(listOf(buildJsonObject { put("name", "lib.so") })),
            context,
        )

    private inner class Fake(
        override val pid: Int = 42,
        val native: Boolean = true,
        val exit: ExitRecord? = null,
        val system: NativeCrash? = null,
        val record: NativeCrash = crash,
    ) : Platform {
        val exits = mutableListOf<Pair<Int, Long>>()
        val systems = mutableListOf<Pair<Int, Long>>()
        val reads = mutableListOf<Int>()
        val contexts = mutableListOf<String>()
        var done: Int? = null
        var saved: JsonArray? = null

        override fun nativeCrash(previousPid: Int): NativeCrash? {
            if (!native) return null
            reads.add(previousPid)
            return record
        }

        override fun finished(previousPid: Int) {
            done = previousPid
            saved = read("state.json").getValue("events").jsonArray
        }

        override fun exitRecord(
            previousPid: Int,
            previousStart: Long,
        ): ExitRecord? {
            exits.add(previousPid to previousStart)
            return exit
        }

        override fun systemCrash(
            previousPid: Int,
            previousStart: Long,
        ): NativeCrash? {
            systems.add(previousPid to previousStart)
            return system
        }

        override fun crashContext(json: String) {
            contexts.add(json)
        }
    }

    private val systemCrash = NativeCrash("SIGSEGV", "Invalid memory access", 321, crash.frames, crash.modules, JsonObject(emptyMap()))

    private fun start(
        fake: Fake = Fake(),
        config: DuckpanelOptions = options,
        clock: () -> Long = System::currentTimeMillis,
    ) = Duckpanel(clock).init("key", config, emptyMap(), "production", fake).also { it.hasOptedOut().join() }

    @Test fun previousCrashSavedBeforeCleanup() {
        Duckpanel().init("key", options).close().join()
        assertFalse(dir.resolve("run.json").exists())
        start().also { it.hangStack(stack) }.close().join()
        assertEquals(JsonPrimitive(42), read("run.json")["pid"])
        val fake = Fake(43)
        start(fake).close().join()
        assertTrue(fake.exits.isEmpty())
        assertTrue(fake.systems.isEmpty())
        assertEquals(listOf(42), fake.reads)
        assertEquals(42, fake.done)
        val event = fake.saved!!.single().jsonObject
        assertEquals(JsonPrimitive("\$error"), event["event"])
        assertEquals(JsonPrimitive(123), event["time"])
        val props = event.getValue("props").jsonObject
        context.forEach { (key, value) -> assertEquals(value, props[key]) }
        assertEquals(JsonPrimitive("SIG"), props["\$error_type"])
        assertEquals(JsonPrimitive("fault"), props["\$error_message"])
        assertEquals(JsonPrimitive("signal"), props["\$mechanism"])
        assertEquals(JsonPrimitive(false), props["\$handled"])
        assertEquals(JsonPrimitive(true), props["\$fatal"])
        assertEquals(crash.frames, props["\$frames"])
        assertEquals(crash.modules, props["\$modules"])
        assertFalse("\$attachments" in props)
    }

    @Test fun hookCanDrop() {
        start().close().join()
        val fake = Fake()
        var seen: JsonObject? = null
        start(
            fake,
            options.copy(beforeSend = {
                seen = it
                null
            }),
        ).close().join()
        assertEquals(crash.modules, seen!!["\$modules"])
        assertTrue(fake.saved!!.isEmpty())
    }

    @Test fun disabledOrOptedOut() {
        start().close().join()
        for (config in listOf(options.copy(captureErrors = false), options.copy(optOutByDefault = true))) {
            val fake = Fake(native = false, system = systemCrash)
            start(fake, config).close().join()
            assertTrue(fake.exits.isEmpty())
            assertTrue(fake.systems.isEmpty())
            assertTrue(fake.reads.isEmpty())
            assertTrue(fake.saved!!.isEmpty())
            assertEquals(42, fake.done)
        }
        assertTrue(files.none { dir.resolve(it).exists() })
    }

    @Test fun markAndDebugger() {
        val client = start()
        client.markDebugged()
        client.captureCrash(Exception())
        assertEquals(JsonPrimitive(true), read("run.json")["debugger"])
        assertEquals(JsonPrimitive(42), read("crash-mark")["pid"])
        assertEquals(JsonPrimitive(1), read("crash-mark")["v"])
        assertEquals(1, read("state.json").getValue("events").jsonArray.size)
        client.close().join()
    }

    @Test fun discardInvalidFiles() {
        for (value in listOf("{", """{"v":0,"pid":1,"start":2,"debugger":false}""", """{"v":2,"pid":1,"start":2,"debugger":false}""")) {
            files.forEach { dir.resolve(it).writeText(value) }
            val fake = Fake()
            start(fake).close().join()
            assertTrue(fake.exits.isEmpty())
            assertTrue(fake.reads.isEmpty())
            assertEquals(JsonPrimitive(1), read("run.json")["v"])
            assertTrue(files.drop(1).none { dir.resolve(it).exists() })
            assertTrue(read("state.json").getValue("events").jsonArray.isEmpty())
        }
    }

    @Test fun deleteOnResetAndOptOut() {
        val client = start()
        files.forEach { dir.resolve(it).writeText("{}") }
        client.reset().join()
        assertTrue(files.drop(1).none { dir.resolve(it).exists() })
        assertEquals(JsonPrimitive(42), read("run.json")["pid"])
        files.forEach { dir.resolve(it).writeText("{}") }
        client.optOut().join()
        assertTrue(files.none { dir.resolve(it).exists() })
        client.reset().join()
        assertFalse(dir.resolve("run.json").exists())
        client.close().join()
    }

    @Test fun nativeCrashAfterReset() {
        start().also { it.reset().join() }.close().join()
        val fake = Fake(43)
        start(fake).close().join()
        assertEquals(listOf(42), fake.reads)
        val event = fake.saved!!.single().jsonObject
        assertEquals(JsonPrimitive("SIG"), event.getValue("props").jsonObject["\$error_type"])
    }

    @Test fun exitAfterReset() {
        start().also { it.reset().join() }.close().join()
        val fake = Fake(43, native = false, exit = ExitRecord("anr", "ANR", "blocked", 123))
        start(fake).close().join()
        assertEquals(42, fake.exits.single().first)
        val event = fake.saved!!.single().jsonObject
        assertEquals(JsonPrimitive("ANR"), event.getValue("props").jsonObject["\$error_type"])
    }

    @Test fun hangAfterReset() {
        val client = start()
        client.reset().join()
        client.hangStack(stack)
        client.close().join()
        val fake = Fake(43, native = false)
        start(fake).close().join()
        val event = fake.saved!!.single().jsonObject
        assertEquals(JsonPrimitive("Hang"), event.getValue("props").jsonObject["\$error_type"])
    }

    @Test fun contextChangesOnlyWithState() {
        val fake = Fake()
        val client = start(fake)
        client.screen("home").join()
        client.foreground()
        client.hasOptedOut().join()
        assertEquals(2, fake.contexts.size)
        val fields = Json.parseToJsonElement(fake.contexts.last()).jsonObject
        assertEquals(JsonPrimitive("home"), fields["\$screen_name"])
        assertEquals(JsonPrimitive("new"), fields["\$release"])
        assertEquals(JsonPrimitive("2"), fields["\$app_version"])
        assertTrue("\$session_id" in fields)
        repeat(40) { client.track("item$it", buildJsonObject { put("value", "a".repeat(400)) }) }
        client.track("last", buildJsonObject { put("value", "a".repeat(600)) })
        val json = fake.contexts.last()
        assertTrue(json.encodeToByteArray().size <= 12288)
        val trail =
            Json
                .parseToJsonElement(json)
                .jsonObject
                .getValue("\$trail")
                .jsonArray
        assertTrue(trail.size < 41)
        assertEquals(JsonPrimitive("last"), trail.last().jsonObject["message"])
        assertFalse("data" in trail.last().jsonObject)
        assertTrue("data" in trail[trail.lastIndex - 1].jsonObject)
        client.close().join()
    }

    private val stack = arrayOf(StackTraceElement("Ui", "waitForData", "Ui.kt", 12))

    private fun events() = read("state.json").getValue("events").jsonArray.map { it.jsonObject }

    @Test fun exitWinsOverHang() {
        val records =
            listOf(
                ExitRecord("anr", "ANR", "blocked", 123, stack = stack.toList()),
                ExitRecord("oom", "OutOfMemory", "low", 124, probable = true),
                ExitRecord("exit", "CRASH", "fault", 125),
            )
        start().also { it.hangStack(stack) }.close().join()
        for ((index, record) in records.withIndex()) {
            val run = read("run.json")
            val fake = Fake(43 + index, native = false, exit = record)
            var seen: JsonObject? = null
            val config =
                options.copy(
                    performance = PerformanceOptions(hangs = index == 0),
                    hangErrorMs = if (index == 0) 2000 else 0,
                    beforeSend = { report -> report.also { seen = it } },
                )
            start(fake, config).close().join()
            val (pid, time) = fake.exits.single()
            assertEquals(fake.exits, fake.systems)
            assertEquals(run["pid"], JsonPrimitive(pid))
            assertEquals(run["start"], JsonPrimitive(time))
            val event = fake.saved!!.single().jsonObject
            assertEquals(JsonPrimitive("\$error"), event["event"])
            assertEquals(JsonPrimitive(record.time), event["time"])
            val props = event.getValue("props").jsonObject
            assertEquals(JsonPrimitive(record.type), props["\$error_type"])
            assertEquals(JsonPrimitive(record.message), props["\$error_message"])
            assertEquals(JsonPrimitive(record.reason), props["\$mechanism"])
            assertEquals(JsonPrimitive(false), props["\$handled"])
            assertEquals(JsonPrimitive(true), props["\$fatal"])
            assertEquals(JsonArray(record.stack.map(::frame)), props["\$frames"])
            val probable = JsonPrimitive(true).takeIf { record.probable }
            assertEquals(probable, seen!!["\$probable"])
            assertEquals(probable, props["\$probable"])
            assertFalse("\$modules" in props || "\$attachments" in props)
            assertFalse(dir.resolve("hang.json").exists())
        }
    }

    @Test fun onlyMatchingCrashMarkSuppressesExitAndHang() {
        start().also { it.hangStack(stack) }.close().join()
        for (mark in listOf("""{"v":1,"pid":42}""", """{"v":1,"pid":41}""", "{", """{"v":0,"pid":42}""", """{"v":2,"pid":42}""")) {
            dir.resolve("crash-mark").writeText(mark)
            val fake = Fake(native = false)
            start(fake).close().join()
            assertEquals(if (mark == """{"v":1,"pid":42}""") 0 else 1, fake.exits.size)
            assertEquals(fake.exits, fake.systems)
            assertTrue(fake.saved!!.isEmpty())
            assertFalse(dir.resolve("crash-mark").exists())
        }
    }

    @Test fun recoveredHang() {
        val client = start()
        client.screen("home").join()
        client.hangStack(stack)
        client.hasOptedOut().join()
        assertTrue(dir.resolve("hang.json").exists())
        client.recordHang(2500.0)
        client.hasOptedOut().join()
        assertFalse(dir.resolve("hang.json").exists())
        val (number, error) = events().takeLast(2)
        assertEquals(JsonPrimitive("\$hang"), number["event"])
        assertEquals(JsonPrimitive(2500), number.getValue("props").jsonObject["\$duration_ms"])
        assertEquals(JsonPrimitive("\$error"), error["event"])
        val props = error.getValue("props").jsonObject
        assertEquals(JsonPrimitive("Hang"), props["\$error_type"])
        assertEquals(JsonPrimitive("Main thread blocked for at least 2000 ms"), props["\$error_message"])
        assertEquals(JsonPrimitive("hang"), props["\$mechanism"])
        assertEquals(JsonPrimitive(false), props["\$handled"])
        assertEquals(JsonPrimitive(false), props["\$fatal"])
        assertEquals(JsonPrimitive("home"), props["\$screen_name"])
        assertEquals(
            JsonPrimitive("Ui.waitForData"),
            props
                .getValue("\$frames")
                .jsonArray
                .single()
                .jsonObject["function"],
        )
        client.close().join()
    }

    @Test fun shorterHang() {
        val client = start()
        client.hangStack(stack)
        client.recordHang(1999.0)
        client.register(JsonObject(emptyMap())).join()
        assertFalse(dir.resolve("hang.json").exists())
        assertEquals(JsonPrimitive("\$hang"), events().single()["event"])
        client.close().join()
    }

    @Test fun fatalHang() {
        val client = start()
        client.hangStack(stack)
        client.close().join()
        val saved = read("hang.json")
        val fake = Fake(native = false)
        start(fake).close().join()
        assertEquals(1, fake.systems.size)
        val event = fake.saved!!.single().jsonObject
        assertEquals(saved.getValue("time"), event["time"])
        val props = event.getValue("props").jsonObject
        assertEquals(JsonPrimitive("Hang"), props["\$error_type"])
        assertEquals(JsonPrimitive(true), props["\$fatal"])
        assertEquals(
            JsonPrimitive("Ui.waitForData"),
            props
                .getValue("\$frames")
                .jsonArray
                .single()
                .jsonObject["function"],
        )
        assertFalse(dir.resolve("hang.json").exists())
    }

    @Test fun debuggedHangDiscarded() {
        val client = start()
        client.hangStack(stack)
        client.markDebugged()
        client.close().join()
        val fake = Fake(native = false, system = systemCrash)
        start(fake).close().join()
        assertTrue(fake.exits.isEmpty())
        assertTrue(fake.systems.isEmpty())
        assertTrue(fake.saved!!.isEmpty())
        assertFalse(dir.resolve("hang.json").exists())
    }

    @Test fun disabledHangErrors() {
        for (config in listOf(
            options.copy(hangErrorMs = 0),
            options.copy(captureErrors = false),
            options.copy(performance = PerformanceOptions(hangs = false)),
        )) {
            val client = start(Fake(native = false), config)
            assertEquals(null, client.hangErrorMs())
            client.hangStack(stack)
            client.hasOptedOut().join()
            assertFalse(dir.resolve("hang.json").exists())
            client.recordHang(2500.0)
            client.hasOptedOut().join()
            assertTrue(events().none { it["event"] == JsonPrimitive("\$error") })
            client.close().join()
        }
    }

    @Test fun systemCrashWinsOverExitAndHang() {
        start().also { it.hangStack(stack) }.close().join()
        val run = read("run.json")
        val fake = Fake(43, native = false, exit = ExitRecord("exit", "CRASH_NATIVE", "crash", 125), system = systemCrash)
        start(fake).close().join()
        val (pid, time) = fake.systems.single()
        assertEquals(run["pid"], JsonPrimitive(pid))
        assertEquals(run["start"], JsonPrimitive(time))
        assertTrue(fake.exits.isEmpty())
        assertEquals(42, fake.done)
        val event = fake.saved!!.single().jsonObject
        assertEquals(JsonPrimitive("\$error"), event["event"])
        assertEquals(JsonPrimitive(321), event["time"])
        val props = event.getValue("props").jsonObject
        assertEquals(JsonPrimitive("SIGSEGV"), props["\$error_type"])
        assertEquals(JsonPrimitive("Invalid memory access"), props["\$error_message"])
        assertEquals(JsonPrimitive("signal"), props["\$mechanism"])
        assertEquals(JsonPrimitive(true), props["\$fatal"])
        assertEquals(crash.frames, props["\$frames"])
        assertEquals(crash.modules, props["\$modules"])
        assertEquals(JsonPrimitive("new"), props["\$release"])
        assertFalse(dir.resolve("hang.json").exists())
    }

    @Test fun systemCrashThatThrowsFallsBackToExit() {
        start().close().join()
        val inner = Fake(43, native = false, exit = ExitRecord("exit", "CRASH_NATIVE", "crash", 125))
        val fake =
            object : Platform by inner {
                override fun systemCrash(
                    previousPid: Int,
                    previousStart: Long,
                ): NativeCrash = error("unavailable")
            }
        Duckpanel()
            .init("key", options, emptyMap(), "production", fake)
            .also { it.hasOptedOut().join() }
            .close()
            .join()
        assertEquals(42, inner.exits.single().first)
        val event = inner.saved!!.single().jsonObject
        assertEquals(JsonPrimitive("CRASH_NATIVE"), event.getValue("props").jsonObject["\$error_type"])
        assertEquals(JsonPrimitive("exit"), event.getValue("props").jsonObject["\$mechanism"])
    }

    private val oldOptions get() = options.copy(release = "old", updateId = "previous", appVersion = "1", environment = "staging")

    private fun previousProps(fake: Fake): JsonObject {
        start(fake).close().join()
        return fake.saved!!
            .single()
            .jsonObject
            .getValue("props")
            .jsonObject
    }

    @Test fun groupsFollowPreviousRunAndNativeContext() {
        val groups = JsonObject(mapOf("company" to JsonPrimitive("old")))
        val fake = Fake(native = false)
        val client = start(fake)
        client.group("company", "old").join()
        assertEquals(groups, read("run.json")["\$groups"])
        val fields = Json.parseToJsonElement(fake.contexts.last()).jsonObject
        assertEquals(groups, fields["\$groups"])
        client.close().join()

        fun exit() = Fake(43, native = false, exit = ExitRecord("anr", "ANR", "blocked", 123))
        assertEquals(groups, previousProps(exit())["\$groups"])
        start().also { it.group("company", null) }.close().join()
        assertEquals(null, previousProps(exit())["\$groups"])
        start().close().join()
        val native = NativeCrash("SIG", "fault", 123, crash.frames, crash.modules, fields)
        assertEquals(groups, previousProps(Fake(43, record = native))["\$groups"])
    }

    @Test fun previousRunReportsCarryThatRunsIdentity() {
        val fakes =
            listOf(
                Fake(43, native = false, exit = ExitRecord("anr", "ANR", "blocked", 123)),
                Fake(43, native = false),
                Fake(43, native = false, system = systemCrash),
            )
        for (fake in fakes) {
            start(config = oldOptions).also { it.hangStack(stack) }.close().join()
            val session = read("run.json")["\$session_id"]
            assertTrue(session is JsonPrimitive && session.isString)
            val props = previousProps(fake)
            assertEquals(JsonPrimitive("old"), props["\$release"])
            assertEquals(JsonPrimitive("previous"), props["\$update_id"])
            assertEquals(JsonPrimitive("staging"), props["\$environment"])
            assertEquals(JsonPrimitive("1"), props["\$app_version"])
            assertEquals(session, props["\$session_id"])
        }
        val client = start(Fake(native = false))
        client.captureError(Exception("now"))
        client.hasOptedOut().join()
        val props = events().last().getValue("props").jsonObject
        assertEquals(JsonPrimitive("new"), props["\$release"])
        assertEquals(JsonPrimitive("production"), props["\$environment"])
        assertEquals(JsonPrimitive("2"), props["\$app_version"])
        assertEquals(read("run.json")["\$session_id"], props["\$session_id"])
        client.close().join()
    }

    @Test fun nativeCrashContextWinsOverRunFile() {
        val lacking = NativeCrash("SIG", "fault", 123, crash.frames, crash.modules, JsonObject(context - "\$release" - "\$environment"))
        for ((record, release) in listOf(lacking to "run", crash to "old")) {
            start(config = options.copy(release = "run", environment = "test")).close().join()
            val props = previousProps(Fake(43, record = record))
            assertEquals(JsonPrimitive(if (record == crash) "staging" else "test"), props["\$environment"])
            assertEquals(JsonPrimitive(release), props["\$release"])
            assertEquals(JsonPrimitive("old"), props["\$session_id"])
        }
    }

    @Test fun runFileFollowsSessionRotation() {
        var now = 1_000_000L
        val client = start(config = oldOptions, clock = { now })
        client.foreground()
        client.hasOptedOut().join()
        val first = read("run.json")
        dir.resolve("run.json").writeText(JsonObject(first + ("marker" to JsonPrimitive(1))).toString())
        client.screen("home").join()
        repeat(3) { client.track("tap$it") }
        client.foreground()
        client.hasOptedOut().join()
        assertEquals(JsonPrimitive(1), read("run.json")["marker"])
        now += 1_800_001L
        client.foreground()
        client.hasOptedOut().join()
        val rotated = read("run.json")
        assertFalse("marker" in rotated)
        assertTrue(rotated["\$session_id"] != first["\$session_id"])
        assertEquals(first["start"], rotated["start"])
        client.close().join()
        val props = previousProps(Fake(43, native = false, exit = ExitRecord("anr", "ANR", "blocked", 123)))
        assertEquals(rotated["\$session_id"], props["\$session_id"])
        assertEquals(JsonPrimitive("old"), props["\$release"])
    }

    private val exitRecord get() = ExitRecord("anr", "ANR", "blocked", 123)
    private val identity = listOf("\$environment", "\$release", "\$app_version", "\$session_id")

    private fun messages(props: JsonObject) = props.getValue("\$trail").jsonArray.map { it.jsonObject["message"] }

    // An earlier run with its own release, app version, session, screen and crumb, and a hang it saved.
    private fun earlierRun(): JsonObject {
        val client = start(config = oldOptions)
        client.screen("home").join()
        client.track("tap").join()
        client.hangStack(stack)
        client.close().join()
        return read("run.json")
    }

    @Test fun earlierRunReportsTakeNothingFromNewRun() {
        val cases =
            listOf(
                Fake(43, native = false, exit = exitRecord) to emptyList(),
                Fake(43, native = false) to listOf(JsonPrimitive("home"), JsonPrimitive("tap")),
                Fake(43, native = false, system = systemCrash) to emptyList(),
            )
        for ((fake, trail) in cases) {
            val run = earlierRun()
            val props = previousProps(fake)
            assertEquals(JsonPrimitive("old"), props["\$release"])
            assertEquals(JsonPrimitive("staging"), props["\$environment"])
            assertEquals(JsonPrimitive("1"), props["\$app_version"])
            assertEquals(run["\$session_id"], props["\$session_id"])
            assertEquals(trail, messages(props))
        }
    }

    @Test fun savedHangWithoutTrailSendsEmptyTrail() {
        for (trail in listOf(null, JsonPrimitive("x"), JsonArray(listOf(JsonPrimitive(1), buildJsonObject { put("message", "kept") })))) {
            earlierRun()
            val saved = JsonObject(read("hang.json") - "\$trail")
            dir.resolve("hang.json").writeText(JsonObject(if (trail == null) saved else saved + ("\$trail" to trail)).toString())
            val props = previousProps(Fake(43, native = false))
            assertEquals(JsonPrimitive("Hang"), props["\$error_type"])
            assertEquals(JsonPrimitive("old"), props["\$release"])
            assertEquals(if (trail is JsonArray) listOf(JsonPrimitive("kept")) else emptyList(), messages(props))
        }
    }

    @Test fun earlierRunReportsCapSavedHangTrail() {
        earlierRun()
        val crumbs = List(120) { buildJsonObject { put("message", if (it == 119) "a".repeat(3000) else "c$it") } }
        dir.resolve("hang.json").writeText(JsonObject(read("hang.json") + ("\$trail" to JsonArray(crumbs))).toString())
        val props = previousProps(Fake(43, native = false))
        assertEquals((20 until 119).map { JsonPrimitive("c$it") }, messages(props))
    }

    @Test fun nativeCrashFieldMissingFromContextAndRunFileIsLeftOut() {
        start().close().join()
        dir.resolve("run.json").writeText("""{"v":1,"pid":42,"start":5,"debugger":false,"${'$'}app_version":"run"}""")
        val record = NativeCrash("SIG", "fault", 123, crash.frames, crash.modules, JsonObject(context - "\$release" - "\$app_version"))
        val props = previousProps(Fake(43, record = record))
        assertFalse("\$release" in props)
        assertEquals(JsonPrimitive("run"), props["\$app_version"])
        assertEquals(JsonPrimitive("old"), props["\$session_id"])
        assertEquals(listOf(JsonPrimitive("old")), messages(props))
    }

    @Test fun savedHangEnvironmentWinsOverRunFile() {
        val run = earlierRun()
        dir.resolve("run.json").writeText(JsonObject(run + ("\$environment" to JsonPrimitive("test"))).toString())
        assertEquals(JsonPrimitive("staging"), previousProps(Fake(43, native = false))["\$environment"])
    }

    @Test fun olderRunFileLeavesRunFieldsOut() {
        val cases =
            listOf(
                Fake(43, native = false, exit = exitRecord),
                Fake(43, native = false),
                Fake(43, native = false, system = systemCrash),
                Fake(43, record = NativeCrash("SIG", "fault", 123, crash.frames, crash.modules, JsonObject(context - identity))),
            )
        for ((index, fake) in cases.withIndex()) {
            earlierRun()
            dir.resolve("hang.json").writeText(JsonObject(read("hang.json") - "\$environment").toString())
            dir.resolve("run.json").writeText("""{"v":1,"pid":42,"start":5,"debugger":false}""")
            val props = previousProps(fake)
            for (key in identity) assertFalse(key in props, "$key in case $index")
            assertEquals(listOf(null, "home", null, "old")[index]?.let(::JsonPrimitive), props["\$screen_name"])
            val trail = listOf(listOf(), listOf("home", "tap"), listOf(), listOf("old")).map { it.map(::JsonPrimitive) }
            assertEquals(trail[index], messages(props))
        }
    }

    @Test fun runFileFieldsCappedAndSizeLimited() {
        val long = "a".repeat(3000)
        val keys = listOf("\$session_id", "\$app_version", "\$release")
        val fields = keys.joinToString("") { ""","$it":"$long"""" }
        dir.resolve("run.json").writeText("""{"v":1,"pid":42,"start":5,"debugger":false$fields}""")
        val props = previousProps(Fake(43, native = false, exit = ExitRecord("anr", "ANR", "blocked", 123)))
        for (key in keys) assertEquals(JsonPrimitive("a".repeat(1024)), props[key])
        dir.resolve("run.json").writeText("""{"v":1,"pid":42,"start":5,"debugger":false,"pad":"${"a".repeat(65536)}"}""")
        val fake = Fake(43, native = false, exit = ExitRecord("anr", "ANR", "blocked", 123))
        start(fake).close().join()
        assertTrue(fake.exits.isEmpty())
    }
}
