import org.gradle.api.tasks.Exec

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.opendrive"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.opendrive"
        minSdk = 29
        targetSdk = 35

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

// Starter task: requires cargo-ndk, Rust Android targets, and an installed NDK.
// Adjust NDK/toolchain configuration for your machine before building.
val rustDirectory = rootProject.file("core")
val nativeLibraries = layout.projectDirectory
    .dir("src/main/jniLibs").asFile

tasks.register<Exec>("buildRustAndroid") {
    workingDir = rustDirectory
    commandLine(
        "cargo", "ndk",
        "-t", "arm64-v8a",
        "-t", "armeabi-v7a",
        "-o", nativeLibraries.absolutePath,
        "build", "--release"
    )
}

tasks.named("preBuild") {
    dependsOn("buildRustAndroid")
}
