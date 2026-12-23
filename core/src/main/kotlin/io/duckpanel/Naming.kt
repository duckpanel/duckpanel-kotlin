package io.duckpanel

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
