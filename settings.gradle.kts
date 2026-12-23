pluginManagement {
    repositories {
        // Google hosts AGP/AndroidX, Maven Central covers most libraries, and
        // Gradle Plugin Portal provides the Kotlin Android plugin (2.0.21),
        // so the combination guarantees plugin resolution without third-party
        // repositories or group filtering.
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
        maven(url = "https://jitpack.io")
        maven(url = "https://pkgs.dev.azure.com/MicrosoftDeviceSDK/DuoSDK-Public/_packaging/Duo-SDK-Feed/maven/v1") {
            content { includeGroup("com.microsoft.device.display") }
        }
    }
}

rootProject.name = "lami-android"
include(":app")
include(":geniex-bridge")
include(":geniex-engine")
include(":remo-test")
include(":infrared")
include(":denken-keyboard")
include(":sva-adb")
