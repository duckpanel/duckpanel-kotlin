package io.duckpanel.gradle

import java.io.File
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

internal data class CommitHistory(
    val partial: Boolean,
    val commits: List<Map<String, Any>>,
)

internal fun commitHistory(
    folder: File,
    ids: List<String>,
    deadline: Long,
): CommitHistory {
    fun remaining() = (deadline - System.nanoTime()).also { check(it > 0) }

    fun git(vararg args: String): String? {
        remaining()
        val process =
            ProcessBuilder("git", *args)
                .directory(folder)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        try {
            val output = FutureTask { process.inputStream.use { it.readBytes().decodeToString() } }
            Thread(output).apply { isDaemon = true }.start()
            check(process.waitFor(remaining(), TimeUnit.NANOSECONDS))
            val code = process.exitValue()
            if (args.first() == "merge-base" && (code == 1 || code == 128)) return null
            check(code == 0)
            return output.get(remaining(), TimeUnit.NANOSECONDS)
        } finally {
            process.destroyForcibly()
        }
    }

    val hash = Regex("[a-fA-F0-9]{7,64}")
    val base = ids.take(20).firstOrNull { hash.matches(it) && git("merge-base", "--is-ancestor", it, "HEAD") != null }
    val shallow = git("rev-parse", "--is-shallow-repository")!!.trim().toBooleanStrict()
    val count = if (base == null && !shallow) "1" else "1000"
    val range = base?.let { "$it..HEAD" } ?: "HEAD"
    val format = "--format=%x1e%H%x1f%an%x1f%ae%x1f%aI%x1f%B%x1f"
    val log =
        git(
            "-c",
            "log.showSignature=false",
            "-c",
            "i18n.logOutputEncoding=UTF-8",
            "log",
            "-n",
            count,
            "--name-only",
            format,
            "-z",
            range,
            "--",
        )!!
    val commits =
        log.split('\u001e').drop(1).map { record ->
            val fields = record.split('\u001f')
            check(fields.size == 6)
            val message = fields[4]
            val end = message.offsetByCodePoints(0, minOf(4000, message.codePointCount(0, message.length)))
            mapOf(
                "id" to fields[0],
                "author" to mapOf("name" to fields[1], "email" to fields[2]),
                "time" to fields[3],
                "message" to message.take(end).trimEnd('\n', '\r'),
                "files" to fields[5].split('\u0000').map { it.trim('\n', '\r') }.filter(String::isNotEmpty),
            )
        }
    remaining()
    return CommitHistory(base == null || shallow, commits)
}
