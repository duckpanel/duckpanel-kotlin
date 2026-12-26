package io.duckpanel.gradle

import groovy.json.JsonOutput
import java.net.URI
import java.net.URLEncoder

internal const val RELEASE_METHOD = "PUT"
internal const val RELEASE_CONTENT_TYPE = "application/json"

internal fun releasePath(name: String): String? {
    if (name.codePointCount(0, name.length) !in 1..200) return null
    val encoded =
        URLEncoder
            .encode(name, Charsets.UTF_8)
            .replace("+", "%20")
            .replace("*", "%2A")
            .replace("%7E", "~")
    return "/v1/releases/$encoded"
}

internal fun repositoryUrl(remote: String): String? {
    val scp = Regex("""^[^@:/\s]+@([^@:/\s]+):(.+)$""")
    val address = remote.replace(scp, "ssh://$1/$2")
    val uri = runCatching { URI.create(address) }.getOrNull() ?: return null
    val host = uri.host ?: return null
    val base =
        when (uri.scheme?.lowercase()) {
            "ssh", "git" -> "https://$host"
            "http", "https" -> "${uri.scheme}://$host" + if (uri.port == -1) "" else ":${uri.port}"
            else -> return null
        }
    return base + uri.rawPath.trimEnd('/').removeSuffix(".git")
}

internal val commitVariables =
    listOf(
        "GITHUB_SHA",
        "CI_COMMIT_SHA",
        "VERCEL_GIT_COMMIT_SHA",
        "CF_PAGES_COMMIT_SHA",
        "BITBUCKET_COMMIT",
        "CIRCLE_SHA1",
        "BUILDKITE_COMMIT",
        "BITRISE_GIT_COMMIT",
        "EAS_BUILD_GIT_COMMIT_HASH",
    )

internal val branchVariables =
    listOf(
        "GITHUB_HEAD_REF",
        "CI_MERGE_REQUEST_SOURCE_BRANCH_NAME",
        "CI_COMMIT_BRANCH",
        "VERCEL_GIT_COMMIT_REF",
        "CF_PAGES_BRANCH",
        "BITBUCKET_BRANCH",
        "CIRCLE_BRANCH",
        "BITRISE_GIT_BRANCH",
    )

private fun String?.nonempty() = this?.takeIf { it.isNotEmpty() }

private fun String?.commitHash() = this?.takeIf { it.matches(Regex("[0-9a-fA-F]{40}([0-9a-fA-F]{24})?")) }?.lowercase()

internal fun gitAnswers(
    tracked: Boolean,
    read: MutableMap<String, String>.() -> Unit,
): Map<String, String> = if (tracked) buildMap(read) else emptyMap()

internal fun releaseSources(
    options: Map<String, String>,
    git: Map<String, String>,
    env: Map<String, String>,
): Map<String, String> {
    fun first(keys: List<String>) = keys.firstNotNullOfOrNull { env[it].nonempty() }

    val server = env["GITHUB_SERVER_URL"].nonempty()
    val repo = env["GITHUB_REPOSITORY"].nonempty()
    val fallback = if (server != null && repo != null) "${server.trimEnd('/')}/$repo" else env["CI_PROJECT_URL"]
    val remote = options["repository"].nonempty() ?: git["repository"].nonempty() ?: fallback
    val commit = options["commit"].nonempty() ?: git["commit"].commitHash() ?: first(commitVariables).commitHash()
    val branch = options["branch"].nonempty() ?: git["branch"].nonempty() ?: first(branchVariables)
    return buildMap {
        commit?.let { put("commit", it) }
        branch?.let { put("branch", it) }
        remote?.let(::repositoryUrl)?.let { put("repository", it) }
    }
}

internal fun releaseBody(values: Map<String, Any?>): String =
    JsonOutput.toJson(
        values.filter { (key, value) ->
            key in setOf("commit", "repository", "branch", "update_id") &&
                value is String &&
                value.codePointCount(0, value.length) in 1..500
        },
    )

internal fun releaseBase(address: String): String? {
    val uri = runCatching { URI.create(address) }.getOrNull() ?: return null
    if (uri.scheme?.lowercase() !in listOf("http", "https") || uri.host == null || uri.query != null || uri.fragment != null) return null
    return address.trimEnd('/')
}

internal fun registerRelease(
    names: List<String>,
    address: String,
    token: String?,
    git: (String) -> String?,
    env: Map<String, String>,
    log: (String) -> Unit,
    warn: (String) -> Unit,
    limit: Long = 10000,
) {
    if (token.isNullOrBlank()) return log("duckpanel: no DUCKPANEL_UPLOAD_TOKEN, release not registered")
    if (names.isEmpty()) return log("duckpanel: no version name, release not registered")
    val base = releaseBase(address) ?: return warn("duckpanel: invalid address, release not registered")
    val body by lazy {
        val answers =
            gitAnswers(git("rev-parse HEAD:./") != null) {
                git("rev-parse HEAD")?.let { put("commit", it) }
                git("branch --show-current")?.let { put("branch", it) }
                git("config --get remote.origin.url")?.let { put("repository", it) }
            }
        releaseBody(releaseSources(emptyMap(), answers, env))
    }
    for (name in names.distinct()) {
        val path = releasePath(name)
        if (path == null) {
            warn("duckpanel: invalid release name, release not registered")
            continue
        }
        val safe = name.replace(token, "[redacted]").replace('\r', ' ').replace('\n', ' ')
        val prefix = "duckpanel: release $safe"
        val code = runCatching { putRelease(base + path, token, body, limit) }.getOrNull()
        when (code) {
            null -> warn("$prefix not registered")
            in 200..299 -> log("$prefix registered")
            else -> warn("$prefix not registered (HTTP $code)")
        }
    }
}
