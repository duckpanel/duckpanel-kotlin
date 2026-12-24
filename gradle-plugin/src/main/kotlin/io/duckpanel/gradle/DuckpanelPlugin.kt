package io.duckpanel.gradle

import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import org.gradle.api.DefaultTask
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction

open class DuckpanelExtension {
    var buildTypes = setOf("release")
    var url: String? = null
    var uploadSymbols = true
}

class DuckpanelPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        val app = "com.android.application"
        target.pluginManager.withPlugin(app) { configureAndroid(target) }
        target.afterEvaluate {
            if (!target.pluginManager.hasPlugin(app)) target.logger.warn("duckpanel: requires $app")
        }
    }
}

private fun configureAndroid(project: Project) {
    val settings = project.extensions.create("duckpanel", DuckpanelExtension::class.java)
    val android = project.extensions.getByType(ApplicationAndroidComponentsExtension::class.java)
    android.onVariants(android.selector().all()) { variant ->
        if (!settings.uploadSymbols || variant.buildType !in settings.buildTypes || variant.buildType == "debug") return@onVariants
        if (project.providers
                .environmentVariable("DUCKPANEL_UPLOAD_SYMBOLS")
                .orNull
                .equals("false", true)
        ) {
            return@onVariants
        }
        val suffix = variant.name.replaceFirstChar { it.uppercaseChar() }
        val libs = variant.artifacts.get(SingleArtifact.MERGED_NATIVE_LIBS)
        val mapping = if (variant.isMinifyEnabled) variant.artifacts.get(SingleArtifact.OBFUSCATION_MAPPING_FILE) else null
        val task =
            project.tasks.register("duckpanelUploadSymbols$suffix", UploadSymbols::class.java) {
                it.libraries.set(libs)
                it.dependsOn(libs)
                if (mapping != null) {
                    it.mapping.set(mapping)
                    it.dependsOn(mapping)
                }
                it.endpoint.set(settings.url)
            }
        project.tasks.configureEach {
            if (it.name == "assemble$suffix" || it.name == "bundle$suffix") it.finalizedBy(task)
        }
    }
}

abstract class UploadSymbols : DefaultTask() {
    // Avoid Gradle snapshotting the files before we check for a token.
    @get:Internal abstract val libraries: DirectoryProperty

    @get:Internal abstract val mapping: RegularFileProperty

    @get:Internal abstract val endpoint: Property<String>

    @TaskAction fun send() {
        try {
            upload(
                libraries.get().asFile,
                mapping.orNull?.asFile,
                endpoint.orNull ?: System.getenv("DUCKPANEL_URL") ?: "https://ingest.duckpanel.io",
                System.getenv("DUCKPANEL_UPLOAD_TOKEN"),
                logger::lifecycle,
                logger::warn,
                Thread::sleep,
            )
        } catch (_: Throwable) {
            logger.warn("duckpanel: symbol upload failed")
        }
    }
}
