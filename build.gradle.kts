import com.vanniktech.maven.publish.MavenPublishBaseExtension
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

plugins {
    id("com.vanniktech.maven.publish") version "0.37.0" apply false
    kotlin("jvm") version "2.5.0" apply false
    id("com.android.library") version "9.5.3" apply false
    id("org.jlleitschuh.gradle.ktlint") version "15.0.1"
}

repositories {
    mavenCentral()
}

subprojects {
    apply(plugin = "org.jlleitschuh.gradle.ktlint")
    if (name == "android") return@subprojects
    apply(plugin = "org.jetbrains.kotlin.jvm")

    repositories {
        mavenCentral()
    }

    extensions.configure<JavaPluginExtension> {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    extensions.configure<KotlinJvmProjectExtension> {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
        compilerOptions.allWarningsAsErrors.set(providers.gradleProperty("kotlin.warningsAsErrors").map(String::toBoolean).orElse(false))
    }
}

subprojects {
    pluginManager.withPlugin("com.vanniktech.maven.publish") {
        val artifact = "duckpanel-${project.name}"
        val platform = if (project.name == "android") "Android" else "JVM"
        extensions.configure<MavenPublishBaseExtension> {
            coordinates(artifactId = artifact)
            if (providers.gradleProperty("signingInMemoryKey").orNull?.isNotBlank() == true) {
                signAllPublications()
                publishToMavenCentral()
            }
            pom {
                val repository = "https://github.com/duckpanel/duckpanel-kotlin"
                name.set(artifact)
                description.set("Duckpanel analytics SDK for $platform")
                url.set("https://duckpanel.io")
                licenses {
                    license {
                        name.set("MIT License")
                        url.set("https://opensource.org/licenses/MIT")
                    }
                }
                developers {
                    developer {
                        id.set("duckpanel")
                        name.set("duckpanel")
                    }
                }
                scm {
                    connection.set("scm:git:$repository.git")
                    developerConnection.set("scm:git:$repository.git")
                    url.set(repository)
                }
            }
        }
    }
}
