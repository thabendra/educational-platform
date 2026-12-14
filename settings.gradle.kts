// SPARTA root build (PLT-01).
// Includes the shared libraries under libs/ and every <name>-service folder that has no
// settings file of its own. A service that still has its own settings.gradle.kts is a
// standalone build from before PLT-01 and joins here when its own spec moves it onto
// the sparta.java-service plugin.
pluginManagement {
    includeBuild("build-logic")
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        mavenCentral()
    }
}

rootProject.name = "sparta"

rootDir.resolve("libs").listFiles()
    ?.filter { it.isDirectory && it.resolve("build.gradle.kts").isFile }
    ?.sortedBy { it.name }
    ?.forEach { include(":libs:${it.name}") }

rootDir.listFiles()
    ?.filter {
        it.isDirectory && it.name.endsWith("-service") &&
            it.resolve("build.gradle.kts").isFile && !it.resolve("settings.gradle.kts").exists()
    }
    ?.sortedBy { it.name }
    ?.forEach { include(":${it.name}") }
