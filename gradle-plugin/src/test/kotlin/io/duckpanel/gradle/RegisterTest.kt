package io.duckpanel.gradle

import com.sun.net.httpserver.HttpServer
import groovy.json.JsonSlurper
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.system.measureTimeMillis
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RegisterTest {
    private val token = "fixture-secret-172"
    private val calls = CopyOnWriteArrayList<String>()
    private val messages = mutableListOf<String>()
    private val warnings = mutableListOf<String>()
    private val commands = mutableListOf<String>()

    @Volatile private var tracked = true

    @Volatile private var status = 201
    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { x ->
                val body = x.requestBody.readBytes()
                calls.add("${x.requestMethod} ${x.requestURI}")
                if (status == 0) return@createContext
                x.use {
                    check(x.requestHeaders.getFirst("Authorization") == "Bearer $token")
                    check(x.requestHeaders.getFirst("Content-Type") == "application/json")
                    check(x.requestHeaders.getFirst("Content-Length") == body.size.toString())
                    val expected = mapOf("branch" to "main", "commit" to "a".repeat(40), "repository" to "https://github.com/acme/app")
                    check(JsonSlurper().parse(body) == if (tracked) expected else mapOf("branch" to "main"))
                    if (status == 302) x.responseHeaders.add("Location", "/target")
                    x.sendResponseHeaders(status, -1)
                }
            }
            start()
        }
    private val url = "http://127.0.0.1:${server.address.port}/base/"

    @AfterTest fun close() = server.stop(0)

    private fun register(
        names: List<String> = listOf("app/$token"),
        address: String = url,
        key: String? = token,
        limit: Long = 10000,
    ) {
        fun git(command: String): String? {
            commands.add(command)
            return when (command) {
                "rev-parse HEAD:./" -> if (tracked) "b".repeat(40) else null
                "rev-parse HEAD" -> "A".repeat(40)
                "branch --show-current" -> null
                "config --get remote.origin.url" -> "git@github.com:acme/app.git"
                else -> error(command)
            }
        }
        registerRelease(names, address, key, ::git, mapOf("CI_COMMIT_BRANCH" to "main"), messages::add, warnings::add, limit)
    }

    @Test fun skips() {
        for (key in listOf(null, " ")) {
            register(key = key)
            assertEquals("duckpanel: no DUCKPANEL_UPLOAD_TOKEN, release not registered", messages.single())
            messages.clear()
        }
        assertTrue(commands.isEmpty())
        register(emptyList())
        assertEquals("duckpanel: no version name, release not registered", messages.single())
        assertTrue(warnings.isEmpty())
        register(address = "$url?query")
        assertEquals(1, warnings.size)
        register(listOf("🚀".repeat(201)))
        assertEquals(2, warnings.size)
        assertTrue(calls.isEmpty())
    }

    @Test fun untrackedProject() {
        tracked = false
        register()
        assertEquals(listOf("rev-parse HEAD:./"), commands)
        assertEquals("duckpanel: release app/[redacted] registered", messages.single())
    }

    @Test fun distinctNames() {
        register(listOf("a+b", "a+b", "app/$token"))
        assertEquals(listOf("PUT /base/v1/releases/a%2Bb", "PUT /base/v1/releases/app%2F$token"), calls)
        assertEquals(listOf("duckpanel: release a+b registered", "duckpanel: release app/[redacted] registered"), messages)
        status = 200
        register()
        assertEquals(3, messages.size)
        assertTrue(warnings.isEmpty())
    }

    @Test fun noRetriesOrRedirects() {
        for (code in listOf(401, 429, 500, 302)) {
            status = code
            register()
            assertEquals("PUT /base/v1/releases/app%2F$token", calls.single())
            assertEquals("duckpanel: release app/[redacted] not registered (HTTP $code)", warnings.single())
            calls.clear()
            warnings.clear()
        }
        assertTrue(messages.isEmpty())
    }

    @Test fun refused() {
        server.stop(0)
        register()
        assertContains(warnings.single(), "app/[redacted]")
    }

    @Test fun stalled() {
        status = 0
        val elapsed = measureTimeMillis { register(limit = 300) }
        assertTrue(elapsed in 250..1500, "$elapsed ms")
        assertEquals(1, calls.size)
        assertEquals(1, warnings.size)
    }
}
