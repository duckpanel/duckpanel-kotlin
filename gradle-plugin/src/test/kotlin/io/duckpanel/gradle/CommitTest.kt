package io.duckpanel.gradle

import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal fun File.git(vararg args: String): String {
    val builder = ProcessBuilder("git", *args).directory(this)
    for (role in listOf("AUTHOR", "COMMITTER")) {
        builder.environment()["GIT_${role}_NAME"] = "Test \"\\ 🚀 team"
        builder.environment()["GIT_${role}_EMAIL"] = "test@example.invalid"
        builder.environment()["GIT_${role}_DATE"] = "2026-12-28T10:02:11+01:00"
    }
    val p = builder.start()
    val result = p.inputStream.bufferedReader().readText()
    check(p.waitFor() == 0)
    return result.trim()
}

internal fun File.initRepo(): String {
    git("init", "-b", "main")
    git("commit", "--allow-empty", "-m", "start")
    return git("rev-parse", "HEAD")
}

class CommitTest {
    @TempDir lateinit var repo: File

    private fun history(vararg ids: String) = commitHistory(repo, ids.toList(), System.nanoTime() + 5000000000L)

    @Test fun linearAndMerge() {
        val base = repo.initRepo()
        repo.git("checkout", "-b", "side")
        repo.git("commit", "--allow-empty", "-m", "side")
        val side = repo.git("rev-parse", "HEAD")
        repo.git("checkout", "main")
        val file = "é\"\\\t🚀.txt"
        repo.resolve(file).writeText("content")
        repo.git("add", ".")
        val message = "a\"\\\n\tb" + "🚀".repeat(4000)
        repo.git("commit", "-m", message)
        val result = history(side, base)
        assertEquals(false, result.partial)
        val item = result.commits.single()
        assertEquals(message.substring(0, message.offsetByCodePoints(0, 4000)), item["message"])
        assertEquals(listOf(file), item["files"])
        assertEquals("2026-12-28T10:02:11+01:00", item["time"])
        assertEquals("Test \"\\ 🚀 team", (item["author"] as Map<*, *>)["name"])
        repo.git("merge", "side", "-m", "merge")
        val merged = history(base)
        assertEquals(3, merged.commits.size)
        assertEquals("merge", merged.commits.first()["message"])
        assertTrue(history(repo.git("rev-parse", "HEAD")).commits.isEmpty())
        assertTrue(history().partial)
        assertEquals(1, history().commits.size)
    }

    @Test fun shallow() {
        repo.initRepo()
        repo.git("commit", "--allow-empty", "-m", "next")
        val clone = repo.resolve("clone")
        repo.git("clone", "--depth", "1", "file://" + repo.toURI().rawPath, clone.path)
        repo = clone
        assertTrue(history().partial)
        assertEquals("next", history().commits.single()["message"])
    }
}
