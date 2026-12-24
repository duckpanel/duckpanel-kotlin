pluginManagement {
    repositories {
        gradlePluginPortal()
        google()
    }
}

rootProject.name = "duckpanel-kotlin"
include("core", "adapter", "android", "gradle-plugin")
