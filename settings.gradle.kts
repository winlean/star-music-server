pluginManagement {
    repositories {
        val repoCatalog = rootDir.resolve("gradle/repositories.txt").readLines()
            .map { it.substringBefore('#').trim() }
            .filter { it.contains('=') }
            .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }
        listOf("aliyun-plugins", "aliyun-public", "aliyun-google", "compose-dev", "jetbrains-cache", "google")
            .forEach { maven(repoCatalog.getValue(it)) }
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_PROJECT)
    repositories {
        mavenLocal()
        val repoCatalog = rootDir.resolve("gradle/repositories.txt").readLines()
            .map { it.substringBefore('#').trim() }
            .filter { it.contains('=') }
            .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }
        listOf("cnb-maven", "maven-central", "zxhhyj", "compose-dev", "jetbrains-cache", "google")
            .forEach { maven(repoCatalog.getValue(it)) }
    }
}

rootProject.name = "star-music-server"

include(":api")
include(":auth")
include(":billing")
include(":library")
include(":storage")
include(":maintenance")
include(":notify")
include(":server-native")
include(":admin")
