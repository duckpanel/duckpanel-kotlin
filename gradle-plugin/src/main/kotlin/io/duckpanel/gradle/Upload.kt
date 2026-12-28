package io.duckpanel.gradle

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPOutputStream
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

internal fun upload(
    dir: File,
    mapping: File?,
    url: String,
    key: String?,
    log: (String) -> Unit,
    warn: (String) -> Unit,
    sleep: (Long) -> Unit,
) {
    if (key.isNullOrBlank()) return log("duckpanel: no DUCKPANEL_UPLOAD_TOKEN, symbol files not uploaded")
    val files =
        sequence {
            val libraries = dir.walkTopDown().filter { it.isFile }.iterator()
            if (!libraries.hasNext()) log("duckpanel: no native libraries")
            yieldAll(libraries)
            if (mapping != null && mapping.isFile) yield(mapping)
        }
    for (file in files) {
        val prefix = "duckpanel: ${file.name.replace(key,"[redacted]")}"
        if (file.length() > 2147483648L) {
            warn("$prefix over 2 GiB")
            continue
        }
        try {
            val reason = if (file === mapping) file.mappingSkipReason() else file.skipReason()
            if (reason != null) {
                log("$prefix skipped ($reason)")
                continue
            }
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { it.copyTo(DigestOutputStream(OutputStream.nullOutputStream(), digest)) }
            val query = "fingerprint=${digest.digest().toHexString()}"
            val base = "${url.trimEnd('/')}/v1/symbols"

            fun send(
                path: String,
                body: File? = null,
            ): Reply {
                val first = request(base + path, key, body)
                if (first.code != 429) return first
                sleep(first.delay * 1000)
                return request(base + path, key, body)
            }
            val check = send("/check?$query")
            if (check.code == 200) {
                val state = check.field("state", key)
                val message = "$prefix already there ($state)"
                if (state == "failed" || state == "too_large") warn(message) else log(message)
                continue
            }
            val result = if (check.code == 404) send("?name=${URLEncoder.encode(file.name,Charsets.UTF_8)}&$query", file) else check
            if (check.code == 404 && result.code in listOf(200, 202)) {
                log("$prefix uploaded")
            } else {
                warn("$prefix HTTP ${result.code} ${result.field("error",key)}")
                if (result.code in listOf(401, 409, 503)) return
            }
        } catch (_: IOException) {
            warn("$prefix could not read or upload symbol file")
        }
    }
}

private fun File.mappingSkipReason(): String? =
    useLines { lines ->
        val id = Regex("# pg_map_id: [0-9a-f]{64}")
        if (lines.take(64).takeWhile { it.startsWith('#') }.any(id::matches)) null else "no pg_map_id"
    }

internal data class Reply(
    val code: Int,
    val json: String,
    val delay: Long,
) {
    fun field(
        name: String,
        key: String,
    ): String =
        Regex(""""$name"\s*:\s*"([^"\r\n]*)"""")
            .find(json)
            ?.groupValues
            ?.get(1)
            ?.replace(key, "[redacted]") ?: "unknown"
}

internal fun putRelease(
    url: String,
    key: String,
    json: String,
    limit: Long,
): Int = releaseRequest(url, key, json.toByteArray(), limit).code

internal fun releaseRequest(
    url: String,
    key: String,
    json: ByteArray?,
    limit: Long,
    gzip: Boolean = false,
): Reply {
    // Bound DNS, connect, TLS, write and read together. Interrupt alone cannot stop socket I/O.
    val active = AtomicReference<Socket>()
    val attempt = FutureTask { request(url, key, null, json, active, gzip) }
    Thread(attempt).apply { isDaemon = true }.start()
    try {
        return attempt.get(limit, TimeUnit.MILLISECONDS)
    } finally {
        attempt.cancel(true)
        active.get()?.close()
    }
}

// Keep Authorization out of JDK HTTP traces forwarded by Gradle at --debug.
private fun request(
    url: String,
    key: String,
    body: File?,
    json: ByteArray? = null,
    active: AtomicReference<Socket>? = null,
    gzip: Boolean = false,
): Reply {
    val uri = URI.create(url)
    val host = uri.host ?: throw IOException()
    val tls = uri.scheme.equals("https", true)
    if (!tls && !uri.scheme.equals("http", true)) throw IOException()
    if ('\r' in key || '\n' in key) throw IOException()
    val defaultPort = if (tls) 443 else 80
    val port = if (uri.port == -1) defaultPort else uri.port
    val authority = if (port == defaultPort) host else "$host:$port"
    val proxy = ProxySelector.getDefault()?.select(uri)?.firstOrNull() ?: Proxy.NO_PROXY
    val httpProxy = proxy.type() == Proxy.Type.HTTP
    val address = proxy.address() as? InetSocketAddress
    val target =
        when {
            proxy.type() == Proxy.Type.SOCKS -> InetSocketAddress.createUnresolved(host, port)
            httpProxy && address != null -> InetSocketAddress(address.hostString, address.port)
            else -> InetSocketAddress(host, port)
        }
    Socket(if (httpProxy) Proxy.NO_PROXY else proxy).use { socket ->
        active?.set(socket)
        if (active != null && Thread.currentThread().isInterrupted) throw IOException()
        socket.connect(target, 10000)
        socket.soTimeout = 30000
        if (tls && httpProxy) {
            socket.getOutputStream().send("CONNECT $host:$port HTTP/1.1\r\nHost: $host:$port\r\n\r\n")
            if (socket.getInputStream().reply(tunnel = true).code !in 200..299) throw IOException()
        }
        val connection = if (tls) socket.secure(host, port) else socket
        connection.use {
            val path = uri.rawPath.ifEmpty { "/" } + (uri.rawQuery?.let { "?$it" } ?: "")
            val resource = if (httpProxy && !tls) "http://$authority$path" else path
            val out = it.getOutputStream().buffered()
            val method = if (body == null && json == null) "GET" else "PUT"
            out.send("$method $resource HTTP/1.1\r\nHost: $authority\r\nUser-Agent: duckpanel-gradle\r\n")
            out.send("Authorization: Bearer $key\r\nConnection: close\r\n")
            if (json != null) {
                if (gzip) out.send("Content-Encoding: gzip\r\n")
                out.send("Content-Type: $RELEASE_CONTENT_TYPE\r\nContent-Length: ${json.size}\r\n\r\n")
                out.write(json)
            } else if (body == null) {
                out.send("\r\n")
            } else {
                out.send("Transfer-Encoding: chunked\r\nContent-Encoding: gzip\r\n\r\n")
                GZIPOutputStream(Chunks(out).buffered(65536)).use { gzip -> body.inputStream().use { file -> file.copyTo(gzip) } }
                out.send("0\r\n\r\n")
            }
            out.flush()
            return it.getInputStream().buffered().reply()
        }
    }
}

private fun Socket.secure(
    host: String,
    port: Int,
): SSLSocket {
    val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
    val tls = factory.createSocket(this, host, port, true) as SSLSocket
    tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
    return tls
}

private fun OutputStream.send(text: String) = write(text.toByteArray())

private class Chunks(
    val out: OutputStream,
) : OutputStream() {
    override fun write(b: Int) = write(byteArrayOf(b.toByte()))

    override fun write(
        b: ByteArray,
        off: Int,
        len: Int,
    ) {
        if (len == 0) return
        out.send("${len.toString(16)}\r\n")
        out.write(b, off, len)
        out.send("\r\n")
    }
}

private fun InputStream.line(): String {
    val text = StringBuilder()
    while (text.length < 8192) {
        when (val c = read()) {
            -1 -> throw IOException()
            10 -> return text.toString().removeSuffix("\r")
            else -> text.append(c.toChar())
        }
    }
    throw IOException()
}

private fun InputStream.reply(tunnel: Boolean = false): Reply {
    val code = line().substringAfter(' ').substringBefore(' ').toIntOrNull() ?: throw IOException()
    var delay = 1L
    var chunked = false
    var length = 8192
    while (true) {
        val header = line()
        if (header.isEmpty()) break
        val value = header.substringAfter(':').trim()
        when (header.substringBefore(':').lowercase()) {
            "retry-after" -> delay = value.toLongOrNull()?.coerceIn(0, 60) ?: 1
            "transfer-encoding" -> chunked = value.equals("chunked", true)
            "content-length" -> length = value.toLongOrNull()?.coerceIn(0, 8192)?.toInt() ?: throw IOException()
        }
    }
    val json =
        when {
            tunnel || code == 204 || code == 304 -> ""
            chunked -> readChunks()
            else -> readNBytes(length).decodeToString()
        }
    return Reply(code, json, delay)
}

private fun InputStream.readChunks(): String {
    val body = ByteArrayOutputStream()
    while (body.size() < 8192) {
        val size = line().substringBefore(';').trim().toLongOrNull(16) ?: throw IOException()
        if (size < 0) throw IOException()
        if (size == 0L) break
        body.write(readNBytes(minOf(size, 8192L - body.size()).toInt()))
        if (body.size() < 8192 && line().isNotEmpty()) throw IOException()
    }
    return body.toString(Charsets.UTF_8)
}
