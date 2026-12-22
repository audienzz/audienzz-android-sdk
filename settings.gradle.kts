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
        maven("https://jitpack.io")
        // Teads inApp SDK and adapter, for the optional AudienzzTeads module.
        maven("https://teads.jfrog.io/artifactory/SDKAndroid-maven-prod") {
            content { includeGroupByRegex("tv\\.teads.*") }
        }
    }
}

rootProject.name = rootProject.projectDir.name
include(
    ":Audienzz",
    ":AudienzzTeads",
    ":TestApp",
)

project(":TestApp").projectDir = File("Example/TestApp")

buildCache {
    local {
        directory = File(rootDir, "build-cache")
        removeUnusedEntriesAfterDays = 7
    }
}
