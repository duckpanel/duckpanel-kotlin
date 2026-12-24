package io.duckpanel.gradle

import com.sun.net.httpserver.HttpServer
import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class UploadTest {
    @TempDir lateinit var dir: File
    private val token = "fixture-secret-171"
    private val elf =
        ByteBuffer
            .allocate(272)
            .order(ByteOrder.LITTLE_ENDIAN)
            .apply {
                put("\u007fELF\u0002\u0001\u0001".toByteArray())
                putLong(40, 64)
                putShort(58, 64)
                putShort(60, 3)
                putShort(62, 1)
                putInt(132, 3)
                putLong(152, 256)
                putLong(160, 16)
                putInt(192, 1)
                putInt(196, 2)
                position(257)
                put(".symtab".toByteArray())
            }.array()
    private val hash = MessageDigest.getInstance("SHA-256").digest(elf).toHexString()
    private val calls = mutableListOf<String>()
    private var state: String? = null
    private var worker = true
    private var count = 0
    private val bodies = mutableMapOf<String, ByteArray>()
    private val fixtures = mapOf("arm64-v8a" to elf, "x86_64" to elf.clone().apply { this[18] = 62 })
    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { x ->
                x.use {
                    calls.add("${x.requestMethod} ${x.requestURI}")

                    fun reply(
                        code: Int,
                        json: String,
                    ) {
                        x.sendResponseHeaders(code, json.length.toLong())
                        x.responseBody.write(json.toByteArray())
                    }
                    when {
                        x.requestHeaders.getFirst("Authorization") != "Bearer $token" -> reply(401, """{"error":"upload token required"}""")
                        ++count > 30 -> {
                            x.responseHeaders.add("Retry-After", "1")
                            reply(429, """{"error":"too many symbol uploads"}""")
                        }
                        x.requestMethod == "GET" && state == null -> reply(404, """{"error":"unknown fingerprint"}""")
                        x.requestMethod == "GET" -> reply(200, """{"state":"$state"}""")
                        !worker -> reply(503, """{"error":"symbol conversion is not set up on this server"}""")
                        else -> {
                            check(x.requestHeaders.getFirst("Content-Encoding") == "gzip")
                            val body = GZIPInputStream(x.requestBody).readBytes()
                            bodies[calls.last()] = body
                            reply(if (state == null) 202 else 200, """{"state":"queued"}""")
                        }
                    }
                }
            }
            start()
        }
    private val url = "http://127.0.0.1:${server.address.port}"
    private val messages = mutableListOf<String>()
    private val warnings = mutableListOf<String>()

    private fun runUpload(key: String? = token) {
        upload(dir, url, key, messages::add, warnings::add) {
            assertEquals(1000L, it)
            count = 0
        }
        assertFalse(token in (messages + warnings).joinToString())
    }

    @AfterTest fun close() = server.stop(0)

    @Test fun streams() {
        dir.resolve("lib.so").writeBytes(elf)
        runUpload()
        assertEquals(listOf("GET /v1/symbols/check?fingerprint=$hash", "PUT /v1/symbols?name=lib.so&fingerprint=$hash"), calls)
        assertContentEquals(elf, bodies.values.single())
        state = "too_large"
        runUpload()
        assertEquals(3, calls.size)
        assertContains(warnings.single(), "too_large")
    }

    private fun writeFixtures(root: File) {
        for ((abi, bytes) in fixtures) {
            val file = root.resolve("$abi/libfixture.so")
            file.parentFile.mkdirs()
            file.writeBytes(bytes)
        }
    }

    private fun assertBothUploads() {
        assertEquals(2, calls.count { it.startsWith("PUT ") })
        for (bytes in fixtures.values) {
            val fingerprint = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
            assertContentEquals(bytes, bodies["PUT /v1/symbols?name=libfixture.so&fingerprint=$fingerprint"])
        }
    }

    @Test fun uploadsEveryAbi() {
        writeFixtures(dir)
        runUpload()
        assertBothUploads()
    }

    @Test fun skips() {
        dir.resolve("a").writeText("text")
        dir.resolve("b").writeBytes(elf.clone().apply { this[192] = 0 })
        runUpload(null)
        assertEquals("duckpanel: no DUCKPANEL_UPLOAD_TOKEN, symbol files not uploaded", messages.single())
        runUpload()
        assertContains(messages.joinToString(), "stripped")
        assertContains(messages.joinToString(), "ELF")
        assertEquals(0, calls.size)
    }

    @Test fun stops() {
        listOf("a", "b").forEach { dir.resolve(it).writeBytes(elf) }
        runUpload("wrong")
        assertContains(warnings.single(), "upload token required")
        assertEquals(1, calls.size)
        warnings.clear()
        worker = false
        runUpload()
        assertContains(warnings.single(), "not set up")
        assertEquals(3, calls.size)
    }

    @Test fun retries() {
        count = 30
        dir.resolve("a").writeBytes(elf)
        runUpload()
        assertEquals(3, calls.size)
        assertContentEquals(elf, bodies.values.single())
    }

    @Test fun refused() {
        server.stop(0)
        dir.resolve("a").writeBytes(elf)
        runUpload()
        assertEquals(1, warnings.size)
    }

    @Test fun huge() {
        assumeTrue(runCatching { RandomAccessFile(dir.resolve("large"), "rw").use { it.setLength(2147483649L) } }.isSuccess)
        runUpload()
        assertContains(warnings.single(), "2 GiB")
        assertEquals(0, calls.size)
    }

    @Test fun android() {
        assumeTrue(System.getenv("ANDROID_HOME") != null, "ANDROID_HOME unset")
        dir.resolve("settings.gradle").writeText(
            """
            pluginManagement {
                repositories { google(); mavenCentral(); gradlePluginPortal() }
                resolutionStrategy.eachPlugin {
                    if (requested.id.id == 'com.android.application') useModule('com.android.tools.build:gradle:9.5.3')
                }
            }
            dependencyResolutionManagement { repositories { google(); mavenCentral() } }
            rootProject.name='fixture'
            """.trimIndent(),
        )
        // Load both plugins in the same classloader so the compile-only Android API is visible.
        val paths =
            GradleRunner
                .create()
                .withPluginClasspath()
                .pluginClasspath
                .joinToString { "'${it.invariantSeparatorsPath}'" }
        val build = dir.resolve("build.gradle")
        build.writeText(
            """
            buildscript { dependencies { classpath files($paths) } }
            plugins { id 'com.android.application' }
            apply plugin: 'io.duckpanel.android'
            android { namespace='io.duckpanel.fixture'; compileSdk=37 }
            """.trimIndent(),
        )
        writeFixtures(dir.resolve("src/main/jniLibs"))
        dir.resolve("src/main/AndroidManifest.xml").writeText("<manifest><application/></manifest>")

        fun assemble(
            variant: String,
            level: String,
            enabled: String = "true",
        ) = GradleRunner
            .create()
            .withTestKitDir(File(System.getProperty("fixtureHome")))
            .withProjectDir(dir)
            .withEnvironment(
                System.getenv() + mapOf("DUCKPANEL_UPLOAD_TOKEN" to token, "DUCKPANEL_URL" to url, "DUCKPANEL_UPLOAD_SYMBOLS" to enabled),
            ).withArguments("--offline", "--configuration-cache", level, "assemble$variant")
            .build()
            .also { assertFalse(token in it.output) }
        assertContains(assemble("Release", "--info").output, "Configuration cache entry stored")
        assertBothUploads()
        worker = false
        state = null
        val output = assemble("Release", "--debug").output
        assertContains(output, "Configuration cache entry reused")
        assertContains(output, "not set up")
        assertNull(assemble("Debug", "--info").task(":duckpanelUploadSymbolsDebug"))
        assertNull(assemble("Release", "--info", "false").task(":duckpanelUploadSymbolsRelease"))
        build.appendText("\nduckpanel { uploadSymbols = false }")
        assertNull(assemble("Release", "--info").task(":duckpanelUploadSymbolsRelease"))
    }
}
