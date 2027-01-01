import com.android.build.api.dsl.ManagedVirtualDevice
import java.io.File
import org.gradle.api.DefaultTask
import org.gradle.api.attributes.Usage
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.FileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.testing.Test
import org.gradle.process.CommandLineArgumentProvider
import org.gradle.work.DisableCachingByDefault

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.room3)
    alias(libs.plugins.baselineprofile)
}

val home = providers.systemProperty("user.home")
val isMac = providers.systemProperty("os.name").map { it.startsWith("Mac") }
val xdgDataHome =
    providers
        .environmentVariable("XDG_DATA_HOME")
        .filter { it.isNotEmpty() }
        .orElse(home.map { "$it/.local/share" })
val defaultStore = isMac.flatMap { mac ->
    if (mac) {
        home.map { "$it/Library/Application Support/Roche/release.p12" }
    } else {
        xdgDataHome.map { "$it/roche/release.p12" }
    }
}
val releaseStore = providers.gradleProperty("rocheStoreFile").orElse(defaultStore).map(::file)

val versionNameFromTag =
    providers.gradleProperty("rocheVersionName").map { it.removePrefix("v") }.orElse("0.0-dev")
val commitCount =
    providers
        .exec {
            commandLine("git", "rev-list", "--count", "HEAD")
            isIgnoreExitValue = true
        }
        .standardOutput
        .asText
        .map { it.trim().toIntOrNull() ?: 1 }

fun isReleaseSigningTask(taskName: String): Boolean {
    val task = taskName.substringAfterLast(':')
    return "Release" in task &&
        !task.contains("UnitTest", ignoreCase = true) &&
        !task.contains("Lint", ignoreCase = true)
}

val wantsRelease = gradle.startParameter.taskNames.any(::isReleaseSigningTask)
val keychainPassword =
    if (wantsRelease) {
        providers
            .exec {
                commandLine(
                    "security",
                    "find-generic-password",
                    "-s",
                    "roche-release-signing",
                    "-w",
                )
                isIgnoreExitValue = true
            }
            .standardOutput
            .asText
            .map { it.trim() }
    } else {
        provider { "" }
    }
val releasePassword = providers.gradleProperty("rocheStorePassword").orElse(keychainPassword)

val isCi = providers.environmentVariable("CI").isPresent
val maxUnitTestForks =
    if (isCi) {
        Runtime.getRuntime().availableProcessors().coerceIn(2, 3)
    } else {
        (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
    }

android {
    namespace = "com.grayvines.roche"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "com.grayvines.roche"
        minSdk = 37
        targetSdk = 37
        versionName = versionNameFromTag.get()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }

    signingConfigs {
        if (releaseStore.get().exists() && wantsRelease) {
            val password = releasePassword.get()
            check(password.isNotEmpty()) {
                "${releaseStore.get()} exists but no password was found: neither the " +
                    "rocheStorePassword property nor a Keychain entry roche-release-signing."
            }
            create("release") {
                storeFile = releaseStore.get()
                storePassword = password
                keyAlias = "roche"
                keyPassword = password
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    lint {
        warningsAsErrors = true
        checkAllWarnings = true
        abortOnError = true
        checkDependencies = true
        // `:app:lintDebug` runs on every build with `checkAllWarnings`, `warningsAsErrors`, and
        // `checkDependencies`; skip implicit `lintVitalRelease` during `assembleRelease` and run
        // `:app:lintRelease` explicitly in the release-tag workflow instead.
        checkReleaseBuilds = false
        disable += "NewerVersionAvailable"
        disable += "GradleDependency"
        disable += "AndroidGradlePluginVersion"
        disable += "InvalidPackage"
    }

    testOptions {
        animationsDisabled = true
        unitTests.all {
            it.useJUnitPlatform()
            it.maxHeapSize = "512m"
            it.maxParallelForks = maxUnitTestForks
            it.testLogging {
                events("failed")
                exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            }
        }
        managedDevices {
            localDevices {
                create("pixel10ProApi37") {
                    device = "Pixel 10 Pro"
                    apiLevel = 37
                    systemImageSource = "google"
                    pageAlignment = ManagedVirtualDevice.PageAlignment.FORCE_16KB_PAGES
                }
            }
        }
    }
}

androidComponents {
    onVariants { variant -> variant.outputs.forEach { it.versionCode.set(commitCount) } }
}

room3 { schemaDirectory("$projectDir/schemas") }

kotlin {
    compilerOptions {
        allWarningsAsErrors = true
    }
}

val recordProfile = providers.gradleProperty("rocheProfile").isPresent

baselineProfile {
    automaticGenerationDuringBuild = recordProfile
    saveInSrc = !recordProfile
}

val hostFfiLibDeps = configurations.dependencyScope("hostFfiLibDeps")
val hostFfiLib =
    configurations.resolvable("hostFfiLib") {
        extendsFrom(hostFfiLibDeps.get())
        attributes { attribute(Usage.USAGE_ATTRIBUTE, objects.named("roche-host-ffi-lib")) }
    }
val benchHostFfiLib =
    configurations.resolvable("benchHostFfiLib") {
        extendsFrom(hostFfiLibDeps.get())
        attributes { attribute(Usage.USAGE_ATTRIBUTE, objects.named("roche-bench-host-ffi-lib")) }
    }

private class JnaLibraryPathProvider(
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) val libraryDirs: FileCollection
) : CommandLineArgumentProvider {
    override fun asArguments(): Iterable<String> =
        listOf("-Djna.library.path=${libraryDirs.singleFile.absolutePath}")
}

tasks.withType<Test>().configureEach {
    jvmArgumentProviders.add(JnaLibraryPathProvider(files(hostFfiLib)))
}

@DisableCachingByDefault(
    because = "Embeds machine-specific absolute classpath and JNA library paths"
)
abstract class WriteHostBenchArgfileTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.ABSOLUTE)
    abstract val runtimeClasspath: ConfigurableFileCollection

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.ABSOLUTE)
    abstract val jnaLibraryDirs: ConfigurableFileCollection

    @get:Input
    val orderedRuntimeClasspathPaths: List<String>
        get() = runtimeClasspath.files.filter { it.exists() }.map { it.absolutePath }

    @get:OutputFile abstract val outputFile: RegularFileProperty

    @TaskAction
    fun writeArgfile() {
        val out = outputFile.get().asFile
        out.parentFile.mkdirs()
        val cp = orderedRuntimeClasspathPaths.joinToString(File.pathSeparator)
        val jnaDir = jnaLibraryDirs.singleFile.absolutePath
        fun quoteArg(raw: String): String =
            "\"" + raw.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        out.writeText(
            buildString {
                appendLine("-Xmx1g")
                appendLine("-XX:+PreserveFramePointer")
                appendLine(quoteArg("-Djna.library.path=$jnaDir"))
                appendLine("-cp")
                appendLine(quoteArg(cp))
            }
        )
    }
}

val writeHostBenchClasspath =
    tasks.register<WriteHostBenchArgfileTask>("writeHostBenchClasspath") {
        group = "benchmark"
        description =
            "Writes a JVM @argfile (build/host-bench/args.txt) with the host unit-test classpath " +
                "and JNA FFI path for zero-Gradle-overhead Melpomene runs."
        outputFile.set(layout.buildDirectory.file("host-bench/args.txt"))
        jnaLibraryDirs.from(benchHostFfiLib)
    }

afterEvaluate {
    writeHostBenchClasspath.configure {
        runtimeClasspath.from(tasks.named<Test>("testDebugUnitTest").get().classpath)
    }
}

dependencies {
    implementation(project(":core-ffi"))
    add(hostFfiLibDeps.name, project(":core-ffi"))
    implementation(libs.androidx.profileinstaller)
    "baselineProfile"(project(":baselineprofile"))
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.guava)
    implementation(libs.guava)
    implementation(libs.reorderable)
    implementation(libs.telephoto.zoomable)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.datasource)
    implementation(libs.androidx.media3.datasource.okhttp)
    implementation(libs.okhttp)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.media3.common)
    implementation(libs.androidx.media3.cast)
    implementation(libs.play.services.cast.framework)
    implementation(libs.androidx.mediarouter)
    implementation(libs.room3.runtime)
    implementation(libs.sqlite.bundled)
    ksp(libs.room3.compiler)

    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.mel.suite)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.sqlite.bundled.jvm)
    testImplementation(libs.jna)

    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.compose.ui.test.junit4)
    androidTestImplementation(libs.compose.ui.test.junit4.accessibility)
    androidTestImplementation(libs.kotlinx.coroutines.test)

    constraints {
        implementation(libs.kotlinx.serialization.core)
        // Transitive pin for mediarouter and play-services-cast-framework.
        implementation(libs.androidx.fragment)
    }
    debugImplementation(libs.compose.ui.test.manifest)
}
