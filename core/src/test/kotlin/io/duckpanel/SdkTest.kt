package io.duckpanel

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

class SdkTest {
    @Test
    fun sdkMetadata() {
        assertEquals("kotlin", SDK_NAME)
        assertEquals("0.1.0", SDK_VERSION)
    }

    // Android apps cannot rely on the library JAR manifest surviving packaging.
    @Test
    fun publishedVersionsMatchRuntime() {
        for (module in listOf("core", "android")) {
            val declaration = File("../$module/build.gradle.kts").readLines().single { it.startsWith("version = ") }
            assertEquals("version = \"$SDK_VERSION\"", declaration, module)
        }
    }
}
