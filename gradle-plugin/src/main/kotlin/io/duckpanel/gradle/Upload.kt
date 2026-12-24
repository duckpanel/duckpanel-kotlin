package io.duckpanel.gradle

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.logging.Level
import java.util.logging.Logger
import java.util.zip.GZIPOutputStream

internal fun upload(
    dir: File,
    url: String,
    key: String?,
    log: (String) -> Unit,
    warn: (String) -> Unit,
    sleep: (Long) -> Unit,
) {
    if (key.isNullOrBlank()) return log("duckpanel: no DUCKPANEL_UPLOAD_TOKEN, symbol files not uploaded")
    var found = false
    for (file in dir.walkTopDown().filter { it.isFile }) {
        found = true
        val prefix = "duckpanel: ${file.name.replace(key,"[redacted]")}"
        if (file.length() > 2147483648L) {
            warn("$prefix over 2 GiB")
            continue
        }
        try {
            val reason = file.skipReason()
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
    if (!found) log("duckpanel: no native libraries")
}

private data class Reply(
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

// Gradle forwards the JDK HTTP header trace to --debug, including Authorization.
// Serialize changes across plugin instances and restore the daemon's logging level.
private fun request(
    url: String,
    key: String,
    body: File?,
): Reply {
    val trace = Logger.getLogger("sun.net.www.protocol.http.HttpURLConnection")
    synchronized(trace) {
        val previous = trace.level
        try {
            trace.level = Level.OFF
            return exchange(url, key, body)
        } finally {
            trace.level = previous
        }
    }
}

private fun exchange(
    url: String,
    key: String,
    body: File?,
): Reply {
    val connection = URI.create(url).toURL().openConnection() as HttpURLConnection
    with(connection) {
        try {
            instanceFollowRedirects = false
            connectTimeout = 10000
            readTimeout = 30000
            setRequestProperty("Authorization", "Bearer $key")
            if (body != null) {
                requestMethod = "PUT"
                doOutput = true
                setChunkedStreamingMode(65536)
                setRequestProperty("Content-Encoding", "gzip")
                GZIPOutputStream(outputStream).use { gzip -> body.inputStream().use { it.copyTo(gzip) } }
            }
            val code = responseCode
            val stream = if (code >= 400) errorStream else inputStream
            val json = stream?.use { it.readNBytes(8192).decodeToString() }.orEmpty()
            return Reply(code, json, getHeaderField("Retry-After")?.toLongOrNull()?.coerceIn(0, 60) ?: 1)
        } finally {
            disconnect()
        }
    }
}
