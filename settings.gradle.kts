pluginManagement {
    repositories {
        google()
        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2") }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2") }
        mavenCentral()
    }
}

rootProject.name = "DeXAdvanced"
include(":app", ":core-shizuku", ":core-notifications", ":feature-spen", ":feature-display")
include(":feature-bypass", ":charging-data", ":charging-presentation")
include(":feature-dexweb", ":feature-phonemirror", ":feature-multimonitor")
