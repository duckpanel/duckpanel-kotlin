package io.duckpanel

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import java.util.zip.GZIPInputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(DuckpanelInternal::class)
class DeliveryTest {
    private var now = 0.0
    private var logCalls = 0
    private var lines = listOf("private")
    private val masks = mutableListOf<Boolean>()
    private var shot: Screenshot? = Screenshot("image/png") { ByteArray(42) }

    private fun camera(opts: DuckpanelOptions = options().copy(attachScreenshot = true)): DuckpanelClient {
        val client = Duckpanel(monotonicClock = { now }).init("a&b", opts)
        client.attachmentSource(
            object : AttachmentSource {
                override fun screenshot(mask: Boolean): Screenshot? {
                    masks.add(mask)
                    return shot
                }

                override fun log() = lines.also { logCalls++ }
            },
        )
        return client
    }

    private fun reports(client: DuckpanelClient): List<JsonObject> {
        client.close().get(10, SECONDS)
        return batch().getValue("events").jsonArray.map { it.jsonObject.getValue("props").jsonObject }
    }

    private fun JsonObject.listing() = get("\$attachments")?.jsonArray?.single()?.jsonObject

    @Test fun logsFollowScreenshotsEvenWhenMaskingFails() {
        val client = camera(options().copy(attachScreenshot = true, attachLogs = true))
        client.captureFatal(Exception("both"))
        now += 2000
        shot = null
        client.captureFatal(Exception("log only"))
        val kinds =
            reports(client).map { report ->
                report.getValue("\$attachments").jsonArray.map {
                    it.jsonObject
                        .getValue("kind")
                        .jsonPrimitive.content
                }
            }
        assertEquals(listOf(listOf("screenshot", "log"), listOf("log")), kinds)
        assertEquals(2, logCalls)
    }

    @Test fun logsOffNeverReadsSource() {
        val client = camera()
        client.captureFatal(Exception())
        reports(client)
        assertEquals(0, logCalls)
    }

    @Test fun logVetoDropsThrowsOrClears() {
        var calls = 0
        val client =
            camera(
                options().copy(attachLogs = true, beforeAttachment = {
                    when (++calls) {
                        1 -> false
                        2 -> error("veto")
                        else -> {
                            it.lines!!.clear()
                            true
                        }
                    }
                }),
            )
        repeat(3) { client.captureFatal(Exception("report $it")) }
        assertTrue(reports(client).all { it.listing() == null })
        assertEquals(3, calls)
    }

    private fun capturedLog(veto: ((AttachmentInfo) -> Boolean)? = null): String {
        val attachments = Attachments(options().copy(attachLogs = true, beforeAttachment = veto))
        attachments.source =
            object : AttachmentSource {
                override fun screenshot(mask: Boolean) = null

                override fun log() = lines
            }
        val item = attachments.capture(AttachmentInfo("log", "Home", "Error", false, true, mutableListOf()), 0)!!
        assertEquals("text/plain", item.type)
        val empty = JsonObject(emptyMap())
        val entry = attachments.list(listOf(item), empty, empty, empty)!!.listing()!!
        assertEquals(JsonPrimitive(item.bytes.size), entry["bytes"])
        return GZIPInputStream(item.bytes.inputStream()).bufferedReader().use { it.readText() }
    }

    @Test fun logCapsAndGzip() {
        lines = List(600) { "line $it" } + "é".repeat(3000)
        val expected = lines.takeLast(500).dropLast(1) + "é".repeat(1024)
        assertEquals(expected.joinToString("\n"), capturedLog())
        var seen: List<String>? = null
        val edited =
            capturedLog {
                val copy = it.lines!!
                seen = copy.toList()
                copy.clear()
                copy.add("x" + "é".repeat(2000))
                true
            }
        assertEquals(expected, seen)
        assertEquals("x" + "é".repeat(1023), edited)
        assertEquals(601, lines.size)
    }

    @Test fun logTotalIncludesNewlinesAndKeepsNewestWholeLines() {
        lines = List(129) { "$it".padEnd(2048, 'a') }
        assertEquals(lines.takeLast(127).joinToString("\n"), capturedLog())
    }

    @Test fun editedScreenCannotBypassExclusion() {
        val seen = mutableListOf<String?>()
        val client =
            camera(
                options().copy(
                    attachScreenshot = true,
                    noScreenshotOn = listOf("Checkout"),
                    beforeSend = { JsonObject(it + ("\$screen_name" to JsonPrimitive("redacted"))) },
                    beforeAttachment = {
                        seen.add(it.screenName)
                        true
                    },
                ),
            )
        for (screen in listOf(null, "Checkout", "Home")) {
            if (screen != null) client.screen(screen).join()
            client.captureFatal(Exception(screen))
            now += 2000
        }
        assertEquals(listOf(false, false, true), reports(client).map { it.listing() != null })
        assertEquals(listOf<String?>("redacted"), seen)
        assertEquals(listOf(true), masks)
    }

    @Test fun closeDuringVetoSavesBareReport() {
        lateinit var client: DuckpanelClient
        client =
            camera(
                options().copy(attachScreenshot = true, beforeAttachment = {
                    client.close()
                    true
                }),
            )
        client.captureFatal(Exception("pending"))
        client.close().get(10, SECONDS)
        assertEquals(1, bodies.size)
        val report = reports(client).single()
        assertEquals(JsonPrimitive("pending"), report["\$error_message"])
        assertEquals(null, report.listing())
    }

    @Test fun resetDropsPendingReport() = checkPendingDiscard { it.reset().join() }

    @Test fun optOutThenInDropsPendingReport() =
        checkPendingDiscard {
            it.optOut().join()
            it.optIn().join()
        }

    private fun checkPendingDiscard(change: (DuckpanelClient) -> Unit) {
        lateinit var client: DuckpanelClient
        client =
            camera(
                options().copy(attachScreenshot = true, beforeAttachment = {
                    change(client)
                    true
                }),
            )
        client.captureFatal(Exception("old"))
        client.track("new")
        assertEquals(1, reports(client).size)
    }

    @Test fun fatalInfoMatchesReport() {
        var info: AttachmentInfo? = null
        val client =
            camera(
                options().copy(attachScreenshot = true, beforeAttachment = {
                    info = it
                    true
                }),
            )
        client.captureFatal(Exception())
        val report = reports(client).single()
        val value = checkNotNull(info)
        assertTrue(value.fatal)
        assertTrue(!value.handled)
        assertEquals(JsonPrimitive(value.fatal), report["\$fatal"])
        assertEquals(JsonPrimitive(value.handled), report["\$handled"])
    }

    @Test fun screenshotDefaultsAndEligibility() {
        val off = camera(options())
        off.captureFatal(Exception())
        assertEquals(null, reports(off).single().listing())
        val client = camera()
        client.captureError(Exception())
        client.captureFatal(Exception())
        val sent = reports(client)
        assertEquals(null, sent.first().listing())
        val item = checkNotNull(sent.last().listing())
        assertEquals(JsonPrimitive("screenshot"), item["kind"])
        assertEquals(JsonPrimitive(42), item["bytes"])
        val id = java.util.UUID.fromString(item.getValue("id").jsonPrimitive.content)
        assertEquals(4, id.version())
        assertEquals(2, id.variant())
        assertEquals(listOf(true), masks)
    }

    @Test fun handledAndMaskOverride() {
        val client = camera(options().copy(attachScreenshot = true, attachOn = AttachOn.ALL, mask = false))
        client.captureError(Exception())
        assertTrue(reports(client).single().listing() != null)
        assertEquals(listOf(false), masks)
    }

    @Test fun finalReportAndCallingThread() {
        lateinit var client: DuckpanelClient
        var info: AttachmentInfo? = null
        var thread: Thread? = null
        var index = 0
        client =
            camera(
                options().copy(attachScreenshot = true, beforeSend = {
                    client.captureError(Exception())
                    when (index++) {
                        0 -> null
                        1 -> JsonObject(it + ("\$mechanism" to JsonPrimitive("hang")))
                        2 -> JsonObject(it + ("\$handled" to JsonPrimitive("false")))
                        else -> JsonObject(it + mapOf("\$handled" to JsonPrimitive(false), "\$error_type" to JsonPrimitive("edited")))
                    }
                }, beforeAttachment = {
                    info = it
                    thread = Thread.currentThread()
                    true
                }),
            )
        client.screen("Home").join()
        repeat(4) { client.captureError(Exception()) }
        val sent = reports(client)
        assertEquals(listOf(false, false, true), sent.map { it.listing() != null })
        assertEquals(listOf(true), masks)
        assertEquals(Thread.currentThread(), thread)
        val value = checkNotNull(info)
        assertEquals("screenshot", value.kind)
        assertEquals(null, value.lines)
        assertEquals("Home", value.screenName)
        assertEquals("edited", value.errorType)
        assertEquals(false, value.handled)
        assertEquals(false, value.fatal)
    }

    @Test fun slotTakenBeforeVeto() {
        var calls = 0
        val client =
            camera(
                options().copy(attachScreenshot = true, beforeAttachment = {
                    when (++calls) {
                        1 -> false
                        2 -> error("veto")
                        else -> true
                    }
                }),
            )
        for (ms in listOf(0, 1999, 2000, 4000)) {
            now = ms.toDouble()
            client.captureFatal(Exception())
        }
        assertEquals(listOf(false, false, false, true), reports(client).map { it.listing() != null })
        assertEquals(listOf(true), masks)
        assertEquals(3, calls)
    }

    @Test fun excludedScreens() {
        val client = camera(options().copy(attachScreenshot = true, noScreenshotOn = listOf("Checkout", "/settings/*")))
        val cases =
            listOf(
                null to false,
                "Checkout" to false,
                "checkout" to true,
                "Checkout2" to true,
                "/settings/profile" to false,
                "/settings/a/b" to false,
                "/settings/" to false,
                "/settings" to true,
                "Home" to true,
            )
        for ((screen, _) in cases) {
            if (screen != null) client.screen(screen).join()
            client.captureFatal(Exception(screen))
            now += 2000
        }
        assertEquals(cases.map { it.second }, reports(client).map { it.listing() != null })
        assertEquals(4, masks.size)
    }

    @Test fun unavailableAndOversize() {
        val client = camera()
        shot = null
        client.captureFatal(Exception())
        val retries = mutableListOf<Boolean>()
        for (size in listOf(307201, 307200)) {
            now += 2000
            shot =
                Screenshot("image/jpeg") { retry ->
                    retries.add(retry)
                    ByteArray(if (retry) size else 307201)
                }
            client.captureFatal(Exception())
        }
        assertEquals(listOf(null, null, JsonPrimitive(307200)), reports(client).map { it.listing()?.get("bytes") })
        assertEquals(listOf(false, true, false, true), retries)
    }

    @Test fun heldLimits() {
        val client = camera()
        repeat(11) {
            client.captureFatal(Exception(it.toString()))
            now += 2000
        }
        assertEquals(10, reports(client).count { it.listing() != null })
        assertEquals(10, masks.size)
        val attachments = Attachments(options())
        attachments.held["id"] = HeldAttachment("screenshot", "image/jpeg", ByteArray(5242879), 0)
        assertTrue(attachments.canHold(1))
        assertTrue(!attachments.canHold(2))
    }

    @Volatile private var answer: () -> String = { "" }
    private val puts = LinkedBlockingQueue<Pair<String, ByteArray>>()

    private fun uploads(status: () -> Int = { 200 }) {
        answer = {
            val props =
                batch()["events"]!!
                    .jsonArray
                    .first()
                    .jsonObject["props"]!!
                    .jsonObject
            props["\$attachments"]!!.jsonArray.joinToString(prefix = """{"attachments":[""", postfix = "]}") {
                val id = it.jsonObject["id"]!!.jsonPrimitive.content
                """{"id":"$id","token":"t-$id"}"""
            }
        }
        server.createContext("/v1/attachments/") { exchange ->
            exchange.use {
                val id = it.requestURI.path.substringAfterLast('/')
                check(it.requestMethod == "PUT" && it.requestURI.toString() == "/v1/attachments/$id?key=a%26b")
                val headers = it.requestHeaders
                check(headers.getFirst("Authorization") == "Bearer t-$id")
                check(headers.getFirst("Content-Encoding") == null)
                val bytes = it.requestBody.readBytes()
                check(headers.getFirst("Content-Length") == bytes.size.toString())
                puts.add(headers.getFirst("Content-Type") to bytes)
                it.sendResponseHeaders(status(), -1)
            }
        }
    }

    private val crashFiles get() = dir.resolve("attachments").toFile()
    private val crashOptions get() = options().copy(attachScreenshot = true)

    @Test fun crashSavedBeforeSourceAndRecursiveCrashSkipsCapture() {
        val client = camera()
        var saved = false
        shot =
            Screenshot("image/png") {
                saved =
                    dir
                        .resolve("state.json")
                        .toFile()
                        .readText()
                        .contains("first crash")
                now += 2000
                if (masks.size == 1) client.captureCrash(Exception("second crash"))
                ByteArray(42)
            }
        client.captureCrash(Exception("first crash"))
        assertTrue(saved)
        assertEquals(1, masks.size)
        assertEquals(2, crashFiles.list()!!.size)
        assertEquals(2, nextStart(client).size)
    }

    @Test fun crashSurvivesThrowingVetoAndSource() {
        var veto = true
        val client = camera(crashOptions.copy(beforeAttachment = { if (veto) error("veto") else true }))
        shot = Screenshot("image/png") { error("source") }
        client.captureCrash(Exception("one"))
        veto = false
        now += 2000
        client.captureCrash(Exception("two"))
        assertEquals(2, nextStart(client).size)
        assertTrue(crashFiles.list().isNullOrEmpty())
    }

    // Restore the state as it was at process death, before closing drains the test client.
    private fun crash(
        opts: DuckpanelOptions = crashOptions,
        edit: DeliveryQueue.() -> Unit = {},
    ) {
        val client = camera(opts)
        client.captureCrash(Exception("crash"))
        val storage = Storage("a&b", opts)
        val queue = storage.read()
        assertEquals(if (opts.attachLogs) 3 else 2, crashFiles.list()!!.size)
        client.close().get(10, SECONDS)
        assertTrue(bodies.isEmpty())
        storage.save(queue.apply(edit))
    }

    // The crashed process stays alive (a crash dialog) but sends nothing; the next start sends.
    private fun nextStart(
        crashed: DuckpanelClient,
        opts: DuckpanelOptions = crashOptions,
    ): List<JsonObject> {
        crashed.close().get(10, SECONDS)
        assertTrue(bodies.isEmpty())
        return reports(start(opts))
    }

    @Test fun crashStopsDeliveryUntilNextStart() {
        val opts = crashOptions.copy(attachLogs = true, flushInterval = 1000)
        val client = camera(opts)
        client.captureError(Exception("handled"))
        client.flush().get(10, SECONDS)
        assertEquals(1, batch().getValue("events").jsonArray.size)
        client.captureCrash(Exception("crash"))
        client.track("after")
        client.flush().get(10, SECONDS)
        Thread.sleep(1500)
        assertTrue(bodies.isEmpty())
        val sent = nextStart(client, opts)
        assertEquals(2, sent.size)
        val listed = sent.mapNotNull { it["\$attachments"] }.single()
        val kinds = listed.jsonArray.map { it.jsonObject.getValue("kind").jsonPrimitive }
        assertEquals(listOf(JsonPrimitive("screenshot"), JsonPrimitive("log")), kinds)
        assertTrue(crashFiles.list()!!.isEmpty())
    }

    @Test fun crashAtThresholdBuildsNothing() {
        val opts = crashOptions.copy(flushAt = 1)
        val client = camera(opts)
        client.captureCrash(Exception("crash"))
        client.track("after")
        client.flush().get(10, SECONDS)
        assertEquals(2, Storage("a&b", opts).read().events.size)
        val sent = nextStart(client)
        assertEquals(2, sent.size)
        assertEquals(JsonPrimitive("screenshot"), sent.first().listing()!!["kind"])
    }

    @Test fun fatalKeepsDelivering() {
        val client = start()
        client.captureFatal(Exception("fatal"))
        client.flush().get(10, SECONDS)
        assertEquals(1, batch().getValue("events").jsonArray.size)
        client.track("later")
        client.close().get(10, SECONDS)
        assertEquals(1, batch().getValue("events").jsonArray.size)
    }

    @Test fun crashRecoveryUploadsStoredBytes() {
        crash()
        uploads()
        val client = start(crashOptions)
        val put = puts.poll(5, SECONDS)!!
        assertEquals("image/png", put.first)
        assertContentEquals(ByteArray(42), put.second)
        client.close().join()
        assertTrue(crashFiles.list()!!.isEmpty())
    }

    @Test fun crashRecoveryPreservesSavedBatch() {
        crash { build(1) }
        val queue = Storage("a&b", crashOptions).read()
        val saved = queue.batches.single().bytes
        val release = CountDownLatch(1)
        respond = {
            release.await()
            202
        }
        val client = start(crashOptions)
        try {
            val sent = take()
            assertTrue(crashFiles.list()!!.isEmpty())
            assertContentEquals(saved, sent)
            assertTrue(client.attachments.held.isEmpty())
        } finally {
            release.countDown()
            client.close().join()
        }
    }

    @Test fun crashRecoveryListsScreenshotAndLogAtDefaultThreshold() {
        val opts = crashOptions.copy(attachLogs = true)
        crash(opts)
        val queue = Storage("a&b", opts).read()
        assertTrue(queue.batches.isEmpty())
        assertEquals(1, queue.events.size)
        val items = reports(start(opts)).single().getValue("\$attachments").jsonArray
        val kinds = items.map { it.jsonObject.getValue("kind").jsonPrimitive }
        assertEquals(listOf(JsonPrimitive("screenshot"), JsonPrimitive("log")), kinds)
        assertTrue(crashFiles.list()!!.isEmpty())
    }

    @Test fun crashRecoveryListsQueuedScreenshot() {
        crash()
        val listing = reports(start(crashOptions)).single().listing()!!
        assertEquals("42", listing["bytes"]!!.jsonPrimitive.content)
        assertEquals(JsonPrimitive("screenshot"), listing["kind"])
        assertTrue(crashFiles.list()!!.isEmpty())
    }

    @Test fun crashRecoveryDropsDisabledAndStrayFiles() {
        crash()
        crashFiles.resolve("stray.tmp").writeText("unfinished")
        assertEquals(null, reports(start()).single().listing())
        assertTrue(crashFiles.list()!!.isEmpty())
    }

    @Test fun crashRecoveryDropsExpired() {
        crash()
        val file = crashFiles.listFiles()!!.single { it.extension == "json" }
        val data = Json.parseToJsonElement(file.readText()).jsonObject
        file.writeText(JsonObject(data + ("captured_at" to JsonPrimitive(0))).toString())
        assertEquals(null, reports(start(crashOptions)).single().listing())
        assertTrue(crashFiles.list()!!.isEmpty())
    }

    @Test fun crashRecoveryDropsMissingReportAndOptedOut() {
        for (out in listOf(false, true)) {
            crash { if (out) choice = true else discard() }
            start(crashOptions).close().join()
            assertTrue(bodies.isEmpty())
            assertTrue(crashFiles.list()!!.isEmpty())
        }
    }

    @Test fun uploadsOnlyRequestedScreenshot() {
        uploads()
        val both = answer
        answer = { both().substringBefore("},") + "}]}" }
        val client = camera(options().copy(attachScreenshot = true, attachLogs = true))
        client.captureFatal(Exception())
        client.flush().get(10, SECONDS)
        client.close().join()
        assertEquals(1, puts.size)
        assertEquals("image/png", puts.single().first)
        assertContentEquals(ByteArray(42), puts.single().second)
    }

    @Test fun missingMalformedOrUnsafeAnswerAndDroppedBatchDeleteHeld() {
        uploads()
        val valid = answer
        val client = camera(options().copy(attachLogs = true))
        for (body in listOf("{}", "invalid", """{"attachments":{}}""", "control", "empty", "drop")) {
            answer = {
                val json = valid()
                when (body) {
                    "control" -> json.replace("t-", "t\\n")
                    "empty" -> json.replace(Regex("t-[a-f0-9-]+"), "")
                    "drop" -> json
                    else -> body
                }
            }
            respond = { if (body == "drop") 400 else 200 }
            client.captureFatal(Exception(body))
            assertEquals(1, client.attachments.held.size)
            client.flush().get(10, SECONDS)
            assertTrue(client.attachments.held.isEmpty())
        }
        client.close().join()
        assertTrue(puts.isEmpty())
    }

    @Test fun serialUploadsFinishOnConflictAndBadRequest() {
        val release = CountDownLatch(1)
        val first = CountDownLatch(1)
        uploads {
            if (puts.size == 1) {
                first.countDown()
                release.await(10, SECONDS)
                409
            } else {
                400
            }
        }
        val client = camera(options().copy(attachScreenshot = true, attachLogs = true))
        client.captureFatal(Exception())
        val log =
            client.attachments.held.values
                .last()
                .bytes
        val flushed = client.flush()
        assertTrue(first.await(5, SECONDS))
        client.hasOptedOut().join()
        assertEquals(
            1,
            client.attachments.held.values
                .sumOf { it.attempts },
        )
        release.countDown()
        flushed.get(10, SECONDS)
        assertTrue(client.attachments.held.isEmpty())
        assertEquals(listOf("image/png", "text/plain"), puts.map { it.first })
        assertContentEquals(log, puts.last().second)
        client.close().join()
    }

    @Test fun retryDelayAndLimits() {
        val item = HeldAttachment("log", "text/plain", byteArrayOf(), 0)
        for (attempt in 1..4) {
            item.attempts = attempt
            assertTrue(item.retry(listOf(0, 503, 429, 500)[attempt - 1], 12345))
            val scale = 1L shl (attempt - 1)
            assertTrue(item.due - 12345 in 800 * scale..1200 * scale)
        }
        item.attempts = 5
        assertTrue(!item.retry(503, 12345))
        item.attempts = 1
        assertTrue(!item.retry(503, 86400001))
    }

    @Test fun retriesOnceThenSucceeds() {
        val second = CountDownLatch(1)
        uploads {
            if (puts.size == 1) {
                503
            } else {
                second.countDown()
                200
            }
        }
        val client = camera()
        client.captureFatal(Exception())
        client.flush().get(10, SECONDS)
        assertTrue(second.await(5, SECONDS))
        client.flush().get(10, SECONDS)
        assertTrue(client.attachments.held.isEmpty())
        assertEquals(2, puts.size)
        client.close().join()
    }

    @Test fun fiveFailuresDeleteUpload() {
        val fifth = CountDownLatch(5)
        uploads {
            fifth.countDown()
            503
        }
        val client = camera()
        client.captureFatal(Exception())
        client.flush()
        assertTrue(fifth.await(30, SECONDS))
        client.flush().get(10, SECONDS)
        assertTrue(client.attachments.held.isEmpty())
        assertEquals(5, puts.size)
        client.close().join()
    }

    @Test fun expiredAttachmentIsDeletedBeforePut() {
        uploads()
        val client = camera()
        client.captureFatal(Exception())
        val held = client.attachments.held
        held[held.keys.single()] = HeldAttachment("log", "text/plain", byteArrayOf(), 0)
        client.flush().get(10, SECONDS)
        assertTrue(held.isEmpty())
        assertTrue(puts.isEmpty())
        client.close().join()
    }

    @Test fun evictedReportReleasesBytes() {
        val client = camera(options().copy(attachScreenshot = true, maxQueuedEvents = 100, flushAt = 500))
        client.captureFatal(Exception())
        assertEquals(1, client.attachments.held.size)
        repeat(100) { client.track("event").join() }
        assertTrue(client.attachments.held.isEmpty())
        client.close().join()
    }

    @Test fun optOutCancelsUploads() = cancelUploads { it.optOut().join() }

    @Test fun resetCancelsUploads() = cancelUploads { it.reset().join() }

    @Test fun closeDoesNotWaitForUpload() = cancelUploads { it.close().get(5, SECONDS) }

    private fun cancelUploads(cancel: (DuckpanelClient) -> Unit) {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        uploads {
            started.countDown()
            release.await(10, SECONDS)
            503
        }
        val client = camera(options().copy(attachScreenshot = true, attachLogs = true))
        client.captureFatal(Exception())
        val first =
            client.attachments.held.values
                .first()
        val flushed = client.flush()
        assertTrue(started.await(5, SECONDS))
        cancel(client)
        assertTrue(client.attachments.held.isEmpty())
        release.countDown()
        flushed.get(10, SECONDS)
        assertEquals(0L, first.due)
        assertEquals(1, puts.size)
        client.close().join()
    }

    @TempDir lateinit var dir: Path
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val bodies = LinkedBlockingQueue<ByteArray>()
    private val warnings = LinkedBlockingQueue<String>()

    @Volatile private var respond: () -> Int = { 202 }
    private val pool = Executors.newCachedThreadPool()

    init {
        server.executor = pool
        server.createContext("/v1/batch") { exchange ->
            exchange.use {
                check(it.requestMethod == "POST" && it.requestURI.rawQuery == "key=a%26b")
                bodies.add(it.requestBody.readBytes())
                val body = answer().encodeToByteArray()
                it.sendResponseHeaders(respond(), if (body.isEmpty()) -1 else body.size.toLong())
                if (body.isNotEmpty()) it.responseBody.write(body)
            }
        }
        server.start()
    }

    @AfterTest fun stop() {
        server.stop(0)
        pool.shutdownNow()
    }

    @Test fun invalidThenPrefixedInit() {
        val sdk = Duckpanel()
        val rejected = sdk.init("a&b", options().copy(endpoint = "ftp://x"))
        assertEquals("duckpanel: invalid endpoint; expected an http(s) base URL without query or fragment", warnings.poll())
        rejected.track("ignored").join()
        rejected.close().join()
        assertEquals(null, sdk.currentClient {})
        server.createContext("/prefix/v1/batch") { exchange ->
            exchange.use {
                check(it.requestURI.rawQuery == "key=a%26b")
                bodies.add(it.requestBody.readBytes())
                it.sendResponseHeaders(202, -1)
            }
        }
        server.removeContext("/v1/batch")
        val client = sdk.init("a&b", options().copy(endpoint = "${options().endpoint}prefix///"))
        client.track("valid")
        client.close().get(10, SECONDS)
        assertEquals(
            JsonPrimitive("valid"),
            batch()
                .getValue("events")
                .jsonArray
                .single()
                .jsonObject["event"],
        )
    }

    private fun options() =
        DuckpanelOptions("http://127.0.0.1:${server.address.port}/", storageDirectory = dir.toFile(), logger = { warnings.add(it) })

    private fun start(opts: DuckpanelOptions = options()) = Duckpanel().init("a&b", opts)

    private fun take() = checkNotNull(bodies.poll(5, SECONDS))

    private fun batch() = Json.parseToJsonElement(GZIPInputStream(take().inputStream()).reader(Charsets.UTF_8).readText()).jsonObject

    @Test fun rejectsOversizedMergedPropertiesAndKeepsSending() {
        val client = start()
        client.track("oversized", JsonObject((1..255).associate { "key$it" to JsonPrimitive(it) }))
        client.track("valid")
        client.close().get(10, SECONDS)

        val events = batch().getValue("events").jsonArray
        assertEquals(
            listOf("valid"),
            events.map {
                it.jsonObject
                    .getValue("event")
                    .jsonPrimitive.content
            },
        )
        assertTrue(warnings.single().startsWith("duckpanel: event exceeds 255 properties"))
    }

    @Test fun platformDefaultsParticipateInMergingAndValidation() {
        val client = Duckpanel().init("a&b", options(), mapOf("\$device_model" to "device"), "development")
        client.register(JsonObject(mapOf("\$device_model" to JsonPrimitive("registered"), "extra" to JsonPrimitive(true))))
        client.track("oversized", JsonObject((1..249).associate { "key$it" to JsonPrimitive(it) }))
        client.track("valid", JsonObject(mapOf("\$device_model" to JsonPrimitive("caller"))))
        client.captureError(IllegalStateException("test"))
        client.close().get(10, SECONDS)

        val props = batch().getValue("events").jsonArray.map { it.jsonObject.getValue("props").jsonObject }
        assertEquals(listOf("caller", "device"), props.map { it.getValue("\$device_model").jsonPrimitive.content })
        assertEquals(
            "development",
            props
                .last()
                .getValue("\$environment")
                .jsonPrimitive.content,
        )
        assertTrue(warnings.single().contains("255 properties"))
    }

    @Test fun concurrentDelivery() {
        val client = start()
        (0..7).map { worker -> pool.submit { repeat(500) { client.track("${worker * 500 + it}") } } }.forEach { it.get() }
        client.close().get(60, SECONDS)
        val events =
            generateSequence {
                if (bodies.isEmpty()) null else batch()
            }.flatMap { it.getValue("events").jsonArray }
                .map {
                    it.jsonObject
                        .getValue("event")
                        .jsonPrimitive.content
                        .toInt()
                }.sorted()
                .toList()
        assertEquals((0 until 4000).toList(), events)
    }

    @Test fun singleFlightAndNonblockingCalls() {
        val gate = CountDownLatch(1)
        respond = {
            gate.await(5, SECONDS)
            204
        }
        val client = start(options().copy(flushAt = 1))
        client.track("first")
        take()
        val done =
            pool.submit {
                client.track("second")
                client.flush()
            }
        done.get(1, SECONDS)
        assertEquals(null, bodies.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS))
        gate.countDown()
        client.close().get(5, SECONDS)
        take()
    }

    @Test fun retriesFrozenAndDropsPermanentFailures() {
        val codes = listOf(429, 503, 400).iterator()
        respond = { codes.next() }
        val client = start(options().copy(flushAt = 1))
        client.track("retry")
        val first = take()
        assertContentEquals(first, take())
        assertContentEquals(first, take())
        client.close().get(5, SECONDS)
        start().close().get(5, SECONDS)
        assertTrue(bodies.isEmpty())
    }

    @Test fun timeoutRetries() {
        val gate = CountDownLatch(1)
        respond = {
            gate.await(4, SECONDS)
            200
        }
        val client = start(options().copy(flushAt = 1).apply { requestTimeout = 300 })
        client.track("slow")
        assertContentEquals(take(), take())
        gate.countDown()
        client.close().get(5, SECONDS)
    }

    @Test fun closePersistsAndRestartSendsImmediately() {
        respond = { 503 }
        val client = start()
        client.track("offline")
        client.close().get(5, SECONDS)
        val first = take()
        respond = { 201 }
        val restarted = start()
        assertContentEquals(first, take())
        restarted.close().get(5, SECONDS)
    }

    @Test fun corruptStateAndInterval() {
        Files.writeString(dir.resolve("state.json"), "{")
        val client = start(options().copy(flushInterval = 1000))
        client.track("timer")
        assertEquals(1, batch().getValue("events").jsonArray.size)
        client.close().get(5, SECONDS)
        assertTrue(warnings.single().startsWith("duckpanel: "))
    }

    @Test fun clampsAndReportsDropsOnce() {
        val client = start(options().copy(flushAt = 501, flushInterval = 0, maxQueuedEvents = 1))
        repeat(103) { client.track("e$it") }
        client.flush().get(5, SECONDS)
        client.track("next")
        client.close().get(5, SECONDS)
        val first = batch()
        assertEquals(100, first.getValue("events").jsonArray.size)
        assertEquals("3", first.getValue("sdk").jsonObject["dropped"].toString())
        assertEquals(null, batch().getValue("sdk").jsonObject["dropped"])
        assertEquals(3, warnings.size)
    }

    @Test fun evictsOldestBuiltBatchesEvenWhileSending() {
        val gate = CountDownLatch(1)
        respond = {
            gate.await(5, SECONDS)
            503
        }
        val client = start(options().copy(maxQueuedEvents = 100))
        repeat(50) { client.track(it.toString()) }
        take()
        for (i in 50 until 200) client.track(i.toString())
        val done = client.close()
        gate.countDown()
        done.get(5, SECONDS)
        bodies.clear()
        respond = { 200 }
        start().close().get(5, SECONDS)
        val saved = listOf(batch(), batch())
        assertEquals(listOf("50", "50"), saved.map { it.getValue("sdk").jsonObject["dropped"].toString() })
        val events = saved.flatMap { it.getValue("events").jsonArray }
        assertEquals(
            (100 until 200).map { it.toString() },
            events.map {
                it.jsonObject
                    .getValue("event")
                    .jsonPrimitive.content
            },
        )
        assertTrue(bodies.isEmpty())
    }

    @Test fun trackCompletionIncludesDiskWriteBeforeAnyFlush() {
        val client = start()
        assertTrue(client.track("pending").isDone)
        val recovered = Storage("a&b", options()).read()
        assertEquals(
            "pending",
            recovered.events
                .single()
                .getValue("event")
                .jsonPrimitive.content,
        )
        assertTrue(bodies.isEmpty())
        client.close().get(5, SECONDS)
    }

    private fun events() = batch().getValue("events").jsonArray.map { it.jsonObject }

    @Test fun identityAndProperties() {
        val values = Json.parseToJsonElement("""{"level":1}""").jsonObject
        val client = start(options().copy(ttl = Json.parseToJsonElement("""{"days":7}""")))
        client.register(values)
        client.track("start", ttl = Json.parseToJsonElement("""{"days":2}"""))
        client.identify("")
        client.identify("u")
        client.identify("u")
        client.setUserProperties(values)
        client.setOnce(values)
        client.increment("level")
        client.track("\$internal", ttl = Json.parseToJsonElement("""{"days":1}"""))
        client.close().get(5, SECONDS)
        val sent = events()
        assertEquals(6, sent.size)
        assertEquals("2", sent.first()["ttl_days"].toString())
        assertTrue(sent.drop(1).all { it["ttl_days"].toString() == "7" && it["distinct_id"].toString() == "\"u\"" })
        val props = sent.map { it.getValue("props").jsonObject }
        assertEquals(sent.first()["distinct_id"], props[1]["\$anon_distinct_id"])
        listOf("\$set", "\$set_once", "\$add").forEachIndexed { i, name ->
            assertEquals(name, sent[i + 2].getValue("event").jsonPrimitive.content)
            assertEquals(values, props[i + 2][name])
        }
        assertTrue(warnings.single().startsWith("duckpanel: "))
        val next = start()
        next.track("again")
        next.reset()
        next.track("fresh")
        next.close().get(5, SECONDS)
        val (again, fresh) = events()
        assertEquals(sent.last()["distinct_id"], again["distinct_id"])
        assertTrue(fresh["distinct_id"] != sent.first()["distinct_id"])
        val resumed = again.getValue("props").jsonObject
        val reset = fresh.getValue("props").jsonObject
        assertEquals("1", resumed["level"].toString())
        assertTrue("level" !in reset)
        assertEquals(3, listOf(props.first(), resumed, reset).map { it["\$session_id"] }.distinct().size)
        assertTrue(reset.keys.containsAll(listOf("\$platform", "\$os", "\$os_version", "\$locale")))
    }

    @Test fun consentSurvivesRestartAndDiscardsRetries() {
        val gate = CountDownLatch(1)
        respond = {
            gate.await(5, SECONDS)
            503
        }
        val client = start(options().copy(flushAt = 1))
        client.identify("kept")
        take()
        client.track("pending")
        client.optOut()
        client.identify("")
        client.track("")
        client.optIn()
        client.track("new")
        gate.countDown()
        client.close().get(5, SECONDS)
        assertEquals(
            "new",
            events()
                .single()
                .getValue("event")
                .jsonPrimitive.content,
        )
        respond = { 202 }
        val next = start(options().copy(optOutByDefault = true))
        assertTrue(!next.hasOptedOut().get(5, SECONDS))
        next.flush().get(5, SECONDS)
        next.optOut()
        next.close().get(5, SECONDS)
        assertEquals("\"kept\"", events().single()["distinct_id"].toString())
        val last = start()
        assertTrue(last.hasOptedOut().get(5, SECONDS))
        last.close().get(5, SECONDS)
        assertTrue(bodies.isEmpty() && warnings.isEmpty())
    }

    @Test fun releaseCountsTowardPropertyLimitBeforeSessionCommit() {
        val client = start(options().copy(release = "1"))
        // Five automatic properties and the session mark leave 249 slots without a release.
        client.track("too many", JsonObject((1..249).associate { "key$it" to JsonPrimitive(it) }))
        client.track("accepted")
        val props = reports(client).single()
        assertEquals(JsonPrimitive(true), props["\$session_start"])
        assertEquals(JsonPrimitive("1"), props["\$release"])
        assertEquals(1, warnings.count { it.contains("255 properties") })
    }

    @Test fun releaseFieldsOnEventsAndSummaries() {
        val opts = options().copy(release = "1", updateId = "2", environment = "staging")
        val client = Duckpanel(monotonicClock = { now }).init("a&b", opts)
        client.track("open")
        client.identify("user")
        client.recordAppStart(123.0, "cold")
        client.recordFrame(12.0)
        client.hasOptedOut().join()
        now += 60000
        client.checkDue()
        client.captureError(Exception("broken"))
        val sent = reports(client)
        assertEquals(5, sent.size)
        for (props in sent) {
            assertEquals(JsonPrimitive("1"), props["\$release"])
            assertEquals(JsonPrimitive("2"), props["\$update_id"])
            assertEquals(JsonPrimitive("staging"), props["\$environment"])
        }
    }

    @Test fun productionOmitsEmptyReleaseFieldsAndKeepsErrorEnvironment() {
        val client = start(options().copy(release = "", updateId = ""))
        client.track("open")
        client.recordAppStart(123.0, "cold")
        client.captureError(Exception("broken"))
        val sent = reports(client)
        assertEquals(listOf(null, null, JsonPrimitive("production")), sent.map { it["\$environment"] })
        assertTrue(sent.none { "\$release" in it || "\$update_id" in it })
    }

    @Test fun oversizedUpdateIsValidatedAfterCallerOverrides() {
        val client = start(options().copy(updateId = "x".repeat(8193)))
        client.track("oversized")
        client.recordAppStart(123.0, "cold")
        client.track("override", JsonObject(mapOf("\$update_id" to JsonPrimitive("short"))))
        val props = reports(client).single()
        assertEquals(JsonPrimitive("short"), props["\$update_id"])
        assertEquals(JsonPrimitive(true), props["\$session_start"])
        assertEquals(2, warnings.count { it.contains("8192 bytes") })
    }

    @Test fun screenOnOrdinaryEventsAtQueueTime() {
        val client = start()
        client.track("a")
        client.screen("Shop")
        client.track("b")
        client.screen("Cart")
        client.track("c")
        client.identify("user")
        client.track("override", JsonObject(mapOf("\$screen_name" to JsonPrimitive("Custom"))))
        client.close().join()
        val sent = events()
        assertEquals(listOf("a", "b", "c", "\$identify", "override"), sent.map { it.getValue("event").jsonPrimitive.content })
        assertEquals(
            listOf(null, JsonPrimitive("Shop"), JsonPrimitive("Cart"), JsonPrimitive("Cart"), JsonPrimitive("Custom")),
            sent.map { it.getValue("props").jsonObject["\$screen_name"] },
        )
    }

    @Test fun screenSetWhileOptedOutIsUsedAfterOptIn() {
        val client = start()
        client.optOut()
        client.screen("Shop")
        client.optIn()
        client.track("a")
        assertEquals(JsonPrimitive("Shop"), reports(client).single()["\$screen_name"])
    }

    @Test fun groupSetIsReserved() {
        val client = start()
        client.track("\$group_set")
        client.track("after")
        assertEquals(1, reports(client).size)
        assertTrue(warnings.single().contains("\$group_set"))
    }

    @Test fun groupsFollowAccountsAcrossRestartAndReset() {
        val company = JsonObject(mapOf("company" to JsonPrimitive("acme")))
        val plan = JsonObject(mapOf("plan" to JsonPrimitive("pro")))
        val client = start()
        client.track("before")
        client.group("company", "acme", plan)
        client.group("team", "t1")
        client.track("both")
        client.group("team", null)
        client.recordAppStart(123.0, "cold")
        client.close().join()
        val sent = events()
        assertEquals(JsonPrimitive("\$group_set"), sent[1]["event"])
        val props = sent.map { it.getValue("props").jsonObject }
        assertEquals(null, props[0]["\$groups"])
        assertEquals(company, props[1]["\$groups"])
        assertEquals(plan, props[1]["\$set"])
        assertEquals(JsonPrimitive("company"), props[1]["\$group_type"])
        assertEquals(JsonPrimitive("acme"), props[1]["\$group_id"])
        assertEquals(JsonObject(company + ("team" to JsonPrimitive("t1"))), props[2]["\$groups"])
        assertEquals(null, props[3]["\$groups"])
        val next = start()
        next.optOut()
        next.group("company", "ignored", plan)
        next.optIn()
        next.track("after")
        next.captureError(Exception("broken"))
        next.reset()
        next.track("reset")
        assertEquals(listOf(company, company, null), reports(next).map { it["\$groups"] })
    }

    @Test fun groupLimitsLeaveAccountsUnchanged() {
        val client = start()
        val id = "😀".repeat(255)
        val groups = (1..5).associate { "a_$it" to JsonPrimitive(id) }
        groups.keys.forEach { client.group(it, id) }
        val props = JsonObject(emptyMap())
        for (type in listOf("", "A", "a".repeat(41), "six")) client.group(type, "bad", props)
        client.group("a_1", "", props)
        client.group("a_1", id + "x", props)
        client.group("a_1", "bad", JsonObject(mapOf("x" to JsonPrimitive("x".repeat(8192)))))
        client.group("a_1", "bad", JsonObject(mapOf("x" to JsonPrimitive("x".repeat(8190)))))
        client.track("after")
        assertEquals(JsonObject(groups), reports(client).single()["\$groups"])
        assertEquals(8, warnings.size)
    }

    @Test fun groupsCountTowardPropertyLimit() {
        val client = start()
        val props = JsonObject((1..250).associate { "key$it" to JsonPrimitive(it) })
        client.track("first")
        client.track("at limit", props)
        client.group("company", "acme")
        client.track("over limit", props)
        val sent = reports(client)
        assertEquals(2, sent.size)
        assertEquals(255, sent.last().size)
        assertTrue(warnings.single().contains("255 properties"))
    }

    @Test fun screenCountsTowardPropertyLimit() {
        val client = start()
        val props = JsonObject((1..250).associate { "key$it" to JsonPrimitive(it) })
        client.track("first")
        client.track("at limit", props)
        client.screen("Shop")
        client.track("over limit", props)
        val sent = reports(client)
        assertEquals(2, sent.size)
        assertEquals(255, sent.last().size)
        assertTrue(warnings.single().contains("255 properties"))
    }

    @Test fun markSkipsEventRefusedForPropertyCount() {
        val client = start()
        client.track("too many", JsonObject((1..255).associate { "key$it" to JsonPrimitive(it) }))
        // Five automatic properties make the session mark the 256th property.
        client.track("one over", JsonObject((1..250).associate { "key$it" to JsonPrimitive(it) }))
        client.track("accepted")
        client.close().join()
        val sent = events()
        assertEquals(listOf(JsonPrimitive("accepted")), sent.map { it["event"] })
        assertEquals(JsonPrimitive(true), sent.single().getValue("props").jsonObject["\$session_start"])
        assertEquals(2, warnings.count { it.contains("255 properties") })
    }

    @Test fun sessionStartAfterRefusalResetIdleAndRestart() {
        var clock = 0L
        val client = Duckpanel(sessionClock = { clock }).init("a&b", options().copy(beforeSend = { null }))
        client.track("")
        client.captureError(Exception("refused"))
        client.optOut()
        client.track("opted-out")
        client.optIn()
        client.track("first")
        client.track("second")
        client.reset()
        client.track("reset")
        clock += 1800001
        client.track("idle")
        val marked = JsonPrimitive(true)
        assertEquals(listOf(marked, null, marked, marked), reports(client).map { it["\$session_start"] })
        val next = start()
        next.track("restart")
        assertEquals(marked, reports(next).single()["\$session_start"])
    }

    @Test fun sessionStartOnAppStartButNotFrameSummary() {
        val client = Duckpanel(monotonicClock = { now }).init("a&b", options())
        client.recordFrame(12.0)
        client.hasOptedOut().join()
        now += 60000
        client.checkDue()
        client.recordAppStart(123.0, "cold")
        client.track("after")
        assertEquals(listOf(null, JsonPrimitive(true), null), reports(client).map { it["\$session_start"] })
    }

    @Test fun sessionStartSkipsRecoveredReport() {
        dir.resolve("run.json").toFile().writeText("""{"v":1,"pid":1,"start":1,"debugger":false}""")
        val platform =
            object : Platform {
                override val pid = 2

                override fun nativeCrash(previousPid: Int) = null

                override fun exitRecord(
                    previousPid: Int,
                    previousStart: Long,
                ) = ExitRecord("anr", "ANR", "blocked", 123)

                override fun finished(previousPid: Int) = Unit

                override fun crashContext(json: String) = Unit
            }
        val client = Duckpanel().init("a&b", options(), emptyMap(), "production", platform)
        client.track("first")
        assertEquals(null, reports(client).single()["\$session_start"])
        assertEquals(JsonPrimitive(true), events().single().getValue("props").jsonObject["\$session_start"])
    }

    @Test fun optedOutTrackIgnoresReservedPropertiesSilently() {
        val client = start()
        client.optOut().join()
        client.track("ignored", JsonObject(mapOf("\$session_start" to JsonPrimitive(true)))).join()
        client.optIn().join()
        client.close().join()
        assertTrue(bodies.isEmpty())
        assertTrue(warnings.isEmpty(), warnings.toString())
    }

    @Test fun sessionStartAndOtherReservedPropertiesCannotBeSupplied() {
        val names =
            listOf("session_start", "groups", "referrer_host", "utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content")
        val reserved = names.associate { "\$$it" to JsonPrimitive(false) }
        val client = start()
        client.register(JsonObject(reserved + ("saved" to JsonPrimitive(true))))
        client.track("first", JsonObject(reserved + ("caller" to JsonPrimitive(true))))
        client.track("second")
        val (first, second) = reports(client)
        assertEquals(JsonPrimitive(true), first["\$session_start"])
        assertEquals(JsonPrimitive(true), first["caller"])
        assertEquals(JsonPrimitive(true), second["saved"])
        assertTrue((reserved.keys - "\$session_start").none { it in first })
        assertTrue(reserved.keys.none { it in second })
        assertEquals(2 * names.size, warnings.size)
    }

    @Test fun sessionStartIgnoresSavedOverridesAndWaitsForCurrentSession() {
        val queue = DeliveryQueue()
        queue.registered = JsonObject(mapOf("\$groups" to JsonPrimitive(false), "\$session_start" to JsonPrimitive(false)))
        Storage("a&b", options()).save(queue)
        val client = start()
        client.track("custom", JsonObject(mapOf("\$session_id" to JsonPrimitive("other"))))
        client.captureError(Exception("first"))
        val (custom, error) = reports(client)
        assertTrue("\$session_start" !in custom)
        assertEquals(JsonPrimitive(true), error["\$session_start"])
        assertTrue("\$groups" !in custom && "\$groups" !in error)
        assertTrue(warnings.isEmpty())
    }

    @Test fun sessionIdleBoundary() {
        val session = Session()
        assertEquals(session.at(0), session.at(1800000))
        assertTrue(session.at(1800000) != session.at(3600001))
    }

    @Test fun defaultOutWipesSavedWorkButKeepsIdentity() {
        respond = { 503 }
        val client = start()
        client.track("discard")
        client.close().get(5, SECONDS)
        val original = events().single()
        respond = { 202 }
        val next = start(options().copy(optOutByDefault = true))
        assertTrue(next.hasOptedOut().get(5, SECONDS))
        next.optIn()
        next.register(Json.parseToJsonElement("{\"tier\":1,\"\$platform\":\"fake\"}").jsonObject)
        next.track("keep", Json.parseToJsonElement("{\"tier\":2,\"\$session_id\":\"custom\"}").jsonObject)
        next.close().get(5, SECONDS)
        val kept = events().single()
        assertEquals(original["distinct_id"], kept["distinct_id"])
        val props = kept.getValue("props").jsonObject
        assertEquals("2", props["tier"].toString())
        assertEquals("custom", props.getValue("\$session_id").jsonPrimitive.content)
        assertEquals(props["\$os"], props["\$platform"])
        assertTrue(bodies.isEmpty())
    }

    @Test fun identifyAppearsInErrorTrail() {
        val client = start()
        client.identify("user")
        client.captureError(Exception("failure"))
        client.close().join()
        val trail =
            events()
                .last()
                .getValue("props")
                .jsonObject
                .getValue("\$trail")
                .jsonArray
        assertEquals(
            "\$identify",
            trail
                .single()
                .jsonObject
                .getValue("message")
                .jsonPrimitive.content,
        )
    }

    @Test fun capturesKeepBothApplicationSitesAndRecordPriorReports() {
        val client = start()

        fun first() = Exception("first")

        fun second() = Exception("second")
        val failures = listOf(first(), second())
        for (failure in failures) {
            client.captureError(failure)
            client.captureFatal(failure)
        }
        client.close().join()
        val sent = events()
        assertEquals(4, sent.size)
        sent.forEachIndexed { index, event ->
            val props = event.getValue("props").jsonObject
            val top =
                props
                    .getValue("\$frames")
                    .jsonArray
                    .first()
                    .jsonObject
            val site = failures[index / 2].stackTrace.first()
            assertEquals(site.className + "." + site.methodName, top.getValue("function").jsonPrimitive.content)
            assertEquals(index, props.getValue("\$trail").jsonArray.size)
            assertEquals((index % 2 == 1).toString(), props["\$fatal"].toString())
        }
    }

    @Test fun manualReportIsSavedBeforeReturn() {
        val opts = options().copy(environment = "development", release = "1+2", appVersion = "1")
        val client = start(opts)
        client.track("open")
        val context = Json.parseToJsonElement("{\"value\":1}").jsonObject
        client.captureError(IllegalStateException("broken"), context)
        assertEquals(2, Storage("a&b", opts).read().events.size)
        client.reset()
        client.captureError(Exception("next"))
        client.close().join()
        val sent = events()
        assertEquals("\$error", sent[1].getValue("event").jsonPrimitive.content)
        val props = sent[1].getValue("props").jsonObject
        assertEquals(context, props["\$context"])
        assertEquals(
            "open",
            props
                .getValue("\$trail")
                .jsonArray
                .single()
                .jsonObject
                .getValue("message")
                .jsonPrimitive.content,
        )
        assertEquals("development", props.getValue("\$environment").jsonPrimitive.content)
        assertEquals("1+2", props.getValue("\$release").jsonPrimitive.content)
        assertEquals("1", props.getValue("\$app_version").jsonPrimitive.content)
        assertEquals("true", props["\$handled"].toString())
        assertEquals("false", props["\$fatal"].toString())
        assertEquals(
            "[]",
            sent
                .last()
                .getValue("props")
                .jsonObject["\$trail"]
                .toString(),
        )
    }

    @Test fun reportBudget() {
        val client = start()
        client.register(
            JsonObject(
                (1..9).associate {
                    "large$it" to
                        JsonPrimitive("x".repeat(8000))
                },
            ),
        )
        val error = Exception("界".repeat(3000))
        error.stackTrace = Array(120) { StackTraceElement("App", "run", "界".repeat(500), it) }
        client.captureError(error)
        client.close().join()
        val props = events().single().getValue("props").jsonObject
        assertTrue(props.toString().encodeToByteArray().size <= 65536)
        assertTrue("large1" !in props)
        assertEquals("界".repeat(2730), props.getValue("\$error_message").jsonPrimitive.content)
        val frames = props.getValue("\$frames").jsonArray
        assertTrue(frames.size in 1..99)
        assertEquals(
            "界".repeat(341),
            frames
                .first()
                .jsonObject
                .getValue("file")
                .jsonPrimitive.content,
        )
    }

    @Test fun editedReportsShareSlidingWindow() {
        var calls = 0
        val errors =
            ErrorReports(
                options().copy(beforeSend = {
                    if (++calls ==
                        1
                    ) {
                        null
                    } else {
                        JsonObject(
                            it + ("\$error_message" to JsonPrimitive("edited")),
                        )
                    }
                }),
            )

        fun report(time: Long) = errors.capture(Exception("$time").apply { stackTrace = emptyArray() }, null, time)
        assertEquals(null, report(0))
        repeat(5) { assertTrue(report(it.toLong()) != null) }
        assertEquals(null, report(59998))
        assertEquals(null, report(59999))
        assertEquals("2", report(60000)?.get("\$repeats").toString())
        assertEquals(null, report(60000))
    }

    @Test fun consentClearsTrailAndManualCaptureIsIndependent() {
        val client = start(options().copy(captureErrors = false))
        client.track("discard")
        client.optOut()
        client.optIn()
        client.captureError(Exception("first"))
        client.track("keep")
        client.optIn()
        client.captureError(null)
        client.captureError(Exception("second"))
        client.close().join()
        val sent = events()
        assertEquals(listOf("\$error", "keep", "\$error"), sent.map { it.getValue("event").jsonPrimitive.content })
        for (event in listOf(sent.first(), sent.last())) {
            assertEquals("[]", event.getValue("props").jsonObject["\$trail"].toString())
        }
        assertTrue(warnings.single().startsWith("duckpanel: missing throwable"))
    }

    @Test fun editedListsCanBeMissingOrMalformed() {
        val client =
            start(
                options().copy(beforeSend = {
                    JsonObject((it - "\$frames") + ("\$trail" to JsonPrimitive(false)))
                }),
            )
        client.captureError(Exception("edited"))
        client.close().join()
        assertTrue(warnings.isEmpty())
        val props = events().single().getValue("props").jsonObject
        assertEquals("[]", props["\$frames"].toString())
        assertEquals("[]", props["\$trail"].toString())
    }

    @Test fun oversizedHookFieldsAreOmitted() {
        val client =
            start(
                options().copy(beforeSend = {
                    JsonObject(it + ("extra" to JsonPrimitive("x".repeat(66000))))
                }),
            )
        client.captureError(Exception("edited"))
        client.close().join()
        assertTrue(warnings.none { it.contains("invalid input") })
        val props = events().single().getValue("props").jsonObject
        assertTrue("extra" !in props)
        assertEquals("edited", props.getValue("\$error_message").jsonPrimitive.content)
    }

    @Test fun nonFiniteContextNeverReachesWire() {
        val client = start()
        val nested = JsonObject(mapOf("value" to JsonPrimitive(Double.NaN)))
        client.captureError(Exception("safe"), JsonObject(mapOf("nested" to nested)))
        client.close().join()
        val body = GZIPInputStream(take().inputStream()).reader().readText()
        assertTrue("NaN" !in body)
        assertTrue("safe" in body)
        assertTrue(warnings.single().startsWith("duckpanel: "))
    }

    @Test fun fullLimiterEvictsLeastRecentlySeenAfterExpiredKeys() {
        val errors = ErrorReports(options())

        fun report(
            key: Int,
            time: Long,
        ) = errors.capture(Exception("$key").apply { stackTrace = emptyArray() }, null, time)
        for (key in 0 until 1000) repeat(5) { assertTrue(report(key, 0) != null) }
        assertEquals(null, report(0, 1))
        assertTrue(report(1000, 2) != null)
        assertEquals(null, report(0, 3))
        assertTrue(report(1, 4) != null)
        assertEquals(1000, errors.trackedKeys)
        assertTrue(report(1001, 60000) != null)
        assertEquals(3, errors.trackedKeys)
    }

    @Test fun journalRecoversTrackAfterTornTailAndFailedSnapshot() {
        val storage = Storage("a&b", options())
        val queue = DeliveryQueue()
        storage.save(queue)
        for (name in listOf("first", "café")) {
            storage.append(queue, wireEvent(name, 0L, queue.distinct, JsonObject(emptyMap())))
        }
        dir.resolve("events.jsonl").toFile().appendText("3\t{")
        // Block snapshot creation while leaving the existing journal writable.
        assertTrue(dir.toFile().setWritable(false))
        try {
            val client = start()
            client.track("later")
            client.close().get(10, SECONDS)
            assertTrue(warnings.any { it.contains("unable to save state") })
        } finally {
            check(dir.toFile().setWritable(true))
        }
        val restored = Storage("a&b", options()).read()
        assertEquals(listOf("first", "café", "later"), restored.events.map { it.getValue("event").jsonPrimitive.content })
    }

    @Test fun journalCutsDigitsBeforeSnapshot() {
        val journal = dir.resolve("events.jsonl").toFile()
        journal.writeText("12")
        val storage = Storage("a&b", options())
        val queue = storage.read()
        assertEquals(0L, journal.length())
        storage.save(queue)
        assertTrue(!journal.exists() || journal.length() == 0L)
    }

    @Test fun journalStopsAppendingAfterFailedCut() {
        val journal = dir.resolve("events.jsonl").toFile()
        journal.writeText("12")
        val storage = Storage("a&b", options())
        assertTrue(journal.setWritable(false))
        val queue =
            try {
                storage.read()
            } finally {
                check(journal.setWritable(true))
            }
        repeat(2) { storage.append(queue, wireEvent("later", 0L, queue.distinct, JsonObject(emptyMap()))) }
        assertEquals("12", journal.readText())
        assertTrue(warnings.single().contains("journal"))
    }

    @Test fun journalSurvivesTornTailAndSnapshotOverlap() {
        val storage = Storage("a&b", options())
        val queue = DeliveryQueue()
        storage.save(queue)
        val event = wireEvent("pending", 0L, queue.distinct, JsonObject(emptyMap()))
        storage.append(queue, event)
        val journal = dir.resolve("events.jsonl").toFile()
        val line = journal.readText()
        assertTrue(line.endsWith("\n"))
        journal.appendText("{")
        val recovered = storage.read()
        assertEquals(event, recovered.events.single())
        storage.save(recovered)
        assertTrue(!journal.exists() || journal.length() == 0L)
        journal.writeText(line)
        assertEquals(event, storage.read().events.single())
    }

    @Test fun foregroundRefreshesIdleTimeAndCloseReleasesObserver() {
        var now = 0L
        val client = Duckpanel(sessionClock = { now }).init("a&b", options())
        val removed = CountDownLatch(1)
        client.onClosed { removed.countDown() }
        client.track("first")
        now = 1800000L
        client.foreground()
        client.hasOptedOut().join()
        now++
        client.track("second")
        client.background()
        val sent = events()
        assertEquals(2, sent.size)
        assertEquals(1, sent.map { it.getValue("props").jsonObject.getValue("\$session_id") }.distinct().size)
        client.close().join()
        assertTrue(removed.await(1, SECONDS))
    }
}
