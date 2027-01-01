// AGP 9 has built-in Kotlin. This classpath entry upgrades its bundled Kotlin
// Gradle plugin; do not apply org.jetbrains.kotlin.android anywhere.
buildscript {
    dependencies {
        classpath(libs.kotlin.gradle.plugin)
    }
}

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.android.test) apply false
    alias(libs.plugins.baselineprofile) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.room3) apply false
    alias(libs.plugins.spotless)
    alias(libs.plugins.detekt)
}

spotless {
    kotlin {
        target("app/src/**/*.kt", "baselineprofile/src/**/*.kt", "releasesmoke/src/**/*.kt")
        ktfmt(libs.versions.ktfmt.get()).kotlinlangStyle()
    }
    kotlinGradle {
        target(
            "*.gradle.kts",
            "app/*.gradle.kts",
            "baselineprofile/*.gradle.kts",
            "core-ffi/*.gradle.kts",
            "releasesmoke/*.gradle.kts",
        )
        ktfmt(libs.versions.ktfmt.get()).kotlinlangStyle()
    }
}

detekt {
    source.setFrom("app/src", "baselineprofile/src", "releasesmoke/src")
    config.setFrom("config/detekt/detekt.yml")
    buildUponDefaultConfig = true
    allRules = true
    parallel = true
}

tasks.register("prefetchDependencies") {
    group = "verification"
    description =
        "Resolves Gradle plugins and project dependency artifacts so cold CI runs can retry downloads before running checks."
    notCompatibleWithConfigurationCache(
        "Resolves all project configurations for cold-cache dependency prefetching"
    )
    doLast {
        allprojects.forEach { proj ->
            proj.configurations
                .filter { it.isCanBeResolved }
                .forEach { cfg -> cfg.incoming.artifactView { lenient(true) }.files.files }
        }
    }
}

// `./gradlew preflight`: what CI's checks job runs, formatted first rather than checked, for a
// pass before committing. The git hooks stay fast and run none of this.
tasks.register("preflight") {
    group = "verification"
    description =
        "Formats, then runs detekt, lint, unit tests, and test/release builds, as before a commit."
    dependsOn(
        "spotlessApply",
        "detekt",
        ":app:lintDebug",
        ":app:testDebugUnitTest",
        ":app:writeHostBenchClasspath",
        ":app:compileDebugAndroidTestKotlin",
        ":baselineprofile:compileNonMinifiedReleaseKotlin",
        ":releasesmoke:compileReleaseKotlin",
        ":app:assembleRelease",
    )
}

tasks.named("detekt") { mustRunAfter("spotlessApply") }
