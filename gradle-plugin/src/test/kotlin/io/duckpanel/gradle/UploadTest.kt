package io.duckpanel.gradle

import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.RandomAccessFile
import java.lang.ref.WeakReference
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyStore
import java.security.MessageDigest
import java.util.logging.Logger
import java.util.zip.GZIPInputStream
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlin.system.exitProcess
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
    private val id = "ab12".repeat(16)
    private val mappingText = "# compiler: R8\n# compiler_version: 9.5.29\n# pg_map_id: $id\nfixture.shop.Basket -> a.a:\n"
    private val mappingHash = MessageDigest.getInstance("SHA-256").digest(mappingText.toByteArray()).toHexString()
    private val mappingPut = "PUT /v1/symbols?name=mapping.txt&fingerprint=$mappingHash"
    private val userAgents = mutableListOf<String?>()
    private val calls = mutableListOf<String>()
    private var state: String? = null
    private var worker = true
    private var count = 0
    private val bodies = mutableMapOf<String, ByteArray>()
    private val fixtures = mapOf("arm64-v8a" to elf, "x86_64" to elf.clone().apply { this[18] = 62 })
    private val loopback = InetSocketAddress("127.0.0.1", 0)
    private val server = HttpServer.create(loopback, 0).apply { startFake() }

    private fun HttpServer.startFake() {
        createContext("/") { x ->
            x.use {
                userAgents.add(x.requestHeaders.getFirst("User-Agent"))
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
        upload(dir, null, url, key, messages::add, warnings::add) {
            assertEquals(1000L, it)
            count = 0
        }
        assertFalse(token in (messages + warnings).joinToString())
    }

    @AfterTest fun close() = server.stop(0)

    private fun mapping() = dir.resolve("mapping.txt").apply { writeText(mappingText) }

    @Test fun uploadsMapping() {
        val libs = dir.resolve("libs").apply { mkdir() }
        val file = mapping()
        val check = "GET /v1/symbols/check?fingerprint=$mappingHash"
        upload(libs, file, url, token, messages::add, warnings::add) {}
        assertEquals(listOf(check, mappingPut), calls)
        assertContentEquals(file.readBytes(), bodies[mappingPut])
        assertEquals(listOf("duckpanel: no native libraries", "duckpanel: mapping.txt uploaded"), messages)
        state = "queued"
        upload(libs, file, url, token, messages::add, warnings::add) {}
        assertEquals(listOf(check, mappingPut, check), calls)
        assertEquals("duckpanel: mapping.txt already there (queued)", messages.last())
    }

    @Test fun skipsInvalidMapping() {
        val file = mapping()
        val header = "# pg_map_id: $id"
        for (text in listOf("# compiler: R8", header.dropLast(1), "fixture.shop.Basket -> a.a:\n$header", "#\n".repeat(64) + header)) {
            file.writeText(text)
            upload(dir.resolve("libs"), file, url, token, messages::add, warnings::add) {}
            assertEquals("duckpanel: mapping.txt skipped (no pg_map_id)", messages.last())
        }
        assertEquals(0, calls.size)
    }

    @Test fun stopsBeforeMapping() {
        val libs = dir.resolve("libs").apply { mkdir() }
        libs.resolve("lib.so").writeBytes(elf)
        upload(libs, mapping(), url, "wrong", messages::add, warnings::add) {}
        assertEquals(listOf("GET /v1/symbols/check?fingerprint=$hash"), calls)
        assertContains(warnings.single(), "HTTP 401")
    }

    private fun childUpload(
        endpoint: String,
        vararg options: String,
    ): String {
        val config = dir.resolve("logging.properties")
        config.writeText(
            ".level=ALL\nhandlers=java.util.logging.ConsoleHandler\njava.util.logging.ConsoleHandler.level=ALL\n",
        )
        val libs = dir.resolve("libs")
        libs.mkdir()
        libs.resolve("lib.so").writeBytes(elf)
        val child =
            ProcessBuilder(
                System.getProperty("java.home") + "/bin/java",
                "-cp",
                System.getProperty("java.class.path"),
                "-Djava.util.logging.config.file=$config",
                "-Djdk.httpclient.HttpClient.log=all",
                *options,
                "io.duckpanel.gradle.UploadTestKt",
                libs.path,
                mapping().path,
                endpoint,
                token,
            ).redirectErrorStream(true).start()
        val output = child.inputStream.bufferedReader().readText()
        assertEquals(0, child.waitFor(), output)
        assertFalse(token in output, output.lineSequence().firstOrNull { token in it })
        return output
    }

    @Test fun registrationTrace() {
        server.createContext("/v1/releases/") { x ->
            x.use { x.sendResponseHeaders(201, -1) }
        }
        assertContains(childUpload(url, "-Dregister=true"), "release [redacted] registered")
    }

    @Test fun headerTrace() {
        val output = childUpload(url, "-DrepeatAfterGc=true")
        assertContains(output, "lib.so uploaded")
        assertEquals(4, calls.count { it.startsWith("PUT ") })
        assertContentEquals(mappingText.toByteArray(), bodies[mappingPut])
        assertContentEquals(elf, bodies["PUT /v1/symbols?name=lib.so&fingerprint=$hash"])
    }

    @Test fun httpProxy() {
        state = "queued"
        val endpoint = "http://127.0.0.1:12345"
        val output =
            childUpload(
                endpoint,
                "-Dhttp.proxyHost=127.0.0.1",
                "-Dhttp.proxyPort=${server.address.port}",
                "-Dhttp.nonProxyHosts=",
            )
        val check = "GET $endpoint/v1/symbols/check?fingerprint="
        assertEquals(listOf(check + hash, check + mappingHash), calls)
        assertContains(output, "already there (queued)")
    }

    @Test fun https() {
        val password = "changeit"
        val keys = dir.resolve("keys.p12")
        val trust = dir.resolve("trust.p12")
        val keytool =
            ProcessBuilder(
                System.getProperty("java.home") + "/bin/keytool",
                "-genkeypair",
                "-keyalg",
                "EC",
                "-dname",
                "CN=localhost",
                "-ext",
                "SAN=dns:localhost",
                "-keystore",
                keys.path,
                "-storetype",
                "PKCS12",
                "-storepass",
                password,
            ).redirectErrorStream(true).start()
        val result = keytool.inputStream.bufferedReader().readText()
        assertEquals(0, keytool.waitFor(), result)
        val store = KeyStore.getInstance(keys, password.toCharArray())
        KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setCertificateEntry("server", store.getCertificate("mykey"))
            trust.outputStream().use { store(it, password.toCharArray()) }
        }
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        managers.init(store, password.toCharArray())
        val context = SSLContext.getInstance("TLS")
        context.init(managers.keyManagers, null, null)
        val https = HttpsServer.create(loopback, 0)
        https.httpsConfigurator = HttpsConfigurator(context)
        https.startFake()

        fun send(host: String) =
            childUpload(
                "https://$host:${https.address.port}",
                "-Djavax.net.ssl.trustStore=$trust",
                "-Djavax.net.ssl.trustStorePassword=$password",
            )

        try {
            assertContains(send("localhost"), "lib.so uploaded")
            assertContentEquals(elf, bodies["PUT /v1/symbols?name=lib.so&fingerprint=$hash"])
            calls.clear()
            assertContains(send("127.0.0.1"), "could not read or upload symbol file")
            assertEquals(0, calls.size)
        } finally {
            https.stop(0)
        }
    }

    @Test fun chunkedRedirect() {
        server.createContext("/v1/symbols/check") { x ->
            x.use {
                x.responseHeaders.add("Location", "$url/redirect")
                x.sendResponseHeaders(302, 0)
                x.responseBody.write("""{"error":"moved"}""".toByteArray())
            }
        }
        dir.resolve("lib.so").writeBytes(elf)
        runUpload()
        assertContains(warnings.single(), "HTTP 302 moved")
        assertEquals(0, calls.size)
    }

    @Test fun streams() {
        dir.resolve("lib.so").writeBytes(elf)
        runUpload()
        assertEquals(listOf<String?>("duckpanel-gradle", "duckpanel-gradle"), userAgents)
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

    private fun assertBothUploads(total: Int = 2) {
        assertEquals(total, calls.count { it.startsWith("PUT ") })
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
            android {
                namespace='fixture.shop'
                compileSdk=37
                buildTypes { release { minifyEnabled true } }
            }
            """.trimIndent(),
        )
        writeFixtures(dir.resolve("src/main/jniLibs"))
        val source = dir.resolve("src/main/java/fixture/shop/Basket.java")
        source.parentFile.mkdirs()
        source.writeText("package fixture.shop; public class Basket extends android.app.Activity {}")
        dir.resolve("src/main/AndroidManifest.xml").writeText(
            """
            <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                <application><activity android:name=".Basket"/></application>
            </manifest>
            """.trimIndent(),
        )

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
        assertBothUploads(3)
        val mapping = dir.resolve("build/outputs/mapping/release/mapping.txt").readBytes()
        assertContains(mapping.decodeToString(), "# pg_map_id: ")
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(mapping).toHexString()
        assertContentEquals(mapping, bodies["PUT /v1/symbols?name=mapping.txt&fingerprint=$fingerprint"])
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

fun main(args: Array<String>) {
    if (java.lang.Boolean.getBoolean("register")) {
        return registerRelease(listOf(args[3]), args[2], args[3], { null }, emptyMap(), ::println, ::println)
    }

    fun send() = upload(File(args[0]), File(args[1]), args[2], args[3], ::println, ::println) {}

    send()
    if (!java.lang.Boolean.getBoolean("repeatAfterGc")) return
    // Model a reused daemon where the JDK still holds its logger between builds.
    val logger = WeakReference(Logger.getLogger("sun.net.www.protocol.http.HttpURLConnection"))
    repeat(50) {
        System.gc()
        Thread.sleep(20)
        if (logger.get() == null) return send()
    }
    exitProcess(2)
}
