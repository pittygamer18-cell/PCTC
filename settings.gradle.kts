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
        // LibretroDroid (the built-in emulator's engine) is published on JitPack
        maven { url = uri("https://jitpack.io") }
    }
}
rootProject.name = "PCTC"
include(":app")
