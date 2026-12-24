import com.vanniktech.maven.publish.AndroidSingleVariantLibrary

plugins {
    id("com.vanniktech.maven.publish")
    id("com.android.library")
}

group = "io.duckpanel"
version = "0.1.0"
base.archivesName.set("duckpanel-android")

repositories {
    google()
    mavenCentral()
}

android {
    namespace = "io.duckpanel.android"
    compileSdk = 37
    ndkVersion = "27.1.12297006"
    externalNativeBuild.cmake {
        path = file("src/main/cpp/CMakeLists.txt")
        version = "3.22.1"
    }
    defaultConfig {
        externalNativeBuild.cmake.arguments += "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON"
        ndk.abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions.unitTests.isIncludeAndroidResources = true
}

dependencies {
    api(project(":core"))
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("androidx.lifecycle:lifecycle-process:2.9.4")
    compileOnly("com.squareup.okhttp3:okhttp:5.1.0")
    testImplementation("com.squareup.okhttp3:okhttp:5.1.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
}

mavenPublishing {
    configure(AndroidSingleVariantLibrary())
}
