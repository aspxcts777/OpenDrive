pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "OpenDrive"
include(":app")
include(":carplay-upstream")
project(":carplay-upstream").projectDir = file("integrations/carplay/upstream")
include(":carplay-adapter")
project(":carplay-adapter").projectDir = file("integrations/carplay/adapter")
include(":android-auto-upstream")
project(":android-auto-upstream").projectDir = file("integrations/android-auto/upstream")
include(":android-auto-adapter")
project(":android-auto-adapter").projectDir = file("integrations/android-auto/adapter")
