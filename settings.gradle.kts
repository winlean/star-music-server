pluginManagement {
    repositories {
        val inCi = System.getenv("GITHUB_ACTIONS") == "true"
        val repoCatalog = rootDir.resolve("gradle/repositories.txt").readLines()
            .map { it.substringBefore('#').trim() }
            .filter { it.contains('=') }
            .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }
        if (inCi) {
            google {
                content {
                    includeGroupByRegex("com\\.android.*")
                    includeGroupByRegex("com\\.google.*")
                    includeGroupByRegex("androidx.*")
                }
            }
            maven(repoCatalog.getValue("maven-central-google"))
            gradlePluginPortal()
            listOf("winlean-level", "compose-dev", "jetbrains-cache").forEach { maven(repoCatalog.getValue(it)) }
        } else {
            listOf("winlean-level", "aliyun-plugins", "aliyun-public", "aliyun-google", "compose-dev", "jetbrains-cache", "google")
                .forEach { maven(repoCatalog.getValue(it)) }
        }
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_PROJECT)
    repositories {
        val inCi = System.getenv("GITHUB_ACTIONS") == "true"
        val repoCatalog = rootDir.resolve("gradle/repositories.txt").readLines()
            .map { it.substringBefore('#').trim() }
            .filter { it.contains('=') }
            .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }
        if (inCi) {
            google {
                content {
                    includeGroupByRegex("com\\.android.*")
                    includeGroupByRegex("com\\.google.*")
                    includeGroupByRegex("androidx.*")
                }
            }
            maven(repoCatalog.getValue("maven-central-google"))
            mavenCentral()
            listOf("winlean-maven", "winlean-level", "compose-dev", "jetbrains-cache")
                .forEach { maven(repoCatalog.getValue(it)) }
        } else {
            mavenLocal()
            listOf("winlean-maven", "winlean-level", "maven-central", "zxhhyj", "compose-dev", "jetbrains-cache", "google")
                .forEach { maven(repoCatalog.getValue(it)) }
        }
    }
}

rootProject.name = "star-music-server"

enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

include(":api")
include(":auth")
include(":billing")
include(":library")
include(":storage")
include(":maintenance")
include(":notify")
include(":server-native")
include(":admin")
