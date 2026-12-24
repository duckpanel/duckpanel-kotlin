import com.vanniktech.maven.publish.GradlePlugin

plugins {
    id("com.vanniktech.maven.publish")
    `java-gradle-plugin`
    kotlin("jvm")
}

group = "io.duckpanel"
version = "0.1.0"

repositories {
    google()
}

gradlePlugin {
    plugins {
        create("duckpanelAndroid") {
            id = "io.duckpanel.android"
            implementationClass = "io.duckpanel.gradle.DuckpanelPlugin"
        }
    }
}

dependencies {
    compileOnly("com.android.tools.build:gradle-api:9.5.3")
    testImplementation(gradleTestKit())
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    systemProperty("fixtureHome", gradle.gradleUserHomeDir)
}

mavenPublishing {
    configure(GradlePlugin())
}

// Gradle supplies Kotlin at runtime.
configurations.matching { it.name in setOf("implementation", "api") }.configureEach {
    withDependencies {
        removeIf { it.group == "org.jetbrains.kotlin" && it.name == "kotlin-stdlib" }
    }
}
