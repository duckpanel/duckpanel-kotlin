package io.duckpanel.android

import android.content.pm.ApplicationInfo
import android.hardware.display.DisplayManager
import android.view.Display
import io.duckpanel.DuckpanelOptions
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowBuild
import java.util.Locale
import java.util.concurrent.TimeUnit.SECONDS

@RunWith(RobolectricTestRunner::class)
class PropertiesTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Suppress("DEPRECATION")
    private fun capture(
        version: String?,
        debug: Boolean,
        options: DuckpanelOptions = DuckpanelOptions("http://127.0.0.1:0"),
    ): Map<String, String> {
        val info = app.packageManager.getPackageInfo(app.packageName, 0)
        info.versionName = version
        info.longVersionCode = 4_294_967_297L
        shadowOf(app.packageManager).installPackage(info)
        val flag = ApplicationInfo.FLAG_DEBUGGABLE
        val flags = app.applicationInfo.flags
        app.applicationInfo.flags = if (debug) flags or flag else flags and flag.inv()
        val client = Duckpanel.init(app, "test-key", options)
        try {
            client.captureError(IllegalStateException("test"))
            val state = app.filesDir.resolve("duckpanel/62af8704764faf8ea82fc61ce9c4c3908b6cb97d463a634e9e587d7c885db0ef/state.json")
            val event =
                Json
                    .parseToJsonElement(state.readText())
                    .jsonObject
                    .getValue("events")
                    .jsonArray
                    .single()
            return event.jsonObject
                .getValue("props")
                .jsonObject
                .mapValues { it.value.toString().trim('"') }
        } finally {
            client.close().get(5, SECONDS)
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun deviceProperties() {
        ShadowBuild.setModel("Test Model")
        ShadowBuild.setVersionRelease("15.2")
        shadowOf(
            app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)!!,
        ).apply {
            setDensity(2f)
            setWidth(780)
            setHeight(1600)
        }
        val props = capture(null, false)
        assertEquals("android", props["\$platform"])
        assertEquals("android", props["\$os"])
        assertEquals("15.2", props["\$os_version"])
        assertEquals("Test Model", props["\$device_model"])
        assertEquals("390x800", props["\$screen"])
        assertEquals(Locale.getDefault().toLanguageTag(), props["\$locale"])
    }

    @Test
    fun packageVersionAndDebugDefault() {
        val props = capture("7.2", true)
        assertEquals("7.2 (4294967297)", props["\$release"])
        assertEquals("development", props["\$environment"])
        assertEquals("7.2", props["\$app_version"])
    }

    @Test
    fun explicitProductionAndVersionWin() {
        val props = capture("7.2", true, DuckpanelOptions("http://127.0.0.1:0", environment = "production", appVersion = "8"))
        assertEquals("production", props["\$environment"])
        assertEquals("8", props["\$app_version"])
    }

    @Test
    fun explicitReleaseWins() {
        val props = capture("7.2", false, DuckpanelOptions("http://127.0.0.1:0", release = "custom"))
        assertEquals("custom", props["\$release"])
    }

    @Test
    fun blankReleaseUsesResolvedVersion() {
        val props = capture("7.2", false, DuckpanelOptions("http://127.0.0.1:0", appVersion = "8", release = " "))
        assertEquals("8 (4294967297)", props["\$release"])
    }

    @Test
    fun missingVersionInReleaseBuild() {
        val props = capture(null, false)
        assertFalse(props.containsKey("\$release"))
        assertFalse(props.containsKey("\$app_version"))
        assertEquals("production", props["\$environment"])
    }
}
