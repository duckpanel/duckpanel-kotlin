package io.duckpanel

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.spi.ToolProvider
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal val reservedNames =
    listOf(
        "\$frustration",
        "\$error",
        "\$timing",
        "\$app_start",
        "\$screen_load",
        "\$web_vitals",
        "\$hang",
        "\$frame_stats",
        "\$network_stats",
    )

@OptIn(DuckpanelInternal::class)
class PerformanceTest {
    @TempDir lateinit var dir: File
    private var now = 0.0
    private var wall = 0L
    private val received = mutableListOf<JsonObject>()
    private var sessionReads = 0
    private val warnings = mutableListOf<String>()

    private var beforeSend: ((JsonObject) -> JsonObject?)? = null

    private fun batch(
        performance: PerformanceOptions = PerformanceOptions(),
        rate: Double = 1.0,
        threshold: Long = DuckpanelOptions().hangThresholdMs,
        networkName: ((String, String, String) -> String?)? = null,
        configure: DuckpanelOptions.() -> DuckpanelOptions = { this },
        run: (DuckpanelClient) -> Unit,
    ): List<JsonObject> {
        received.clear()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/batch") { exchange ->
            exchange.use {
                val body = GZIPInputStream(it.requestBody).reader(Charsets.UTF_8).readText()
                val batch = Json.parseToJsonElement(body).jsonObject
                val events = batch.getValue("events").jsonArray
                received.addAll(events.map { event -> event.jsonObject })
                it.sendResponseHeaders(202, -1)
            }
        }
        server.start()
        try {
            val options =
                DuckpanelOptions(
                    "http://127.0.0.1:${server.address.port}/",
                    storageDirectory = dir,
                    appVersion = "1",
                    ttl = buildJsonObject { put("days", 7) },
                    beforeSend = beforeSend,
                    performance = performance,
                    performanceSampleRate = rate,
                    hangThresholdMs = threshold,
                    networkName = networkName,
                    logger = { warnings.add(it) },
                )
            val platform = mapOf("\$device_model" to "M", "\$screen" to "1x1")
            val client =
                Duckpanel({
                    sessionReads++
                    wall
                }, { now }).init("key", options.configure(), platform, "production")
            try {
                run(client)
                client.flush().join()
            } finally {
                client.close().get(10, SECONDS)
            }
        } finally {
            server.stop(0)
        }
        return received.toList()
    }

    private fun JsonObject.measurement(
        name: String,
        duration: Long,
    ): JsonObject {
        assertEquals(JsonPrimitive(name), this["event"])
        val props = getValue("props").jsonObject
        assertEquals(JsonPrimitive(duration), props["\$duration_ms"])
        assertTrue("\$session_id" in props && "super" !in props)
        return props
    }

    @Test fun consentRunsOnWorkerAndSurvivesListenerFailure() {
        val calls = mutableListOf<Pair<Boolean, String>>()
        batch { client ->
            client.onConsent {
                calls.add(it to Thread.currentThread().name)
                error("listener failure")
            }
            client.optOut().join()
            client.optIn().join()
            client.onConsent(null)
            client.optOut().join()
        }
        assertEquals(listOf(false, true, false).map { it to "duckpanel" }, calls)
    }

    @Test fun startsAndHangsIgnoreSampling() {
        val events =
            batch(rate = 0.0) {
                it.register(buildJsonObject { put("super", true) })
                it.recordAppStart(812.4, "cold")
                it.recordAppStart(60001.0, "warm")
                it.recordHang(500.0)
                it.screen("Home")
                it.recordScreenLoad(240.0)
            }
        assertEquals(2, events.size)
        assertEquals(JsonPrimitive("cold"), events.first().measurement("\$app_start", 812)["\$start_kind"])
        assertTrue("\$screen_name" !in events.last().measurement("\$hang", 500))
        assertTrue(warnings.isEmpty())
    }

    @Test fun invalidMeasurementsWarn() {
        assertTrue(
            batch {
                it.recordAppStart(-1.0, "warm")
                it.recordAppStart(Double.NaN, "cold")
                it.recordAppStart(1.0, "hot")
                it.screen("Home")
                it.recordScreenLoad(-1.0)
                it.recordHang(-5.0)
            }.isEmpty(),
        )
        assertEquals(5, warnings.size)
        assertTrue(warnings.all { it.startsWith("duckpanel: ") })
    }

    @Test fun screenLoadsRequireScreenAndExpireAfterOneMinute() {
        val events =
            batch {
                it.recordScreenLoad(1.0)
                it.screen("Home")
                it.recordScreenLoad(60001.0)
                repeat(61) { _ -> it.recordScreenLoad(240.0) }
                now += 60_000
                it.recordScreenLoad(241.0)
            }
        assertEquals(61, events.size)
        events.dropLast(1).forEach {
            assertEquals(JsonPrimitive("Home"), it.measurement("\$screen_load", 240)["\$screen_name"])
        }
        events.last().measurement("\$screen_load", 241)
        assertTrue(warnings.isEmpty())
    }

    @Test fun hangsRespectThresholdAndSpacing() {
        assertEquals(500L, DuckpanelOptions().hangThresholdMs)
        val events =
            batch {
                it.recordHang(499.0)
                it.screen("Feed")
                it.recordHang(600.0)
                it.recordHang(600.0)
                now += 10_000
                it.recordHang(700.0)
            }
        assertEquals(2, events.size)
        assertEquals(JsonPrimitive("Feed"), events.first().measurement("\$hang", 600)["\$screen_name"])
        events.last().measurement("\$hang", 700)
        assertTrue(warnings.isEmpty())
    }

    @Test fun hangThresholdClampsAtStartup() {
        batch(threshold = 100) {
            it.sampled().join()
            assertTrue("hangThresholdMs" in warnings.single())
            it.recordHang(249.0)
            it.recordHang(249.5)
        }.single().measurement("\$hang", 250)
    }

    @Test fun disabledAndOptedOutMeasurementsAreDropped() {
        fun record(client: DuckpanelClient) {
            client.screen("Home")
            client.recordAppStart(10.0, "warm")
            client.recordScreenLoad(10.0)
            client.recordHang(600.0)
        }
        val off = PerformanceOptions(appStart = false, screenLoad = false, hangs = false)
        assertTrue(batch(off, run = ::record).isEmpty())
        assertTrue(
            batch {
                it.optOut().join()
                record(it)
            }.isEmpty(),
        )
    }

    @Test fun screenListenerSkipsScreensWhileOptedOut() {
        val calls = mutableListOf<String>()
        batch { client ->
            client.onScreen { calls += it }
            client.optOut().join()
            client.screen("A")
            client.optIn().join()
            client.screen("B")
            assertEquals(listOf("B"), calls)
        }
    }

    @Test fun screenListenerRunsSynchronouslyAndCanBeRemoved() {
        val calls = mutableListOf<Pair<String, Thread>>()
        batch { client ->
            client.onScreen { calls += it to Thread.currentThread() }
            client.screen("A")
            client.screen("")
            assertEquals(listOf("A" to Thread.currentThread()), calls)
            client.onScreen(null)
            client.screen("B")
            assertEquals(1, calls.size)
        }
    }

    @Test fun throwingListenerCannotPreventScreenChange() {
        val event =
            batch {
                it.onScreen { error("failure") }
                it.screen("B")
                it.recordScreenLoad(10.0)
            }.single()
        assertEquals(JsonPrimitive("B"), event.measurement("\$screen_load", 10)["\$screen_name"])
    }

    @Test fun closeRemovesScreenListener() {
        var calls = 0
        batch {
            it.onScreen { calls++ }
            it.close().join()
            it.screen("B")
        }
        assertEquals(0, calls)
    }

    @Test fun measuringHooksAreSynthetic() {
        assertTrue(Class.forName("io.duckpanel.NamingKt").getMethod("endpointName", String::class.java).isSynthetic)
        val methods = DuckpanelClient::class.java.methods
        for (name in listOf("recordFrame", "recordCall", "checkDue", "sampled")) {
            assertTrue(methods.single { it.name == name }.isSynthetic, name)
        }
    }

    @Test fun measuringHooksRequireOptIn() {
        // RequiresOptIn has binary retention, so reflection cannot read its level.
        val output = StringWriter()
        val writer = PrintWriter(output)
        val javap = ToolProvider.findFirst("javap").orElseThrow()
        val marker = DuckpanelClient::class.java.getResource("DuckpanelInternal.class")!!
        assertEquals(0, javap.run(writer, writer, "-v", marker.toString()))
        assertTrue(output.toString().contains("level=Lkotlin/RequiresOptIn\$Level;.ERROR"))
    }

    @Test fun samplingReturnsWhileStartupIsPending() {
        val release = CountDownLatch(1)
        val options =
            DuckpanelOptions(
                "http://127.0.0.1",
                storageDirectory = dir,
                ttl = JsonPrimitive("invalid"),
                logger = { release.await(5, SECONDS) },
            )
        val client = Duckpanel().init("key", options)
        try {
            val decision = client.sampled()
            assertTrue(!decision.isDone)
            assertTrue(decision.complete(false))
            val actual = client.sampled()
            release.countDown()
            assertEquals(true, actual.get(5, SECONDS))
        } finally {
            release.countDown()
            client.close().get(5, SECONDS)
        }
    }

    @Test fun samplingDecision() {
        batch(rate = 1.0) { assertEquals(true, it.sampled().get(5, SECONDS)) }
        batch(rate = 0.0) { assertEquals(false, it.sampled().get(5, SECONDS)) }
        val refused = Duckpanel().init("key", DuckpanelOptions("invalid", storageDirectory = dir, logger = {}))
        assertEquals(false, refused.sampled().get(5, SECONDS))
    }

    @Test fun performanceSwitches() {
        val all = PerformanceKind.entries
        batch { assertEquals(all, all.filter(it::measures)) }
        batch(PerformanceOptions(frames = false)) {
            assertEquals(all - PerformanceKind.FRAMES, all.filter(it::measures))
        }
        batch(PerformanceOptions(hangs = false), rate = 0.0) {
            assertEquals(listOf(PerformanceKind.APP_START, PerformanceKind.WEB_VITALS), all.filter(it::measures))
        }
        assertTrue(warnings.isEmpty())
    }

    @Test fun sampleRateClamps() {
        for (rate in listOf(1.5, -1.0, Double.NaN)) {
            warnings.clear()
            batch(rate = rate) { client ->
                assertTrue(warnings.single().startsWith("duckpanel: performanceSampleRate"))
                for (kind in PerformanceKind.entries) {
                    val sampled = kind in listOf(PerformanceKind.SCREEN_LOAD, PerformanceKind.FRAMES, PerformanceKind.NETWORK)
                    assertEquals(!sampled || rate != -1.0, client.measures(kind))
                }
            }
        }
    }

    @Test fun sampleSurvivesRestartResetAndOptOut() {
        fun sample(): Double {
            val state = Json.parseToJsonElement(dir.resolve("state.json").readText()).jsonObject
            return state.getValue("sample").jsonPrimitive.double
        }

        batch { }
        val draw = sample()
        assertTrue(draw >= 0 && draw < 1)
        batch(rate = draw) {
            assertTrue(!it.measures(PerformanceKind.FRAMES))
            it.reset().join()
            assertEquals(draw, sample())
            it.optOut().join()
            assertEquals(draw, sample())
        }
    }

    @Test fun invalidSamplePreservesQueue() {
        val file = dir.resolve("state.json")
        for (field in listOf(""""sample":"x",""", """"sample":2,""", "")) {
            file.writeText("""{$field"events":[{"event":"queued"}],"batches":[],"dropped":0}""")
            val events = batch { }
            assertEquals(listOf(JsonPrimitive("queued")), events.map { it["event"] })
            val state = Json.parseToJsonElement(file.readText()).jsonObject
            val draw = state.getValue("sample").jsonPrimitive.double
            assertTrue(draw >= 0 && draw < 1)
        }
    }

    @Test fun optedOutScreenUpdatesWithoutCrumbs() {
        val ducks = "🦆".repeat(200)
        for (name in listOf("B", ducks + "x")) {
            val report =
                batch { client ->
                    client.optOut()
                    client.screen(name)
                    client.screen("")
                    client.optIn()
                    client.captureError(Exception("after consent"))
                }.single().getValue("props").jsonObject
            assertEquals(JsonPrimitive(if (name == "B") "B" else ducks), report["\$screen_name"])
            assertTrue(report.getValue("\$trail").jsonArray.isEmpty())
        }
        assertEquals(3, warnings.size)
    }

    @Test fun screenOnErrors() {
        val reports =
            batch { client ->
                client.captureError(Exception("first"))
                client.screen("Order 8841")
                client.captureError(Exception("second"))
            }.map { it.getValue("props").jsonObject }
        assertTrue("\$screen_name" !in reports.first())
        val report = reports.last()
        assertEquals(JsonPrimitive("Order 8841"), report["\$screen_name"])
        val trail = report.getValue("\$trail").jsonArray
        val crumb = trail.last().jsonObject
        assertEquals(JsonPrimitive("screen"), crumb["kind"])
        assertEquals(JsonPrimitive("Order 8841"), crumb["message"])
        assertTrue("t" in crumb)
    }

    @Test fun screenLengthCountsCodePoints() {
        val ducks = "🦆".repeat(200)
        val reports =
            batch { client ->
                client.screen("x".repeat(300)).join()
                assertEquals(1, warnings.size)
                client.captureError(Exception("long"))
                client.screen(ducks).join()
                assertEquals(1, warnings.size)
                client.screen("").join()
                assertEquals(2, warnings.size)
                client.captureError(Exception("empty"))
            }.map { it.getValue("props").jsonObject }
        assertEquals(JsonPrimitive("x".repeat(200)), reports.first()["\$screen_name"])
        assertEquals(JsonPrimitive(ducks), reports.last()["\$screen_name"])
    }

    @Test fun beforeSendCanChangeScreen() {
        lateinit var active: DuckpanelClient
        val seen = mutableListOf<String?>()
        beforeSend = {
            seen.add(it["\$screen_name"]?.jsonPrimitive?.content)
            active.screen("B")
            it
        }
        batch { client ->
            active = client
            client.screen("A")
            client.captureError(Exception("first"))
            client.captureError(Exception("second"))
        }
        assertEquals(listOf<String?>("A", "B"), seen)
    }

    @Test fun resetKeepsRunningTimer() {
        batch {
            it.time("checkout").join()
            now += 10
            it.reset().join()
            now += 20
            it.timeEnd("checkout")
        }.single().measurement("\$timing", 30)
    }

    @Test fun resetKeepsOpenFrameWindow() {
        batch {
            it.recordFrame(4.0)
            now += 30_000
            it.reset().join()
            it.flush().join()
            assertTrue(received.isEmpty())
            now += 30_000
            it.checkDue()
            it.flush().join()
            val event = received.single()
            assertEquals(JsonPrimitive("\$frame_stats"), event["event"])
            val props = event.getValue("props").jsonObject
            assertEquals(JsonPrimitive(1), props.getValue("\$buckets").jsonArray[0])
        }
    }

    @Test fun screenSurvivesIdentityAndConsentChanges() {
        val reports =
            batch { client ->
                client.screen("A")
                client.reset()
                client.captureError(Exception("reset"))
                client.flush().join()
                client.optOut()
                client.optIn()
                client.captureError(Exception("opted in"))
            }.map { it.getValue("props").jsonObject }
        assertEquals(2, reports.size)
        for (report in reports) {
            assertEquals(JsonPrimitive("A"), report["\$screen_name"])
            assertTrue(report.getValue("\$trail").jsonArray.isEmpty())
        }
    }

    private fun DuckpanelClient.clicks(
        target: String,
        count: Int = 3,
        gap: Int = 200,
    ) {
        repeat(count) {
            if (it > 0) now += gap
            recordClick(400.0, 300.0, 2000.0, 1000.0, target).join()
        }
        now += 1000
        checkDue()
    }

    @Test fun rageClickMarksSessionAndUsesOnlyPerformanceAndReleaseFields() {
        val event =
            batch(rate = 0.0, configure = { copy(release = "1", updateId = "2", environment = "stage") }) {
                it.screen("Cart")
                it.group("shop", "42")
                it.register(buildJsonObject { put("private", true) })
                it.clicks("Button#pay", 5)
            }.single()
        assertEquals(JsonPrimitive("\$frustration"), event["event"])
        val props = event.getValue("props").jsonObject
        val expected =
            buildJsonObject {
                put("\$kind", "rage_click")
                put("\$target", "Button#pay")
                put("\$count", 5)
                put("\$x", 200)
                put("\$y", 300)
                put("\$screen_name", "Cart")
                put("\$session_start", true)
                put("\$release", "1")
                put("\$update_id", "2")
                put("\$environment", "stage")
                put("\$device_model", "M")
                put("\$app_version", "1")
            }
        assertEquals(expected, JsonObject(props.filterKeys { it in expected }))
        assertEquals(setOf("\$platform", "\$os", "\$os_version", "\$session_id"), props.keys - expected.keys)
    }

    @Test fun rageClicksRequireThreeCloseClicksWithinTheWindow() {
        val events =
            batch { client ->
                client.clicks("two", 2)
                client.clicks("slow", gap = 1000)
                for (x in listOf(0.0, 20.0, 40.0)) client.recordClick(x, 0.0, 100.0, 100.0, "spread").join()
                now += 1000
                client.checkDue()
            }
        assertTrue(events.isEmpty())
    }

    @Test fun rageClickCapsBySessionAndTarget() {
        val events =
            batch { client ->
                repeat(11) { client.clicks("button-$it") }
                client.reset().join()
                client.clicks("pay")
                client.clicks("pay")
                now += 2200
                client.clicks("pay")
            }
        assertEquals(12, events.size)
        assertEquals(2, events.count { it.getValue("props").jsonObject["\$target"] == JsonPrimitive("pay") })
    }

    @Test fun rageClicksRespectConsentAndOption() {
        assertTrue(batch(configure = { copy(frustration = false) }) { it.clicks("disabled") }.isEmpty())
        val event =
            batch { client ->
                client.optOut().join()
                client.clicks("out")
                client.optIn().join()
                client.clicks("in")
            }.single()
        assertEquals(JsonPrimitive("in"), event.getValue("props").jsonObject["\$target"])
    }

    @Test fun rageClickBoundsTargetCountAndCoordinates() {
        val event =
            batch { client ->
                repeat(51) { client.recordClick(-1.0, 101.0, 100.0, 100.0, "🦆".repeat(121)).join() }
                client.recordClick(50.0, 50.0, 100.0, 100.0, "other").join()
            }.single()
        val props = event.getValue("props").jsonObject
        assertEquals(JsonPrimitive("🦆".repeat(120)), props["\$target"])
        assertEquals(JsonPrimitive(50), props["\$count"])
        assertEquals(JsonPrimitive(0), props["\$x"])
        assertEquals(JsonPrimitive(1000), props["\$y"])
    }

    @Test fun onlySdkCanSendReservedEvents() {
        val events =
            batch { client ->
                for (name in reservedNames) client.track(name)
                client.track("valid")
                client.identify("u")
                val props = Json.parseToJsonElement("""{"level":1}""").jsonObject
                client.setUserProperties(props)
                client.setOnce(props)
                client.increment("n")
                client.captureError(Exception("test"))
            }
        val names = events.map { it.getValue("event").jsonPrimitive.content }
        assertEquals(listOf("valid", "\$identify", "\$set", "\$set_once", "\$add", "\$error"), names)
    }

    @Test fun checkoutUsesMonotonicTimeAndOnlyPerformanceProperties() {
        val event =
            batch { client ->
                client.register(
                    buildJsonObject {
                        put("plan", "paid")
                        put("\$platform", "super")
                    },
                )
                client.time("checkout").join()
                wall += 864_000_000
                now += 1234
                client.timeEnd("checkout", buildJsonObject { put("cart", 3) })
            }.single()
        assertEquals(JsonPrimitive("\$timing"), event["event"])
        assertEquals(JsonPrimitive(7), event["ttl_days"])
        val props = event.getValue("props").jsonObject
        assertEquals(
            setOf(
                "\$name",
                "\$duration_ms",
                "cart",
                "\$platform",
                "\$os",
                "\$os_version",
                "\$app_version",
                "\$device_model",
                "\$session_start",
                "\$session_id",
            ),
            props.keys,
        )
        assertEquals(JsonPrimitive("checkout"), props["\$name"])
        assertEquals(JsonPrimitive(1234), props["\$duration_ms"])
        assertEquals(JsonPrimitive(3), props["cart"])
        assertEquals(JsonPrimitive("M"), props["\$device_model"])
        assertTrue(props["\$platform"] != JsonPrimitive("super"))
    }

    @Test fun restartAndCapacity() {
        val events =
            batch { client ->
                client.timeEnd("missing").join()
                assertEquals(1, warnings.size)
                client.time("a")
                now += 100
                client.time("a").join()
                assertEquals(2, warnings.size)
                now += 50
                client.timeEnd("a")
                repeat(100) { client.time("t$it") }
                client.time("t100").join()
                assertEquals(3, warnings.size)
                client.timeEnd("t100").join()
                assertEquals(4, warnings.size)
                client.timeEnd("t0")
            }
        assertEquals(
            listOf("a", "t0"),
            events.map {
                it
                    .getValue("props")
                    .jsonObject
                    .getValue("\$name")
                    .jsonPrimitive.content
            },
        )
        assertEquals(JsonPrimitive(50), events.first().getValue("props").jsonObject["\$duration_ms"])
    }

    @Test fun durationLimitAndRounding() {
        val events =
            batch { client ->
                for (delta in listOf(86_400_001.0, 86_400_000.0, 1.6)) {
                    client.time("a")
                    now += delta
                    client.timeEnd("a")
                }
            }
        assertEquals(1, warnings.size)
        assertEquals(
            listOf(86400000, 2),
            events.map {
                it
                    .getValue("props")
                    .jsonObject
                    .getValue("\$duration_ms")
                    .jsonPrimitive.content
                    .toInt()
            },
        )
    }

    @Test fun invalidNamesAndProperties() {
        val events =
            batch { client ->
                for (name in listOf("", "a".repeat(256))) {
                    client.time(name)
                    client.timeEnd(name)
                }
                for (key in listOf("\$x", "\$name", "\$duration_ms", "oversized")) {
                    client.time("a")
                    client.timeEnd("a", buildJsonObject { put(key, if (key == "oversized") "a".repeat(8193) else "x") })
                }
            }
        assertTrue(events.isEmpty())
        assertEquals(8, warnings.size)
    }

    @Test fun optOutClearsAndIgnoresTimers() {
        val events =
            batch { client ->
                client.time("a")
                client.optOut()
                client.time("b")
                client.timeEnd("b").join()
                assertTrue(warnings.isEmpty())
                client.optIn()
                client.timeEnd("a")
            }
        assertTrue(events.isEmpty())
        assertTrue(warnings.single().contains("not running"))
    }

    @Test fun refusedEndpointWarnsForBothCalls() {
        val client = Duckpanel().init("key", DuckpanelOptions("invalid") { warnings.add(it) })
        warnings.clear()
        client.time("a").join()
        client.timeEnd("a").join()
        assertEquals(List(2) { "duckpanel: call before init, ignored" }, warnings)
    }

    @Test fun minuteFromFirstMeasurement() {
        batch { client ->
            client.register(buildJsonObject { put("super", true) }).join()
            val reads = sessionReads
            now = 12000.0
            client.recordFrame(4.49)
            client.screen("home")
            client.recordFrame(4.5)
            client.recordCall("items", "get", 10.0, true)
            client.recordCall("items", "GET", 11.0, false)
            now += 59999
            client.checkDue()
            client.flush().join()
            assertTrue(received.isEmpty())
            now++
            client.checkDue()
            client.flush().join()
            assertEquals(3, received.size)
            assertEquals(reads, sessionReads)
        }
        val frames = received.filter { it["event"] == JsonPrimitive("\$frame_stats") }.map { it.getValue("props").jsonObject }
        assertEquals(listOf(JsonPrimitive("unknown"), JsonPrimitive("home")), frames.map { it["\$scene"] })
        assertEquals(JsonPrimitive(1), frames.first().getValue("\$buckets").jsonArray[0])
        assertEquals(JsonPrimitive(1), frames.last().getValue("\$buckets").jsonArray[1])
        val call = received.single { it["event"] == JsonPrimitive("\$network_stats") }.getValue("props").jsonObject
        assertEquals(JsonPrimitive("items"), call["\$endpoint"])
        assertEquals(JsonPrimitive("GET"), call["\$method"])
        assertEquals(JsonPrimitive(1), call["\$failed"])
        assertEquals(listOf(JsonPrimitive(1), JsonPrimitive(1)), call.getValue("\$buckets").jsonArray.take(2))
        for (props in frames + call) assertTrue("\$session_id" !in props && "super" !in props)
    }

    private fun DuckpanelClient.finishMinute() {
        now += 60_000
        checkDue()
        flush().join()
    }

    @Test fun requestNamesAndFailures() {
        batch {
            it.recordRequest("https://u:p@h/x/8841?token=s#f", "get", 10.5, null)
            it.recordRequest("https://h/down", "get", 1.0, 503)
            it.recordRequest("https://h/missing", "get", 1.0, 404)
            it.finishMinute()
            assertEquals(3, received.size)
        }
        val calls = received.map { it.getValue("props").jsonObject }
        assertEquals(listOf("h/x/*", "h/down", "h/missing"), calls.map { it.getValue("\$endpoint").jsonPrimitive.content })
        assertTrue(calls.all { it["\$method"] == JsonPrimitive("GET") })
        assertEquals(listOf(1, 1, 0).map { JsonPrimitive(it) }, calls.map { it["\$failed"] })
        assertEquals(JsonPrimitive(1), calls.first().getValue("\$buckets").jsonArray[1])
    }

    @Test fun ownRequestsAndInvalidUrlsSkipNaming() {
        val base = "https://host.example"
        val seen = mutableListOf<String>()
        val options =
            DuckpanelOptions(base, storageDirectory = dir, networkName = { url, _, _ ->
                seen.add(url)
                null
            })
        val client = Duckpanel({ wall }, { now }).init("key", options)
        try {
            for (suffix in listOf("", "/v1/batch?key=k", "?x", "#x", ".evil/x")) {
                client.recordRequest(base + suffix, "get", 1.0, 200)
            }
            client.recordRequest("data:x", "get", 1.0, 200)
            client.finishMinute()
        } finally {
            client.close().join()
        }
        assertEquals(listOf("$base.evil/x"), seen)
    }

    @Test fun customRequestNames() {
        val seen = mutableListOf<List<String>>()
        batch(networkName = { url, method, name ->
            seen.add(listOf(url, method, name))
            if (name == "h/drop") null else "renamed"
        }) {
            it.recordRequest("https://h/drop", "get", 1.0, 200)
            it.recordRequest("https://h/42?q", "get", 1.0, 200)
            it.finishMinute()
        }
        assertEquals(listOf("https://h/42?q", "GET", "h/*"), seen.last())
        assertEquals(JsonPrimitive("renamed"), received.single().getValue("props").jsonObject["\$endpoint"])
    }

    @Test fun badNamesWarnOncePerClientAndFallBack() {
        for (throws in listOf(false, true)) {
            warnings.clear()
            batch(networkName = { _, _, _ -> if (throws) error("bad name") else "" }) { client ->
                repeat(2) { client.recordRequest("https://h/x", "get", 1.0, 200) }
                client.finishMinute()
            }
            assertTrue(warnings.single().startsWith("duckpanel: "))
            val props = received.single().getValue("props").jsonObject
            assertEquals(JsonPrimitive("h/x"), props["\$endpoint"])
            assertEquals(JsonPrimitive(2), props.getValue("\$buckets").jsonArray[0])
        }
    }

    @Test fun disabledRequestsSkipNaming() {
        var calls = 0
        val callback = { _: String, _: String, name: String ->
            calls++
            name
        }

        fun request(client: DuckpanelClient) {
            client.recordRequest("https://h/x", "get", 1.0, 200)
            client.finishMinute()
            assertTrue(received.isEmpty())
        }
        batch(PerformanceOptions(network = false), networkName = callback, run = ::request)
        batch(rate = 0.0, networkName = callback, run = ::request)
        batch(networkName = callback) {
            it.optOut().join()
            request(it)
        }
        assertEquals(0, calls)
    }

    @Test fun closeDeliversOpenFrameWindow() {
        batch { client ->
            client.recordFrame(5.0)
            client.close().get(10, SECONDS)
            assertEquals(JsonPrimitive("\$frame_stats"), received.single()["event"])
        }
    }

    @Test fun summaryLimitsAndEarlyEnds() {
        batch { client ->
            repeat(11) {
                client.screen("scene$it")
                client.recordFrame(1.0)
            }
            client.background()
            client.flush().join()
            assertEquals(11, received.size)
            assertEquals(JsonPrimitive("other"), received.last().getValue("props").jsonObject["\$scene"])
            repeat(51) { client.recordCall("item$it", "post", 1.0, false) }
        }
        assertEquals(62, received.size)
        val other = received.last().getValue("props").jsonObject
        assertEquals(JsonPrimitive("other"), other["\$endpoint"])
        assertEquals(JsonPrimitive("OTHER"), other["\$method"])
    }

    @Test fun invalidMeasurements() {
        batch {
            it.recordFrame(-1.0)
            it.recordCall("items", "get", Double.NaN, true)
            it.recordFrame(Double.POSITIVE_INFINITY)
            it.recordFrame(1.0)
        }
        assertEquals(3, warnings.size)
        assertTrue(warnings.all { it.startsWith("duckpanel: ") })
        val buckets =
            received
                .single()
                .getValue("props")
                .jsonObject
                .getValue("\$buckets")
                .jsonArray
        assertEquals(1, buckets.sumOf { it.jsonPrimitive.content.toInt() })
    }

    @Test fun disabledAndDiscardedWindows() {
        fun record(client: DuckpanelClient) {
            client.recordFrame(1.0)
            client.recordCall("items", "get", 5.0, false)
        }
        assertTrue(batch(PerformanceOptions(frames = false, network = false), run = ::record).isEmpty())
        assertTrue(batch(rate = 0.0, run = ::record).isEmpty())
        batch {
            record(it)
            it.optOut()
            record(it)
            it.optIn()
        }
        assertTrue(received.isEmpty())
    }

    @Test fun hangErrorClamp() {
        val options = DuckpanelOptions(storageDirectory = dir, captureErrors = true, hangErrorMs = 100, logger = { warnings.add(it) })
        val client = Duckpanel().init("key", options)
        client.hasOptedOut().join()
        assertEquals(500L, client.hangErrorMs())
        assertTrue("duckpanel: hangErrorMs clamped to 500" in warnings)
        client.close().join()
    }
}
