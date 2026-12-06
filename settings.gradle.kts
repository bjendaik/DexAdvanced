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

rootProject.name = "DeXAdvanced"
include(":app", ":core-shizuku", ":core-notifications", ":feature-spen", ":feature-display")
include(":feature-bypass", ":charging-data", ":charging-presentation")
include(":feature-dexweb", ":feature-phonemirror")
