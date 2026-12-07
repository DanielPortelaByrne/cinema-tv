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

rootProject.name = "Cinema"
include(":core")
// -Pcinema.desktopOnly=true leaves the Android app out, for machines without the Android SDK.
// :vr is Cinema VR, the Meta Quest app (OpenXR, arm64 only; needs the NDK).
if (providers.gradleProperty("cinema.desktopOnly").orNull != "true") { include(":app"); include(":mobile"); include(":vr") }
include(":desktop")
