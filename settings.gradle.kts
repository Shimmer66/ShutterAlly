pluginManagement {
    repositories { google(); gradlePluginPortal(); mavenCentral() }
    plugins {
        id("com.android.application") version "8.13.2"
        id("org.jetbrains.kotlin.android") version "2.2.21"
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "ai-camera"
include(":core", ":jvm-adapters", ":demo")
if (!providers.gradleProperty("sdkless").map(String::toBoolean).getOrElse(false)) include(":android-app")
