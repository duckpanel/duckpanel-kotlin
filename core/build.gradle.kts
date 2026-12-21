import com.vanniktech.maven.publish.KotlinJvm

plugins {
    id("com.vanniktech.maven.publish")
    kotlin("jvm")
    id("ru.vyarus.animalsniffer") version "2.0.1"
}

group = "io.duckpanel"
version = "0.1.0"
base.archivesName.set("duckpanel-core")

dependencies {
    signature("net.sf.androidscents.signature:android-api-level-24:7.0_r2@signature")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    inputs.files("build.gradle.kts", "../android/build.gradle.kts")
}

mavenPublishing {
    configure(KotlinJvm())
}
