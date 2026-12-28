package io.duckpanel.gradle

import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import org.gradle.api.DefaultTask
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.util.concurrent.TimeUnit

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
        if (variant.buildType !in settings.buildTypes || variant.buildType == "debug") return@onVariants
        val suffix = variant.name.replaceFirstChar { it.uppercaseChar() }
        val registration =
            project.tasks.register("duckpanelRegisterRelease$suffix", RegisterRelease::class.java) { task ->
                task.folder.set(project.rootProject.projectDir)
                task.endpoint.set(settings.url)
                for (output in variant.outputs) {
                    task.names.add(
                        output.versionName.orElse("").zip(output.versionCode.orElse(0)) { name, code ->
                            if (name.isBlank()) "" else "$name ($code)"
                        },
                    )
                }
            }
        project.tasks.configureEach {
            if (it.name == "assemble$suffix" || it.name == "bundle$suffix") it.finalizedBy(registration)
        }
        if (!settings.uploadSymbols) return@onVariants
        if (project.providers
                .environmentVariable("DUCKPANEL_UPLOAD_SYMBOLS")
                .orNull
                .equals("false", true)
        ) {
            return@onVariants
        }
        val libs = variant.artifacts.get(SingleArtifact.MERGED_NATIVE_LIBS)
        val mapping = if (variant.isMinifyEnabled) variant.artifacts.get(SingleArtifact.OBFUSCATION_MAPPING_FILE) else null
        val task =
            project.tasks.register("duckpanelUploadSymbols$suffix", UploadSymbols::class.java) {
                it.mustRunAfter(registration)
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

abstract class RegisterRelease : DefaultTask() {
    @get:Internal abstract val names: ListProperty<String>

    @get:Internal abstract val folder: Property<File>

    @get:Internal abstract val endpoint: Property<String>

    @TaskAction fun register() {
        try {
            val env = System.getenv()
            val release = env["DUCKPANEL_RELEASE"]
            registerRelease(
                if (release.isNullOrEmpty()) names.get().filter(String::isNotEmpty) else listOf(release),
                endpoint.orNull ?: env["DUCKPANEL_URL"] ?: "https://ingest.duckpanel.io",
                env["DUCKPANEL_UPLOAD_TOKEN"],
                ::git,
                env,
                logger::lifecycle,
                logger::warn,
                folder = folder.get(),
            )
        } catch (_: Throwable) {
            logger.warn("duckpanel: release not registered")
        }
    }

    private fun git(command: String): String? =
        runCatching {
            val process =
                ProcessBuilder("git", *command.split(' ').toTypedArray())
                    .directory(folder.get())
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
            try {
                if (!process.waitFor(2, TimeUnit.SECONDS) || process.exitValue() != 0) return null
                process.inputStream.bufferedReader().use { it.readText().trim() }
            } finally {
                process.destroyForcibly()
            }
        }.getOrNull()
}
