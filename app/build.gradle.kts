import org.gradle.api.tasks.Exec

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.opendrive"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.opendrive"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.04.01")
    implementation(composeBom)

    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")

    debugImplementation("androidx.compose.ui:ui-tooling")
}

// Starter task: requires cargo-ndk, Rust Android targets, and an installed NDK.
// Run with `-PbuildRust=true` once the Android Rust toolchain is configured.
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

if (project.hasProperty("buildRust")) {
    tasks.named("preBuild") {
        dependsOn("buildRustAndroid")
    }
}