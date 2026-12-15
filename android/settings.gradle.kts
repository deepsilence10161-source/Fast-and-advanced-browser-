pluginManagement {
    repositories {
        google()
        // GitHub-hosted runners share a rate-limited Maven Central IP range.
        if (System.getenv("CI") == "true") maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2/") }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // GitHub-hosted runners share a rate-limited Maven Central IP range.
        if (System.getenv("CI") == "true") maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2/") }
        mavenCentral()
    }
}

rootProject.name = "GFBrowser"
include(":app")
