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
            appVersion = "2",
            attachLogs = true,
            attachScreenshot = true,
            attachOn = AttachOn.ALL,
        )
    private val context =
        buildJsonObject {
            for (key in listOf("\$screen_name", "\$session_id", "\$app_version", "\$release")) put(key, "old")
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
    ) : Platform {
        val reads = mutableListOf<Int>()
        val contexts = mutableListOf<String>()
        var done: Int? = null
        var saved: JsonArray? = null

        override fun nativeCrash(previousPid: Int): NativeCrash {
            reads.add(previousPid)
            return crash
        }

        override fun finished(previousPid: Int) {
            done = previousPid
            saved = read("state.json").getValue("events").jsonArray
        }

        override fun exitRecord(
            previousPid: Int,
            previousStart: Long,
        ): ExitRecord? = error("unexpected exit read")

        override fun crashContext(json: String) {
            contexts.add(json)
        }
    }

    private fun start(
        fake: Fake = Fake(),
        config: DuckpanelOptions = options,
    ) = Duckpanel().init("key", config, emptyMap(), "production", fake).also { it.hasOptedOut().join() }

    @Test fun previousCrashSavedBeforeCleanup() {
        Duckpanel().init("key", options).close().join()
        assertFalse(dir.resolve("run.json").exists())
        start().close().join()
        assertEquals(JsonPrimitive(42), read("run.json")["pid"])
        val fake = Fake(43)
        start(fake).close().join()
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
            val fake = Fake()
            start(fake, config).close().join()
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
            assertTrue(fake.reads.isEmpty())
            assertEquals(JsonPrimitive(1), read("run.json")["v"])
            assertTrue(files.drop(1).none { dir.resolve(it).exists() })
            assertTrue(read("state.json").getValue("events").jsonArray.isEmpty())
        }
    }

    @Test fun deleteOnResetAndOptOut() {
        val client = start()
        for (reset in listOf(true, false)) {
            files.forEach { dir.resolve(it).writeText("{}") }
            if (reset) client.reset().join() else client.optOut().join()
            assertTrue(files.none { dir.resolve(it).exists() })
        }
        client.close().join()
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
}
