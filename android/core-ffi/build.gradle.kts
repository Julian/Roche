import java.io.ByteArrayOutputStream
import java.io.File
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.attributes.Usage
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations

plugins { alias(libs.plugins.android.library) }

android {
    namespace = "com.grayvines.roche.ffi"
    compileSdk { version = release(37) { minorApiLevel = 2 } }

    defaultConfig {
        minSdk = 37
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    lint {
        abortOnError = true
        warningsAsErrors = true
        disable += "NewerVersionAvailable"
        disable += "GradleDependency"
        disable += "AndroidGradlePluginVersion"
        disable += "InvalidPackage"
    }
}

private object FfiBuildHelpers {
    data class RustToolchain(val cargo: String, val rustc: String?)

    fun resolveRustToolchain(execOps: ExecOperations, repoRoot: File): RustToolchain {
        val home = System.getProperty("user.home").orEmpty()
        val cargoHome = System.getenv("CARGO_HOME").orEmpty()
        val rustupCandidates = buildList {
            add("rustup")
            if (cargoHome.isNotEmpty()) add("$cargoHome/bin/rustup")
            if (home.isNotEmpty()) add("$home/.cargo/bin/rustup")
            add("/opt/homebrew/bin/rustup")
            add("/usr/local/bin/rustup")
        }

        fun tryRustupWhich(rustupBin: String, tool: String): String? {
            val out = ByteArrayOutputStream()
            val err = ByteArrayOutputStream()
            return try {
                val result = execOps.exec {
                    workingDir = repoRoot
                    commandLine(rustupBin, "which", tool)
                    standardOutput = out
                    errorOutput = err
                    isIgnoreExitValue = true
                }
                if (result.exitValue == 0) {
                    out.toString(Charsets.UTF_8).trim().ifEmpty { null }
                } else {
                    null
                }
            } catch (_: Exception) {
                null
            }
        }

        for (rustupBin in rustupCandidates) {
            val cargo = tryRustupWhich(rustupBin, "cargo")
            if (cargo != null) {
                val rustc = tryRustupWhich(rustupBin, "rustc")
                return RustToolchain(cargo = cargo, rustc = rustc)
            }
        }
        return RustToolchain(cargo = "cargo", rustc = null)
    }

    fun resolveCargoTargetDir(repoRoot: File, cargoTargetDirEnv: String?): File {
        val raw = cargoTargetDirEnv?.trim().orEmpty()
        if (raw.isEmpty()) return repoRoot.resolve("target")
        val target = File(raw)
        return if (target.isAbsolute) target else repoRoot.resolve(raw)
    }

    fun hostSharedLibName(): String {
        val osName = System.getProperty("os.name").lowercase()
        return when {
            osName.contains("mac") || osName.contains("darwin") -> "libroche_core_ffi.dylib"
            osName.contains("win") -> "roche_core_ffi.dll"
            else -> "libroche_core_ffi.so"
        }
    }

    private fun compareVersionStrings(a: String, b: String): Int {
        val aParts = a.split('.').map { it.toIntOrNull() ?: 0 }
        val bParts = b.split('.').map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(aParts.size, bParts.size)
        for (i in 0 until maxLen) {
            val cmp = aParts.getOrElse(i) { 0 }.compareTo(bParts.getOrElse(i) { 0 })
            if (cmp != 0) return cmp
        }
        return a.compareTo(b)
    }

    fun resolveNdkDir(
        sdkDir: File?,
        ndkHomeEnv: String?,
        ndkRootEnv: String?,
    ): File {
        val sdkNdkParent = sdkDir?.resolve("ndk")
        if (sdkNdkParent != null && sdkNdkParent.isDirectory) {
            val best =
                sdkNdkParent
                    .listFiles()
                    ?.filter {
                        it.isDirectory && it.resolve("toolchains/llvm/prebuilt").isDirectory
                    }
                    ?.maxWithOrNull { a, b -> compareVersionStrings(a.name, b.name) }
            if (best != null) return best
        }
        for (candidate in listOfNotNull(ndkHomeEnv, ndkRootEnv)) {
            val dir = File(candidate)
            if (dir.isDirectory && dir.resolve("toolchains/llvm/prebuilt").isDirectory) {
                return dir
            }
        }
        throw GradleException(
            "Android NDK not found under ${sdkNdkParent?.absolutePath ?: "<unset sdkDir>/ndk"} " +
                "or ANDROID_NDK_HOME/ANDROID_NDK_ROOT."
        )
    }

    fun resolveNdkPrebuiltBinDir(ndkDir: File): File {
        val prebuiltRoot = ndkDir.resolve("toolchains/llvm/prebuilt")
        val osName = System.getProperty("os.name").lowercase()
        val preferred =
            when {
                osName.contains("mac") || osName.contains("darwin") ->
                    listOf("darwin-x86_64", "darwin-arm64")
                osName.contains("win") -> listOf("windows-x86_64")
                else -> listOf("linux-x86_64")
            }
        for (name in preferred) {
            val binDir = prebuiltRoot.resolve("$name/bin")
            if (binDir.isDirectory) return binDir
        }
        throw GradleException("NDK LLVM prebuilt bin directory not found under $prebuiltRoot")
    }

    // NDK r29 ships targets up to API 35; pick the highest available target <= minSdk (37)
    // so NDK r29 works today and future NDKs never link API 38+ symbols.
    fun resolveTargetClang(prebuiltBinDir: File, rustTriple: String): File {
        val pattern = Regex("^${Regex.escape(rustTriple)}(\\d+)-clang$")
        val match =
            prebuiltBinDir
                .listFiles()
                ?.mapNotNull { file ->
                    val api = pattern.matchEntire(file.name)?.groupValues?.get(1)?.toIntOrNull()
                    if (api != null && api in 24..37 && file.canExecute()) api to file else null
                }
                ?.maxByOrNull { it.first }
        return match?.second
            ?: throw GradleException(
                "No executable ${rustTriple}<api>-clang (API 24..37) found in $prebuiltBinDir"
            )
    }
}

abstract class BuildHostFfiLibTask : DefaultTask() {
    @get:Inject abstract val execOperations: ExecOperations

    @get:Inject abstract val fileSystemOperations: FileSystemOperations

    @get:Internal abstract val repoRoot: DirectoryProperty

    @get:Internal abstract val cargoTargetDirEnv: Property<String>

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val rustSources: ConfigurableFileCollection

    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun run() {
        val root = repoRoot.get().asFile
        val targetDir = FfiBuildHelpers.resolveCargoTargetDir(root, cargoTargetDirEnv.orNull)
        val toolchain = FfiBuildHelpers.resolveRustToolchain(execOperations, root)
        execOperations.exec {
            workingDir = root
            commandLine(
                toolchain.cargo,
                "build",
                "-p",
                "roche-core-ffi",
                "--lib",
                "--locked",
                "--target-dir",
                targetDir.absolutePath,
            )
            toolchain.rustc?.let { environment("RUSTC", it) }
        }
        val libName = FfiBuildHelpers.hostSharedLibName()
        val builtLib = targetDir.resolve("debug/$libName")
        if (!builtLib.isFile) {
            throw GradleException("Expected host FFI library at ${builtLib.absolutePath}")
        }
        val outDir = outputDir.get().asFile
        fileSystemOperations.sync {
            from(builtLib)
            into(outDir)
        }
    }
}

abstract class GenerateUniffiBindingsTask : DefaultTask() {
    @get:Inject abstract val execOperations: ExecOperations

    @get:Internal abstract val repoRoot: DirectoryProperty

    @get:Internal abstract val cargoTargetDirEnv: Property<String>

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val hostLibDir: DirectoryProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val rustSources: ConfigurableFileCollection

    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun run() {
        val root = repoRoot.get().asFile
        val targetDir = FfiBuildHelpers.resolveCargoTargetDir(root, cargoTargetDirEnv.orNull)
        val libFile = hostLibDir.get().asFile.resolve(FfiBuildHelpers.hostSharedLibName())
        if (!libFile.isFile) {
            throw GradleException("Missing host FFI library for bindgen: ${libFile.absolutePath}")
        }
        val outDir = outputDir.get().asFile
        if (outDir.exists()) outDir.deleteRecursively()
        outDir.mkdirs()

        val toolchain = FfiBuildHelpers.resolveRustToolchain(execOperations, root)
        execOperations.exec {
            workingDir = root
            commandLine(
                toolchain.cargo,
                "run",
                "-p",
                "roche-core-ffi",
                "--features",
                "bindgen",
                "--bin",
                "uniffi-bindgen",
                "--locked",
                "--target-dir",
                targetDir.absolutePath,
                "--",
                "generate",
                "--library",
                libFile.absolutePath,
                "--language",
                "kotlin",
                "--no-format",
                "--out-dir",
                outDir.absolutePath,
            )
            toolchain.rustc?.let { environment("RUSTC", it) }
        }
    }
}

abstract class BuildAndroidFfiLibsTask : DefaultTask() {
    @get:Inject abstract val execOperations: ExecOperations

    @get:Internal abstract val repoRoot: DirectoryProperty

    @get:Internal abstract val cargoTargetDirEnv: Property<String>

    @get:Internal abstract val sdkDir: DirectoryProperty

    @get:Input @get:Optional abstract val ndkHomeEnv: Property<String>

    @get:Input @get:Optional abstract val ndkRootEnv: Property<String>

    @get:Input abstract val targetSpecs: ListProperty<String>

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val rustSources: ConfigurableFileCollection

    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun run() {
        val root = repoRoot.get().asFile
        val targetDir = FfiBuildHelpers.resolveCargoTargetDir(root, cargoTargetDirEnv.orNull)
        val toolchain = FfiBuildHelpers.resolveRustToolchain(execOperations, root)
        val ndkDir =
            FfiBuildHelpers.resolveNdkDir(
                sdkDir = sdkDir.orNull?.asFile,
                ndkHomeEnv = ndkHomeEnv.orNull,
                ndkRootEnv = ndkRootEnv.orNull,
            )
        val prebuiltBin = FfiBuildHelpers.resolveNdkPrebuiltBinDir(ndkDir)
        val llvmAr = prebuiltBin.resolve("llvm-ar")
        if (!llvmAr.canExecute()) {
            throw GradleException("Expected executable llvm-ar at ${llvmAr.absolutePath}")
        }

        val outDir = outputDir.get().asFile
        if (outDir.exists()) outDir.deleteRecursively()
        outDir.mkdirs()

        for (spec in targetSpecs.get()) {
            val parts = spec.split(':')
            require(parts.size == 2) { "Invalid target spec '$spec'; expected '<triple>:<abi>'" }
            val rustTriple = parts[0]
            val androidAbi = parts[1]
            val clang = FfiBuildHelpers.resolveTargetClang(prebuiltBin, rustTriple)
            val upperTriple = rustTriple.uppercase().replace('-', '_')
            val lowerTriple = rustTriple.replace('-', '_')
            val existingRustFlags = System.getenv("CARGO_TARGET_${upperTriple}_RUSTFLAGS").orEmpty()
            val pageAlignFlag = "-C link-arg=-Wl,-z,max-page-size=16384"
            val rustFlags =
                if (existingRustFlags.isBlank()) {
                    pageAlignFlag
                } else {
                    "$existingRustFlags $pageAlignFlag"
                }

            execOperations.exec {
                workingDir = root
                commandLine(
                    toolchain.cargo,
                    "build",
                    "-p",
                    "roche-core-ffi",
                    "--lib",
                    "--target",
                    rustTriple,
                    "--profile",
                    "android-ffi",
                    "--locked",
                    "--target-dir",
                    targetDir.absolutePath,
                )
                toolchain.rustc?.let { environment("RUSTC", it) }
                environment("CARGO_TARGET_${upperTriple}_LINKER", clang.absolutePath)
                environment("CARGO_TARGET_${upperTriple}_RUSTFLAGS", rustFlags)
                environment("CC_$lowerTriple", clang.absolutePath)
                environment("AR_$lowerTriple", llvmAr.absolutePath)
            }

            val builtSo = targetDir.resolve("$rustTriple/android-ffi/libroche_core_ffi.so")
            if (!builtSo.isFile) {
                throw GradleException("Expected Android FFI library at ${builtSo.absolutePath}")
            }
            val abiDir = outDir.resolve(androidAbi)
            abiDir.mkdirs()
            builtSo.copyTo(abiDir.resolve("libroche_core_ffi.so"), overwrite = true)
        }
    }
}

abstract class SyncDirectoryTask : DefaultTask() {
    @get:Inject abstract val fileSystemOperations: FileSystemOperations

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val inputDir: DirectoryProperty

    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun run() {
        val src = inputDir.get().asFile
        if (!src.isDirectory || src.listFiles().isNullOrEmpty()) {
            throw GradleException("Expected non-empty directory at ${src.absolutePath}")
        }
        fileSystemOperations.sync {
            from(src)
            into(outputDir.get().asFile)
        }
    }
}

val repoRootDir = layout.projectDirectory.dir("../..")
val rustFfiInputs =
    files(
        repoRootDir.file("Cargo.toml"),
        repoRootDir.file("Cargo.lock"),
        repoRootDir.file("rust-toolchain.toml"),
        fileTree(repoRootDir.dir("core")) { include("Cargo.toml", "build.rs", "src/**") },
        fileTree(repoRootDir.dir("core-ffi")) {
            include("Cargo.toml", "build.rs", "uniffi.toml", "src/**")
        },
    )

val androidRootDir: File = rootProject.projectDir
val prebuiltFfiRootDir: File? =
    providers
        .gradleProperty("rochePrebuiltFfiDir")
        .orNull
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.let { raw ->
            val f = File(raw)
            if (f.isAbsolute) f else androidRootDir.resolve(raw)
        }
val cargoTargetDirEnvProvider = providers.environmentVariable("CARGO_TARGET_DIR")
val uniffiBuildRoot = layout.buildDirectory.dir("generated/uniffi")

val buildHostFfiLib =
    tasks.register<BuildHostFfiLibTask>("buildHostFfiLib") {
        group = "build"
        description = "Builds host native libroche_core_ffi for bindgen and JVM unit tests."
        repoRoot.set(repoRootDir)
        cargoTargetDirEnv.set(cargoTargetDirEnvProvider)
        rustSources.from(rustFfiInputs)
        outputDir.set(uniffiBuildRoot.map { it.dir("hostLib") })
    }

val generatedKotlinDirProvider =
    if (prebuiltFfiRootDir == null) {
        tasks
            .register<GenerateUniffiBindingsTask>("generateUniffiBindings") {
                group = "build"
                description = "Generates Kotlin UniFFI bindings for roche-core-ffi."
                repoRoot.set(repoRootDir)
                cargoTargetDirEnv.set(cargoTargetDirEnvProvider)
                hostLibDir.set(buildHostFfiLib.flatMap { it.outputDir })
                rustSources.from(rustFfiInputs)
                outputDir.set(uniffiBuildRoot.map { it.dir("kotlin") })
            }
            .flatMap { it.outputDir }
    } else {
        null
    }

val generatedJniLibsDirProvider =
    if (prebuiltFfiRootDir == null) {
        tasks
            .register<BuildAndroidFfiLibsTask>("buildAndroidFfiLibs") {
                group = "build"
                description =
                    "Cross-compiles Android arm64-v8a and x86_64 libroche_core_ffi.so via Cargo + NDK."
                repoRoot.set(repoRootDir)
                cargoTargetDirEnv.set(cargoTargetDirEnvProvider)
                sdkDir.set(androidComponents.sdkComponents.sdkDirectory)
                ndkHomeEnv.set(providers.environmentVariable("ANDROID_NDK_HOME"))
                ndkRootEnv.set(providers.environmentVariable("ANDROID_NDK_ROOT"))
                targetSpecs.set(
                    listOf(
                        "aarch64-linux-android:arm64-v8a",
                        "x86_64-linux-android:x86_64",
                    )
                )
                rustSources.from(rustFfiInputs)
                outputDir.set(uniffiBuildRoot.map { it.dir("jniLibs") })
            }
            .flatMap { it.outputDir }
    } else {
        null
    }

val prebuiltKotlinDir: File? = prebuiltFfiRootDir?.resolve("kotlin")
val prebuiltJniLibsDir: File? = prebuiltFfiRootDir?.resolve("jniLibs")

androidComponents {
    onVariants { variant ->
        val capName = variant.name.replaceFirstChar { it.uppercaseChar() }
        val syncKotlinTask =
            tasks.register<SyncDirectoryTask>("sync${capName}UniffiKotlin") {
                if (prebuiltKotlinDir != null) {
                    inputDir.fileValue(prebuiltKotlinDir)
                } else {
                    inputDir.set(checkNotNull(generatedKotlinDirProvider))
                }
            }
        variant.sources.kotlin?.addGeneratedSourceDirectory(
            syncKotlinTask,
            SyncDirectoryTask::outputDir,
        )

        val syncJniLibsTask =
            tasks.register<SyncDirectoryTask>("sync${capName}UniffiJniLibs") {
                if (prebuiltJniLibsDir != null) {
                    inputDir.fileValue(prebuiltJniLibsDir)
                } else {
                    inputDir.set(checkNotNull(generatedJniLibsDirProvider))
                }
            }
        variant.sources.jniLibs?.addGeneratedSourceDirectory(
            syncJniLibsTask,
            SyncDirectoryTask::outputDir,
        )
    }
}

val hostFfiLibElements =
    configurations.consumable("hostFfiLibElements") {
        attributes { attribute(Usage.USAGE_ATTRIBUTE, objects.named("roche-host-ffi-lib")) }
    }

artifacts { add(hostFfiLibElements.name, buildHostFfiLib.flatMap { it.outputDir }) }

dependencies { api(libs.jna) { artifact { type = "aar" } } }
