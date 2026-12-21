package io.duckpanel.android

import io.duckpanel.DuckpanelOptions
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class DuckpanelTest {
    @Test
    fun storesStateUnderAppFiles() {
        val context = RuntimeEnvironment.getApplication()
        val client = Duckpanel.init(context, "test-key", DuckpanelOptions(endpoint = "http://127.0.0.1:0"))

        client.close().get(5, TimeUnit.SECONDS)

        assertTrue(context.filesDir.walkTopDown().any { it.isFile && it.name == "state.json" })
    }
}
