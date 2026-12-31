import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Properties
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.attributes.Usage
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.api.tasks.CacheableTask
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
import org.gradle.process.ExecSpec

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
    private const val PAGE_ALIGN_RUSTFLAG = "-C link-arg=-Wl,-z,max-page-size=16384"
    private val SCRUBBED_CARGO_ENV_KEYS =
        setOf(
            "RUSTFLAGS",
            "CARGO_ENCODED_RUSTFLAGS",
            "CARGO_BUILD_RUSTFLAGS",
            "CARGO_BUILD_RUSTC",
            "CARGO_BUILD_RUSTC_WRAPPER",
            "CARGO_BUILD_RUSTC_WORKSPACE_WRAPPER",
            "CARGO_BUILD_TARGET",
            "RUSTUP_TOOLCHAIN",
            "RUSTC_WRAPPER",
            "RUSTC_WORKSPACE_WRAPPER",
        )

    data class RustToolchain(val cargo: String, val rustc: String?)

    data class AndroidTargetConfig(
        val rustTriple: String,
        val androidAbi: String,
        val upperTriple: String,
        val lowerTriple: String,
        val clang: File,
        val rustFlags: String,
    )

    // Scrub ambient Cargo/Rustup overrides that either take precedence over
    // `CARGO_TARGET_<TRIPLE>_RUSTFLAGS` (dropping 16 KB page alignment) or silently vary
    // `@CacheableTask` outputs outside declared inputs.
    fun sanitizeCargoEnv(execSpec: ExecSpec) {
        execSpec.environment.keys.removeAll { key ->
            val upper = key.uppercase()
            upper in SCRUBBED_CARGO_ENV_KEYS ||
                upper.startsWith("CARGO_PROFILE_ANDROID_FFI_") ||
                upper.startsWith("CARGO_PROFILE_RELEASE_") ||
                upper.startsWith("CARGO_PROFILE_DEV_") ||
                (upper.startsWith("CARGO_TARGET_") && upper.endsWith("_RUSTFLAGS"))
        }
    }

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
                    sanitizeCargoEnv(this)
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

    fun resolveNdkDirOrNull(
        sdkDir: File?,
        ndkHomeEnv: String?,
        ndkRootEnv: String?,
    ): File? {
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
            val trimmed = candidate.trim()
            if (trimmed.isEmpty()) continue
            val dir = File(trimmed)
            if (dir.isDirectory && dir.resolve("toolchains/llvm/prebuilt").isDirectory) {
                return dir
            }
        }
        return null
    }

    fun resolveNdkDir(
        sdkDir: File?,
        ndkHomeEnv: String?,
        ndkRootEnv: String?,
    ): File =
        resolveNdkDirOrNull(sdkDir = sdkDir, ndkHomeEnv = ndkHomeEnv, ndkRootEnv = ndkRootEnv)
            ?: throw GradleException(
                "Android NDK not found under ${sdkDir?.resolve("ndk")?.absolutePath ?: "<unset sdkDir>/ndk"} " +
                    "or ANDROID_NDK_HOME/ANDROID_NDK_ROOT."
            )

    fun readNdkRevision(ndkDir: File): String {
        val sourcePropsFile = ndkDir.resolve("source.properties")
        if (sourcePropsFile.isFile) {
            val revision =
                try {
                    Properties()
                        .apply { sourcePropsFile.inputStream().use { load(it) } }
                        .getProperty("Pkg.Revision")
                        ?.trim()
                } catch (_: Exception) {
                    null
                }
            if (!revision.isNullOrEmpty()) return revision
        }
        return ndkDir.name.ifBlank { "unset" }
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

    fun resolveAndroidTargets(
        specs: List<String>,
        prebuiltBinDir: File,
        rustFlagsByEnv: Map<String, String>,
    ): List<AndroidTargetConfig> {
        require(specs.isNotEmpty()) { "targetSpecs must not be empty" }
        return specs.map { spec ->
            val parts = spec.split(':')
            require(parts.size == 2) { "Invalid target spec '$spec'; expected '<triple>:<abi>'" }
            val rustTriple = parts[0]
            val androidAbi = parts[1]
            val clang = resolveTargetClang(prebuiltBinDir, rustTriple)
            val upperTriple = rustTriple.uppercase().replace('-', '_')
            val lowerTriple = rustTriple.replace('-', '_')
            val existingRustFlags =
                rustFlagsByEnv["CARGO_TARGET_${upperTriple}_RUSTFLAGS"].orEmpty()
            val rustFlags =
                if (existingRustFlags.isBlank()) {
                    PAGE_ALIGN_RUSTFLAG
                } else {
                    "$existingRustFlags $PAGE_ALIGN_RUSTFLAG"
                }
            AndroidTargetConfig(
                rustTriple = rustTriple,
                androidAbi = androidAbi,
                upperTriple = upperTriple,
                lowerTriple = lowerTriple,
                clang = clang,
                rustFlags = rustFlags,
            )
        }
    }
}

abstract class NdkRevisionValueSource : ValueSource<String, NdkRevisionValueSource.Parameters> {
    interface Parameters : ValueSourceParameters {
        val sdkDir: DirectoryProperty
        val ndkHomeEnv: Property<String>
        val ndkRootEnv: Property<String>
    }

    override fun obtain(): String {
        val ndkDir =
            FfiBuildHelpers.resolveNdkDirOrNull(
                sdkDir = parameters.sdkDir.orNull?.asFile,
                ndkHomeEnv = parameters.ndkHomeEnv.orNull,
                ndkRootEnv = parameters.ndkRootEnv.orNull,
            ) ?: return "unset"
        return FfiBuildHelpers.readNdkRevision(ndkDir)
    }
}

@CacheableTask
abstract class BuildHostFfiLibTask : DefaultTask() {
    @get:Inject abstract val execOperations: ExecOperations

    @get:Inject abstract val fileSystemOperations: FileSystemOperations

    @get:Internal abstract val repoRoot: DirectoryProperty

    @get:Internal abstract val cargoTargetDirEnv: Property<String>

    @get:Input abstract val hostPlatform: Property<String>

    @get:Input abstract val release: Property<Boolean>

    @get:Input abstract val debugLineTables: Property<Boolean>

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val rustSources: ConfigurableFileCollection

    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun run() {
        val root = repoRoot.get().asFile
        val targetDir = FfiBuildHelpers.resolveCargoTargetDir(root, cargoTargetDirEnv.orNull)
        val toolchain = FfiBuildHelpers.resolveRustToolchain(execOperations, root)
        val isRelease = release.get()
        val emitLineTables = isRelease && debugLineTables.get()
        val cargoArgs = buildList {
            add(toolchain.cargo)
            add("build")
            add("-p")
            add("roche-core-ffi")
            add("--lib")
            if (isRelease) add("--release")
            add("--locked")
            add("--target-dir")
            add(targetDir.absolutePath)
        }
        execOperations.exec {
            workingDir = root
            FfiBuildHelpers.sanitizeCargoEnv(this)
            commandLine(cargoArgs)
            toolchain.rustc?.let { environment("RUSTC", it) }
            if (emitLineTables) {
                environment("CARGO_PROFILE_RELEASE_DEBUG", "line-tables-only")
            }
        }
        val libName = FfiBuildHelpers.hostSharedLibName()
        val profileDir = if (isRelease) "release" else "debug"
        val builtLib = targetDir.resolve("$profileDir/$libName")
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

@CacheableTask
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
            FfiBuildHelpers.sanitizeCargoEnv(this)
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

@CacheableTask
abstract class BuildAndroidFfiLibsTask : DefaultTask() {
    @get:Inject abstract val execOperations: ExecOperations

    @get:Internal abstract val repoRoot: DirectoryProperty

    @get:Internal abstract val cargoTargetDirEnv: Property<String>

    @get:Internal abstract val sdkDir: DirectoryProperty

    @get:Internal abstract val ndkHomeEnv: Property<String>

    @get:Internal abstract val ndkRootEnv: Property<String>

    @get:Input abstract val ndkVersion: Property<String>

    @get:Input abstract val targetSpecs: ListProperty<String>

    @get:Input abstract val targetRustFlags: MapProperty<String, String>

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

        val resolvedTargets =
            FfiBuildHelpers.resolveAndroidTargets(
                specs = targetSpecs.get(),
                prebuiltBinDir = prebuiltBin,
                rustFlagsByEnv = targetRustFlags.get(),
            )
        val cargoArgs = buildList {
            add(toolchain.cargo)
            add("build")
            add("-p")
            add("roche-core-ffi")
            add("--lib")
            for (target in resolvedTargets) {
                add("--target")
                add(target.rustTriple)
            }
            add("--profile")
            add("android-ffi")
            add("--locked")
            add("--target-dir")
            add(targetDir.absolutePath)
        }

        val outDir = outputDir.get().asFile
        if (outDir.exists()) outDir.deleteRecursively()
        outDir.mkdirs()

        execOperations.exec {
            workingDir = root
            FfiBuildHelpers.sanitizeCargoEnv(this)
            commandLine(cargoArgs)
            toolchain.rustc?.let { environment("RUSTC", it) }
            for (target in resolvedTargets) {
                environment("CARGO_TARGET_${target.upperTriple}_LINKER", target.clang.absolutePath)
                environment("CARGO_TARGET_${target.upperTriple}_RUSTFLAGS", target.rustFlags)
                environment("CC_${target.lowerTriple}", target.clang.absolutePath)
                environment("AR_${target.lowerTriple}", llvmAr.absolutePath)
            }
        }

        for (target in resolvedTargets) {
            val builtSo = targetDir.resolve("${target.rustTriple}/android-ffi/libroche_core_ffi.so")
            if (!builtSo.isFile) {
                throw GradleException("Expected Android FFI library at ${builtSo.absolutePath}")
            }
            val abiDir = outDir.resolve(target.androidAbi)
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

    @get:Input @get:Optional abstract val requiredFileName: Property<String>

    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun run() {
        val src = inputDir.get().asFile
        if (!src.isDirectory || src.listFiles().isNullOrEmpty()) {
            throw GradleException("Expected non-empty directory at ${src.absolutePath}")
        }
        val required = requiredFileName.orNull?.takeIf { it.isNotEmpty() }
        if (required != null && !src.resolve(required).isFile) {
            throw GradleException("Expected prebuilt file '$required' inside ${src.absolutePath}")
        }
        fileSystemOperations.sync {
            from(src)
            into(outputDir.get().asFile)
        }
    }
}

val repoRootDir = layout.projectDirectory.dir("../..")
val rustFfiInputs =
    fileTree(repoRootDir) {
        include(
            "Cargo.toml",
            "Cargo.lock",
            "rust-toolchain.toml",
            ".cargo/**",
            "core/Cargo.toml",
            "core/build.rs",
            "core/uniffi.toml",
            "core/src/**",
            "core-ffi/Cargo.toml",
            "core-ffi/build.rs",
            "core-ffi/uniffi.toml",
            "core-ffi/src/**",
        )
    }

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
val hostPlatformProvider =
    providers.systemProperty("os.name").orElse("unknown").zip(
        providers.systemProperty("os.arch").orElse("unknown")
    ) { os, arch ->
        "$os:$arch"
    }
val uniffiBuildRoot = layout.buildDirectory.dir("generated/uniffi")

val buildHostFfiLib =
    if (prebuiltFfiRootDir == null) {
        tasks.register<BuildHostFfiLibTask>("buildHostFfiLib") {
            group = "build"
            description = "Builds host native libroche_core_ffi for bindgen and JVM unit tests."
            repoRoot.set(repoRootDir)
            cargoTargetDirEnv.set(cargoTargetDirEnvProvider)
            hostPlatform.set(hostPlatformProvider)
            release.set(false)
            debugLineTables.set(false)
            rustSources.from(rustFfiInputs)
            outputDir.set(uniffiBuildRoot.map { it.dir("hostLib") })
        }
    } else {
        null
    }

val buildBenchHostFfiLib =
    if (prebuiltFfiRootDir == null) {
        tasks.register<BuildHostFfiLibTask>("buildBenchHostFfiLib") {
            group = "build"
            description =
                "Builds release-optimized host native libroche_core_ffi with DWARF line tables for JVM benchmarks."
            repoRoot.set(repoRootDir)
            cargoTargetDirEnv.set(cargoTargetDirEnvProvider)
            hostPlatform.set(hostPlatformProvider)
            release.set(true)
            debugLineTables.set(true)
            rustSources.from(rustFfiInputs)
            outputDir.set(uniffiBuildRoot.map { it.dir("benchHostLib") })
        }
    } else {
        null
    }

val generatedKotlinDirProvider =
    if (prebuiltFfiRootDir == null) {
        tasks
            .register<GenerateUniffiBindingsTask>("generateUniffiBindings") {
                group = "build"
                description = "Generates Kotlin UniFFI bindings for roche-core-ffi."
                repoRoot.set(repoRootDir)
                cargoTargetDirEnv.set(cargoTargetDirEnvProvider)
                hostLibDir.set(checkNotNull(buildHostFfiLib).flatMap { it.outputDir })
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
                val sdkDirProvider = androidComponents.sdkComponents.sdkDirectory
                val ndkHomeProvider = providers.environmentVariable("ANDROID_NDK_HOME")
                val ndkRootProvider = providers.environmentVariable("ANDROID_NDK_ROOT")
                val androidTargetSpecs =
                    listOf(
                        "aarch64-linux-android:arm64-v8a",
                        "x86_64-linux-android:x86_64",
                    )
                repoRoot.set(repoRootDir)
                cargoTargetDirEnv.set(cargoTargetDirEnvProvider)
                sdkDir.set(sdkDirProvider)
                ndkHomeEnv.set(ndkHomeProvider)
                ndkRootEnv.set(ndkRootProvider)
                ndkVersion.set(
                    providers.of(NdkRevisionValueSource::class.java) {
                        parameters.sdkDir.set(sdkDirProvider)
                        parameters.ndkHomeEnv.set(ndkHomeProvider)
                        parameters.ndkRootEnv.set(ndkRootProvider)
                    }
                )
                targetSpecs.set(androidTargetSpecs)
                for (spec in androidTargetSpecs) {
                    val rustTriple = spec.substringBefore(':')
                    val upperTriple = rustTriple.uppercase().replace('-', '_')
                    val envName = "CARGO_TARGET_${upperTriple}_RUSTFLAGS"
                    targetRustFlags.put(
                        envName,
                        providers.environmentVariable(envName).orElse(""),
                    )
                }
                rustSources.from(rustFfiInputs)
                outputDir.set(uniffiBuildRoot.map { it.dir("jniLibs") })
            }
            .flatMap { it.outputDir }
    } else {
        null
    }

val prebuiltHostLibDir: File? = prebuiltFfiRootDir?.resolve("hostLib")
val prebuiltBenchHostLibDir: File? =
    prebuiltFfiRootDir?.resolve("benchHostLib")?.takeIf { it.isDirectory }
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

val hostFfiLibDirProvider =
    if (prebuiltHostLibDir != null) {
        tasks
            .register<SyncDirectoryTask>("syncPrebuiltHostFfiLib") {
                inputDir.fileValue(prebuiltHostLibDir)
                requiredFileName.set(FfiBuildHelpers.hostSharedLibName())
                outputDir.set(uniffiBuildRoot.map { it.dir("prebuiltHostLib") })
            }
            .flatMap { it.outputDir }
    } else {
        checkNotNull(buildHostFfiLib).flatMap { it.outputDir }
    }

val benchHostFfiLibDirProvider =
    when {
        prebuiltBenchHostLibDir != null ->
            tasks
                .register<SyncDirectoryTask>("syncPrebuiltBenchHostFfiLib") {
                    inputDir.fileValue(prebuiltBenchHostLibDir)
                    requiredFileName.set(FfiBuildHelpers.hostSharedLibName())
                    outputDir.set(uniffiBuildRoot.map { it.dir("prebuiltBenchHostLib") })
                }
                .flatMap { it.outputDir }
        prebuiltFfiRootDir != null -> hostFfiLibDirProvider
        else -> checkNotNull(buildBenchHostFfiLib).flatMap { it.outputDir }
    }

val hostFfiLibElements =
    configurations.consumable("hostFfiLibElements") {
        attributes { attribute(Usage.USAGE_ATTRIBUTE, objects.named("roche-host-ffi-lib")) }
    }

val benchHostFfiLibElements =
    configurations.consumable("benchHostFfiLibElements") {
        attributes { attribute(Usage.USAGE_ATTRIBUTE, objects.named("roche-bench-host-ffi-lib")) }
    }

artifacts {
    add(hostFfiLibElements.name, hostFfiLibDirProvider)
    add(benchHostFfiLibElements.name, benchHostFfiLibDirProvider)
}

dependencies { api(libs.jna) { artifact { type = "aar" } } }
