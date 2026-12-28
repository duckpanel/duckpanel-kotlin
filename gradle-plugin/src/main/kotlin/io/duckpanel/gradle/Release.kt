package io.duckpanel.gradle

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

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

internal fun releaseBody(
    values: Map<String, Any?>,
    history: CommitHistory? = null,
): String {
    val fields =
        values
            .filter { (key, value) ->
                key in setOf("commit", "repository", "branch", "update_id") &&
                    value is String &&
                    value.codePointCount(0, value.length) in 1..500
            }.toMutableMap()
    if (history != null) {
        fields["commits_partial"] = history.partial
        fields["commits"] = history.commits
    }
    return JsonOutput.toJson(fields)
}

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
    folder: File? = null,
    commitLimit: Long = 5000,
) {
    if (token.isNullOrBlank()) return log("duckpanel: no DUCKPANEL_UPLOAD_TOKEN, release not registered")
    if (names.isEmpty()) return log("duckpanel: no version name, release not registered")
    val base = releaseBase(address) ?: return warn("duckpanel: invalid address, release not registered")

    fun skipped(reason: String): ByteArray? {
        warn("duckpanel: commit list not sent ($reason)")
        return null
    }

    fun compressed(
        values: Map<String, String>,
        dir: File,
    ): ByteArray? {
        val branch = values["branch"]?.takeIf { it.codePointCount(0, it.length) in 1..500 }
        val query = branch?.let { "?branch=" + URLEncoder.encode(it, Charsets.UTF_8).replace("+", "%20") } ?: ""
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(commitLimit)
        val ids =
            try {
                val reply = releaseRequest("$base/v1/release-commits$query", token, null, commitLimit)
                if (reply.code != 200) return skipped("HTTP ${reply.code}")
                val data = JsonSlurper().parseText(reply.json) as Map<*, *>
                (data["commits"] as List<*>).map { it as String }
            } catch (_: Throwable) {
                return skipped("no answer")
            }
        return try {
            val history = commitHistory(dir, ids, deadline)
            if (history.commits.isEmpty()) return null
            val bytes = ByteArrayOutputStream()
            GZIPOutputStream(bytes).use { it.write(releaseBody(values, history).toByteArray()) }
            if (bytes.size() > 262144) skipped("too large") else bytes.toByteArray()
        } catch (_: Throwable) {
            skipped("git")
        }
    }

    val bodies by lazy {
        val answers =
            gitAnswers(git("rev-parse HEAD:./") != null) {
                git("rev-parse HEAD")?.let { put("commit", it) }
                git("branch --show-current")?.let { put("branch", it) }
                git("config --get remote.origin.url")?.let { put("repository", it) }
            }
        val values = releaseSources(emptyMap(), answers, env)
        val head = answers["commit"].commitHash()
        val enabled = !env["DUCKPANEL_UPLOAD_COMMITS"].equals("false", ignoreCase = true)
        val gzip = if (enabled && folder != null && head != null && head == values["commit"]) compressed(values, folder) else null
        releaseBody(values) to gzip
    }
    for (name in names.distinct()) {
        val path = releasePath(name)
        if (path == null) {
            warn("duckpanel: invalid release name, release not registered")
            continue
        }
        val safe = name.replace(token, "[redacted]").replace('\r', ' ').replace('\n', ' ')
        val prefix = "duckpanel: release $safe"
        val (body, gzip) = bodies
        val sent = gzip?.let { runCatching { releaseRequest(base + path, token, it, commitLimit, gzip = true).code }.getOrNull() }
        val code =
            if (sent == 200 || sent == 201) {
                sent
            } else {
                if (gzip != null) skipped(sent?.let { "HTTP $it" } ?: "no answer")
                runCatching { putRelease(base + path, token, body, limit) }.getOrNull()
            }
        when (code) {
            null -> warn("$prefix not registered")
            in 200..299 -> log("$prefix registered")
            else -> warn("$prefix not registered (HTTP $code)")
        }
    }
}
