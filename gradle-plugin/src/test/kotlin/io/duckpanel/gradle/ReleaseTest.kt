package io.duckpanel.gradle

import groovy.json.JsonSlurper
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ReleaseTest {
    @Test
    @Suppress("UNCHECKED_CAST")
    fun releaseCases() {
        val contract = System.getenv("DUCKPANEL_CONTRACT")?.takeIf { it.isNotEmpty() }
        val root = contract ?: "../.cache/sdk-contract-${File("../CONTRACT_VERSION").readText().trim()}"
        val file = File(root, "fixtures/release-cases.json")
        assumeTrue(contract != null || file.isFile)
        val json = JsonSlurper()
        val data = json.parseText(file.readText()) as Map<*, *>

        fun cases(key: String): List<Map<String, Any?>> = (data[key] as List<Map<String, Any?>>).also { assertTrue(it.isNotEmpty(), key) }

        for (case in cases("addresses")) {
            assertEquals(case["base"], releaseBase(case["address"] as String))
        }
        val env = mapOf("CI_PROJECT_URL" to "https://example.com/app")
        assertEquals(env["CI_PROJECT_URL"], releaseSources(emptyMap(), mapOf("repository" to ""), env)["repository"])
        for (case in cases("paths")) {
            assertEquals(case["path"], releasePath(case["release"] as String))
        }
        for (case in cases("names")) {
            val name = (case["character"] as String? ?: "a").repeat(case["length"] as Int)
            assertEquals(case["registered"], releasePath(name) != null)
        }
        for (case in cases("repositories")) {
            assertEquals(case["repository"], repositoryUrl(case["remote"] as String))
        }
        assertEquals("https://example.com/acme/app", repositoryUrl("user@example.com:acme/app.git"))
        assertTrue(commitVariables.isNotEmpty() && branchVariables.isNotEmpty())
        assertEquals(data["commit_variables"], commitVariables)
        assertEquals(data["branch_variables"], branchVariables)
        for (case in cases("sources")) {
            fun fields(key: String) = case[key] as Map<String, String>

            val git = case["git"] as Map<String, Any?>
            val answers =
                gitAnswers(git["tracked"] != false) {
                    for ((key, value) in git) if (value is String) put(key, value)
                }
            assertEquals(case["expect"], releaseSources(fields("options"), answers, fields("env")))
        }

        fun expand(value: Any?) =
            (value as Map<String, Any?>).mapValues { (_, v) ->
                if (v is Map<*, *> && v["repeat"] is String) (v["repeat"] as String).repeat(v["times"] as Int) else v
            }

        for (case in cases("bodies")) {
            assertEquals(expand(case["body"]), json.parseText(releaseBody(expand(case["values"]))))
        }
        val request = data["request"] as Map<*, *>
        assertEquals(request["method"], RELEASE_METHOD)
        assertEquals(request["path"], releasePath("1.2.0+9fceb02"))
        assertEquals((request["headers"] as Map<*, *>)["content-type"], RELEASE_CONTENT_TYPE)
    }
}
