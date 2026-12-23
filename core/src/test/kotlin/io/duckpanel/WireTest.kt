package io.duckpanel

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.File
import java.util.TimeZone
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WireTest {
    private val fixtures =
        System.getenv("DUCKPANEL_CONTRACT")?.takeIf { it.isNotEmpty() }?.let { File(it, "fixtures") }
            ?: File("../.cache/sdk-contract-${File("../CONTRACT_VERSION").readText().trim()}/fixtures")

    @Test
    fun requestBodies() {
        val files = fixtures.resolve("requests").listFiles()!!.filter { it.extension == "json" }
        assertTrue(files.size >= 6)
        for (file in files) {
            val request = Json.parseToJsonElement(file.readText()).jsonObject.filterKeys { !it.startsWith("_") }
            val sdk = request.getValue("sdk").jsonObject
            val events =
                request.getValue("events").jsonArray.map {
                    val e = it.jsonObject
                    wireEvent(
                        e.getValue("event").jsonPrimitive.content,
                        e.getValue("time").jsonPrimitive.long,
                        e.getValue("distinct_id").jsonPrimitive.content,
                        e.getValue("props").jsonObject,
                        e["ttl_days"]?.jsonPrimitive?.int,
                    )
                }
            val id = UUID.fromString(request.getValue("batch_id").jsonPrimitive.content)
            val actual = wireBatch(id, events, sdk["dropped"]?.jsonPrimitive?.int ?: 0)
            val expectedSdk = JsonObject(sdk + mapOf("name" to JsonPrimitive(SDK_NAME), "version" to JsonPrimitive(SDK_VERSION)))
            assertEquals(JsonObject(request + ("sdk" to expectedSdk)), Json.parseToJsonElement(actual.toString()), file.name)
        }
    }

    @Test
    fun trackLimits() {
        fun checkTrack(
            ok: Boolean,
            name: String = "open",
            props: JsonObject = JsonObject(emptyMap()),
        ) {
            val warnings = mutableListOf<String>()
            assertEquals(ok, validTrack(name, props, warnings::add))
            assertEquals(if (ok) 0 else 1, warnings.size)
            assertTrue(warnings.all { it.startsWith("duckpanel: ") })
        }
        checkTrack(false, "")
        for (name in reservedNames) {
            val warnings = mutableListOf<String>()
            assertEquals(false, validTrack(name, JsonObject(emptyMap()), warnings::add))
            val kind = if (name == "\$error") "report" else "event"
            assertEquals(listOf("duckpanel: $name is the SDK's own $kind name, ignored"), warnings)
        }
        assertTrue(validEvent("\$timing", JsonObject(emptyMap())) { error(it) })
        for (n in 255..256) {
            checkTrack(n == 255, "🦆".repeat(n))
            checkTrack(n == 255, props = buildJsonObject { repeat(n) { put(it.toString(), it) } })
        }

        fun value(
            ok: Boolean,
            element: JsonElement,
        ) = checkTrack(ok, props = buildJsonObject { put("x", element) })
        val limit = "é".repeat(4095)
        value(true, JsonPrimitive(limit))
        value(false, JsonPrimitive(limit + "a"))
        value(true, Json.parseToJsonElement("""[{"x":[1]}]"""))
        value(false, Json.parseToJsonElement("""[{"x":[{}]}]"""))
        for (number in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            value(false, JsonArray(listOf(JsonPrimitive(number))))
        }
    }

    @Test
    fun utcCalendar() {
        val zone = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Auckland"))
            val cases = Json.parseToJsonElement(fixtures.resolve("ttl-cases.json").readText()).jsonArray
            assertEquals(8, cases.size)
            for (case in cases) {
                val row = case.jsonObject
                val time = row.getValue("time_ms").jsonPrimitive.long
                val raw = row.getValue("ttl")
                val ttl = requireNotNull(parseTtl(raw))
                val days = row.getValue("days").jsonPrimitive.int
                assertEquals(days, ttl.daysAt(time))
                assertEquals(days, ttl.daysAt(time + 86399999))
                assertEquals(row["event_days"]?.jsonPrimitive?.int ?: days, ttl.eventDays(time))
                val warnings = mutableListOf<String>()
                val valid = row["init_valid"]?.jsonPrimitive?.boolean ?: true
                assertEquals(valid, validTtl(raw, time, warnings::add) != null)
                assertEquals(if (valid) 0 else 1, warnings.size)
            }
        } finally {
            TimeZone.setDefault(zone)
        }
    }

    @Test
    fun invalidLifetimeWarnsOnce() {
        val invalid =
            """[null,1,[],{},{"days":0},{"hours":1,"days":1},{"days":"1"},{"days":1.5},{"days":-1},{"days":3651},{"months":1e30}]"""
        for (raw in Json.parseToJsonElement(invalid).jsonArray + listOf(buildJsonObject { put("days", Double.NaN) })) {
            val warnings = mutableListOf<String>()
            assertNull(validTtl(raw, 0, warnings::add))
            assertEquals(
                listOf("duckpanel: ttl must be { months, weeks, days } in whole numbers, adding up to 1 to 3650 days; ignored"),
                warnings,
            )
        }
        assertNull(validTtl(null, 0) { error(it) })
        assertEquals(3650, validTtl(buildJsonObject { put("days", 3650.0) }, 0) { error(it) }?.eventDays(0))
    }
}
