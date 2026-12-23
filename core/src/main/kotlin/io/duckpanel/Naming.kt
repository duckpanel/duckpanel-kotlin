package io.duckpanel

import java.net.URI

private val identifier =
    Regex(
        "[0-9]+|[0-9A-Fa-f]{8}(?:-[0-9A-Fa-f]{4}){3}-[0-9A-Fa-f]{12}|" +
            "(?=.*[0-9])(?:[0-9A-Fa-f]{12,}|[A-Za-z0-9_-]{16,})",
    )

internal fun idLike(segment: String): Boolean = identifier.matches(segment)

fun routeName(route: String): String =
    route
        .substringBefore('?')
        .substringBefore('#')
        .ifEmpty { "/" }
        .split('/')
        .joinToString("/") { if (idLike(it)) "*" else it }

/** Not part of the supported API; for Duckpanel's own modules. May change in any release. */
@DuckpanelInternal
@JvmSynthetic
fun endpointName(url: String): String? {
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    val defaultPort =
        when (uri.scheme?.lowercase()) {
            "http" -> 80
            "https" -> 443
            else -> return null
        }
    val host = uri.host?.lowercase() ?: return null
    val port = if (uri.port == -1 || uri.port == defaultPort) "" else ":${uri.port}"
    return host + port + routeName(uri.rawPath.orEmpty())
}
