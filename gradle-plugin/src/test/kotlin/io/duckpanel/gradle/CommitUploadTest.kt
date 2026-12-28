package io.duckpanel.gradle

import com.sun.net.httpserver.HttpServer
import groovy.json.JsonSlurper
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.GZIPInputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CommitUploadTest {
    @TempDir lateinit var repo: File
    private val token = "fixture-secret"
    private val calls = CopyOnWriteArrayList<String>()
    private val bodies = CopyOnWriteArrayList<Map<*, *>>()
    private val output = mutableListOf<String>()
    private val warnings = mutableListOf<String>()
    private var get = "01-none"
    private var put = "02-new"
    private var env = emptyMap<String, String>()
    private var tracked = true
    private var missingHead = false
    private var head: String? = null
    private var names = listOf("app")
    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { x ->
                check(x.requestHeaders.getFirst("Authorization") == "Bearer $token")
                val answer =
                    if (x.requestMethod == "GET") {
                        calls.add(x.requestURI.toString())
                        get
                    } else {
                        check(x.requestMethod == "PUT")
                        val gzip = x.requestHeaders.getFirst("Content-Encoding") == "gzip"
                        val stream = if (gzip) GZIPInputStream(x.requestBody) else x.requestBody
                        bodies.add(JsonSlurper().parse(stream.readBytes()) as Map<*, *>)
                        calls.add(if (gzip) "gzip" else "plain")
                        if (gzip) put else "02-new"
                    }
                if (answer == "timeout") return@createContext
                x.use {
                    val reply =
                        if ('-' in answer && answer.first().isDigit()) {
                            CommitUploadTest::class.java.getResource("/release-commits/$answer.answer.json")!!.readText()
                        } else {
                            "HTTP/1.1 $answer"
                        }
                    val bytes = reply.substringAfter('\n', "{}").toByteArray()
                    x.sendResponseHeaders(reply.split(' ')[1].substringBefore('\n').toInt(), bytes.size.toLong())
                    x.responseBody.write(bytes)
                }
            }
            start()
        }

    @AfterTest fun close() = server.stop(0)

    private val query = "/v1/release-commits?branch=dev%2Fa%20b"

    private fun register() {
        val id = head ?: repo.initRepo()
        registerRelease(
            names,
            "http://127.0.0.1:${server.address.port}",
            token,
            {
                if (!tracked || (missingHead && it == "rev-parse HEAD")) {
                    null
                } else if (it.startsWith("rev-parse")) {
                    id
                } else {
                    null
                }
            },
            env + ("CI_COMMIT_BRANCH" to "dev/a b"),
            output::add,
            warnings::add,
            folder = repo,
            commitLimit = if ("timeout" in listOf(get, put)) 1000 else 5000,
        )
        assertEquals(names.map { "duckpanel: release $it registered" }, output)
        assertTrue((output + warnings).none { token in it || "test@example.invalid" in it })
    }

    private fun plain(
        reason: String? = null,
        attempted: Boolean = false,
        lookup: Boolean = true,
    ) {
        register()
        assertEquals(listOfNotNull(if (lookup) query else null, if (attempted) "gzip" else null, "plain"), calls)
        assertTrue(bodies.last().keys.none { it == "commits" || it == "commits_partial" })
        assertEquals(listOfNotNull(reason?.let { "duckpanel: commit list not sent ($it)" }), warnings)
    }

    private fun uploadedCommit(): Map<*, *> {
        head = repo.git("rev-parse", "--verify", "HEAD")
        register()
        assertEquals(listOf(query, "gzip"), calls)
        assertTrue(warnings.isEmpty())
        return (bodies.single()["commits"] as List<*>).single() as Map<*, *>
    }

    @Test fun trailingCrlf() {
        repo.initRepo()
        val message = "subject\r\n\r\nbody"
        repo.git("commit", "--allow-empty", "--cleanup=verbatim", "-m", "$message\r\n\r\n")
        assertEquals(message, uploadedCommit()["message"])
    }

    @Test fun logConfiguration() {
        repo.initRepo()
        repo.git("config", "--local", "log.showSignature", "true")
        repo.git("config", "--local", "i18n.logOutputEncoding", "ISO-8859-1")
        repo.git("commit", "--allow-empty", "-m", "café")
        assertEquals("café", uploadedCommit()["message"])
    }

    @Test fun fileNamedHead() {
        repo.initRepo()
        repo.resolve("HEAD").writeText("content")
        repo.git("add", "--", "HEAD")
        repo.git("commit", "-m", "add HEAD")
        assertEquals(listOf("HEAD"), uploadedCommit()["files"])
    }

    @Test fun realFileNames() {
        repo.initRepo()
        val files = listOf("a\"b", "c\\d", "e\tf", "g東京")
        files.forEach { repo.resolve(it).writeText("content") }
        repo.git("add", ".")
        repo.git("commit", "-m", "add files")
        assertEquals(files, uploadedCommit()["files"])
    }

    @Test fun success() {
        head = repo.initRepo()
        for (answer in listOf("02-new", "05-known", "09-resolved", "14-pending", "07-broken", "08-kept")) {
            put = answer
            calls.clear()
            output.clear()
            register()
            assertEquals(listOf(query, "gzip"), calls)
            assertTrue(warnings.isEmpty())
            val body = bodies.last()
            assertEquals(setOf<Any?>("commit", "branch", "commits", "commits_partial"), body.keys.toSet())
            assertEquals(true, body["commits_partial"])
            val item = (body["commits"] as List<*>).single() as Map<*, *>
            assertEquals(setOf<Any?>("id", "author", "message", "time", "files"), item.keys.toSet())
            assertEquals(head, item["id"])
            assertTrue(item["files"] is List<*>)
            assertEquals(setOf<Any?>("name", "email"), (item["author"] as Map<*, *>).keys.toSet())
        }
    }

    @Test fun get401() {
        get = "10-unauthorized"
        plain("HTTP 401")
    }

    @Test fun get429() {
        get = "11-rate"
        plain("HTTP 429")
    }

    @Test fun get500() {
        get = "500"
        plain("HTTP 500")
    }

    @Test fun getTimeout() {
        get = "timeout"
        plain("no answer")
    }

    @Test fun invalidAnswer() {
        get = "200"
        plain("no answer")
    }

    @Test fun put400() {
        put = "13-old-server"
        plain("HTTP 400", attempted = true)
    }

    @Test fun put413() {
        put = "12-oversize"
        plain("HTTP 413", attempted = true)
    }

    @Test fun put415() {
        put = "15-encoding"
        plain("HTTP 415", attempted = true)
    }

    @Test fun put429() {
        put = "429"
        plain("HTTP 429", attempted = true)
    }

    @Test fun put500() {
        put = "500"
        plain("HTTP 500", attempted = true)
    }

    @Test fun putTimeout() {
        put = "timeout"
        plain("no answer", attempted = true)
    }

    @Test fun gitError() {
        repo.initRepo()
        repo.git("commit", "--allow-empty", "-m", "bad\u001fmessage")
        head = repo.git("rev-parse", "HEAD")
        plain("git")
    }

    @Test fun tooLarge() {
        repo.initRepo()
        val random = kotlin.random.Random(42)
        repeat(2600) {
            repo.resolve(random.nextBytes(140).toHexString().take(220)).createNewFile()
        }
        repo.git("add", ".")
        repo.git("commit", "-m", "files")
        head = repo.git("rev-parse", "HEAD")
        plain("too large")
    }

    @Test fun sameHead() {
        head = repo.initRepo()
        get = "200 OK\n{\"commits\":[\"$head\"]}"
        plain()
    }

    @Test fun ciCommitWithoutHead() {
        missingHead = true
        env = mapOf("GITHUB_SHA" to "a".repeat(40))
        plain(lookup = false)
    }

    @Test fun disabled() {
        env = mapOf("DUCKPANEL_UPLOAD_COMMITS" to "FaLsE")
        plain(lookup = false)
    }

    @Test fun missingGit() {
        tracked = false
        plain(lookup = false)
    }

    @Test fun outsideRepository() {
        head = ""
        tracked = runCatching { repo.git("rev-parse", "HEAD:./") }.isSuccess
        plain(lookup = false)
    }

    @Test fun untrackedFolder() {
        repo.initRepo()
        repo = repo.resolve("empty").apply { mkdir() }
        head = repo.git("rev-parse", "HEAD")
        tracked = runCatching { repo.git("rev-parse", "HEAD:./") }.isSuccess
        plain(lookup = false)
    }

    @Test fun sharedFailure() {
        names = listOf("a", "b")
        get = "500"
        register()
        assertEquals(listOf(query, "plain", "plain"), calls)
        assertEquals(listOf("duckpanel: commit list not sent (HTTP 500)"), warnings)
    }

    @Test fun invalidIdsAreSkipped() {
        val base = repo.initRepo()
        repo.git("commit", "--allow-empty", "-m", "next")
        val short = repo.git("rev-parse", "HEAD").take(6)
        val long = "a".repeat(65)
        repo.git("tag", long)
        repo.git("tag", "abcdefg")
        get =
            """200 OK
            |{"commits":["$short","$long","abcdefg","$base"]}
            """.trimMargin()
        assertEquals("next", uploadedCommit()["message"])
        assertEquals(false, bodies.single()["commits_partial"])
    }

    @Test fun onlyFirstTwentyIds() {
        val base = repo.initRepo()
        repo.git("commit", "--allow-empty", "-m", "next")
        val ids = List(20) { "0000000000000000000000000000000000000000" } + base
        get =
            """200 OK
            |{"commits":${groovy.json.JsonOutput.toJson(ids)}}
            """.trimMargin()
        assertEquals("next", uploadedCommit()["message"])
        assertEquals(true, bodies.single()["commits_partial"])
    }

    @Test fun knownBase() {
        val base = repo.initRepo()
        repo.git("commit", "--allow-empty", "-m", "next")
        head = repo.git("rev-parse", "HEAD")
        get =
            """200 OK
            |{"commits":["invalid","$base"]}
            """.trimMargin()
        register()
        assertEquals(listOf(query, "gzip"), calls)
        assertEquals(false, bodies.single()["commits_partial"])
        assertTrue(warnings.isEmpty())
    }

    @Test fun severalNames() {
        names = listOf("a", "b")
        put = "415"
        register()
        assertEquals(listOf(query, "gzip", "plain", "gzip", "plain"), calls)
        assertEquals(List(2) { "duckpanel: commit list not sent (HTTP 415)" }, warnings)
    }
}
