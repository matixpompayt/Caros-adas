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
        // biblioteka kamer USB (UVC) – AndroidUSBCamera
        maven("https://jitpack.io")
    }
}

rootProject.name = "CarOsAdas"
include(":app")
