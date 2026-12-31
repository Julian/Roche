pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        // Google's GCS Maven Central mirror avoids transient Fastly/Sonatype blips on cold CI runs;
        // mavenCentral() remains right behind it for any brand-new artifacts not yet mirrored.
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
        gradlePluginPortal() // spotless is only published here
    }
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
    }
}

rootProject.name = "Roche"

val explicitMelSuiteDir =
    providers
        .gradleProperty("melSuiteDir")
        .orNull
        ?.trim()
        ?.takeIf { it.isNotBlank() }
        ?.let { settingsDir.resolve(it).normalize() }
val localMelSuiteDir =
    when {
        explicitMelSuiteDir != null -> {
            require(explicitMelSuiteDir.isDirectory) {
                "Configured -PmelSuiteDir does not exist: ${explicitMelSuiteDir.absolutePath}"
            }
            explicitMelSuiteDir
        }
        else ->
            listOf(
                    "../../Melpomene/adapters/kotlin",
                    "../../../../../Melpomene/adapters/kotlin",
                )
                .map { settingsDir.resolve(it).normalize() }
                .firstOrNull { it.isDirectory }
    }

if (localMelSuiteDir != null) {
    includeBuild(localMelSuiteDir)
}

include(":core-ffi")

include(":app")

include(":baselineprofile")

include(":releasesmoke")
