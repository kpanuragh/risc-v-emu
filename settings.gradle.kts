pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
    plugins {
        id("com.android.application") version "8.7.3"
        id("org.jetbrains.kotlin.android") version "2.1.0"
        id("org.jetbrains.kotlin.plugin.compose") version "2.1.0"
        id("org.jetbrains.kotlin.jvm") version "2.1.0"
    }
}

dependencyResolutionManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
    }
}

rootProject.name = "risc-v-emu"

include(":core")
include(":cli")

// The Android app needs the Android SDK. Skip it on machines without one
// (pass -PwithAndroid=true to force it, or -PwithAndroid=false to skip it).
val androidSdkPresent = System.getenv("ANDROID_HOME") != null ||
    System.getenv("ANDROID_SDK_ROOT") != null ||
    (file("local.properties").takeIf { it.exists() }?.readText()?.contains("sdk.dir") ?: false)
val withAndroid = (providers.gradleProperty("withAndroid").orNull?.toBoolean()) ?: androidSdkPresent
if (withAndroid) include(":app")
