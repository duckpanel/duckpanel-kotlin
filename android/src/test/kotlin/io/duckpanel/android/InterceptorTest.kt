package io.duckpanel.android

import com.sun.net.httpserver.HttpServer
import io.duckpanel.DuckpanelClient
import io.duckpanel.DuckpanelOptions
import io.duckpanel.PerformanceOptions
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.BufferedSink
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.JarURLConnection
import java.net.ServerSocket
import java.util.zip.GZIPInputStream

@OptIn(io.duckpanel.DuckpanelInternal::class)
class InterceptorTest {
    @get:Rule val dir = TemporaryFolder()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val host = "127.0.0.1:${server.address.port}"
    private val base = "http://$host/sdk"
    private var now = 0.0
    private var throwing = false
    private val events = mutableListOf<String>()
    private lateinit var client: DuckpanelClient
    private lateinit var hook: DuckpanelInterceptor

    private fun start(network: Boolean = true): OkHttpClient {
        server.createContext("/sdk/v1/batch") { exchange ->
            exchange.use {
                val batch = Json.parseToJsonElement(GZIPInputStream(it.requestBody).reader().readText())
                events.addAll(
                    batch.jsonObject
                        .getValue("events")
                        .jsonArray
                        .map { event -> event.toString() },
                )
                it.sendResponseHeaders(202, -1)
            }
        }
        server.createContext("/") { exchange ->
            exchange.use {
                if (it.requestMethod == "POST") check(it.requestBody.reader().readText() == "s3cret")
                it.sendResponseHeaders(if (it.requestURI.path == "/error") 503 else 201, 2)
                it.responseBody.write("ok".toByteArray())
            }
        }
        server.start()
        val options = DuckpanelOptions(base, storageDirectory = dir.root, performance = PerformanceOptions(network = network))
        client =
            io.duckpanel
                .Duckpanel(monotonicClock = {
                    check(!throwing)
                    now
                })
                .init("key", options)
        client.sampled().join()
        var nanos = 0L
        hook = DuckpanelInterceptor(client) { nanos.also { nanos += 20_000_000 } }
        return OkHttpClient.Builder().addInterceptor(hook).build()
    }

    @After fun close() {
        throwing = false
        if (::client.isInitialized) client.close().join()
        server.stop(0)
    }

    private fun finish() {
        now += 60_000
        client.checkDue()
        client.flush().join()
    }

    private fun summary() =
        run {
            finish()
            val event = Json.parseToJsonElement(events.single()).jsonObject
            assertEquals(JsonPrimitive("\$network_stats"), event["event"])
            event.getValue("props").jsonObject
        }

    private fun request(path: String) = Request.Builder().url("http://$host$path").build()

    @Test fun successfulCall() {
        start().newCall(request("/orders/42?token=s#f")).execute().use { assertEquals(201, it.code) }
        val props = summary()
        assertEquals(JsonPrimitive("$host/orders/*"), props["\$endpoint"])
        assertEquals(JsonPrimitive("GET"), props["\$method"])
        assertEquals(JsonPrimitive(0), props["\$failed"])
        assertEquals(JsonPrimitive(1), props.getValue("\$buckets").jsonArray[1])
    }

    @Test fun serverFailure() {
        start().newCall(request("/error")).execute().close()
        assertEquals(JsonPrimitive(1), summary()["\$failed"])
    }

    @Test fun privateFieldsAndBodies() {
        var writes = 0
        val body =
            object : RequestBody() {
                override fun contentType() = null

                override fun writeTo(sink: BufferedSink) {
                    writes++
                    sink.writeUtf8("s3cret")
                }
            }
        val call =
            Request
                .Builder()
                .url("http://u:p@$host/a/8841?x=1#f")
                .header("Authorization", "Bearer s3cret")
                .post(body)
                .build()
        start().newCall(call).execute().use { assertEquals("ok", it.body.string()) }
        assertEquals(1, writes)
        assertEquals(JsonPrimitive("$host/a/*"), summary()["\$endpoint"])
        for (secret in listOf("s3cret", "u:p", "x=1", "#f")) assertFalse(events.single().contains(secret))
    }

    @Test fun ownCall() {
        start().newCall(request("/sdk/health")).execute().close()
        finish()
        assertTrue(events.isEmpty())
    }

    private fun intercept(proceed: () -> Response): Response {
        val original = request("/orders")
        val type = Interceptor.Chain::class.java
        val calls = mutableListOf<String>()
        val chain =
            Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
                calls.add(method.name)
                when (method.name) {
                    "request" -> original
                    "proceed" -> {
                        assertSame(original, args.single())
                        proceed()
                    }
                    else -> error(method.name)
                }
            } as Interceptor.Chain
        try {
            return hook.intercept(chain)
        } finally {
            assertEquals(listOf("request", "proceed"), calls)
        }
    }

    @Test fun refusedConnection() {
        lateinit var failure: IOException
        val http =
            start()
                .newBuilder()
                .addInterceptor { chain ->
                    try {
                        chain.proceed(chain.request())
                    } catch (error: IOException) {
                        failure = error
                        throw error
                    }
                }.build()
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val call = http.newCall(Request.Builder().url("http://127.0.0.1:$port/").build())
        val thrown = assertThrows(IOException::class.java) { call.execute().close() }
        assertSame(failure, thrown)
        assertEquals(JsonPrimitive(1), summary()["\$failed"])
    }

    private fun unchanged() {
        val response =
            Response
                .Builder()
                .request(
                    request("/orders"),
                ).protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("ok".toResponseBody())
                .build()
        assertSame(response, intercept { response })
    }

    @Test fun unchangedCall() {
        start()
        unchanged()
    }

    @Test fun recorderFailure() {
        start()
        throwing = true
        unchanged()
    }

    @Test fun disabled() {
        start(network = false)
        unchanged()
        finish()
        assertTrue(events.isEmpty())
    }
}

class NoOkHttpTest {
    @Test fun onlyInterceptorReferencesOkHttp() {
        val resource = requireNotNull(Duckpanel::class.java.getResource("Duckpanel.class"))
        val connection = resource.openConnection()
        val classes =
            if (connection is JarURLConnection) {
                val jar = connection.jarFile
                jar.entries().asSequence().filter { it.name.endsWith(".class") }.associate {
                    it.name to jar.getInputStream(it).use { stream -> stream.readBytes() }
                }
            } else {
                val root = requireNotNull(File(resource.toURI()).parentFile)
                root.walkTopDown().filter { it.extension == "class" }.associate { it.path to it.readBytes() }
            }
        assertTrue(classes.keys.any { it.endsWith("/DuckpanelInterceptor.class") })
        for ((name, bytes) in classes) {
            if (!name
                    .substringAfterLast(
                        '/',
                    ).startsWith("DuckpanelInterceptor")
            ) {
                assertFalse(name, bytes.toString(Charsets.ISO_8859_1).contains("okhttp3/"))
            }
        }
    }
}
