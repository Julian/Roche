package com.grayvines.roche.bench

import com.grayvines.melpomene.MelSuite
import com.grayvines.roche.data.local.RocheDatabase
import java.io.File
import java.io.Reader
import java.io.Writer
import kotlin.system.exitProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking

private const val DEFAULT_CACHE_DIR = ".cache/benchmarks"
private const val DEFAULT_TARGET_MS = 25
private const val COLD_WINDOW_ITERS = 3
private const val COLD_WINDOW_WARMUP_ITERS = 1
private const val JVM_JIT_MIN_ITERS = 2_000
private const val JVM_JIT_LOOP_ITERS = 1_000
private val VALUE_FLAGS = setOf("--fixture", "--scale", "--cache-dir", "--seed")

internal data class AndroidBenchConfig(
    val fixture: File? = null,
    val scale: BenchScale = BenchScale.PROD,
    val cacheDir: File = File(DEFAULT_CACHE_DIR),
    val seed: Long = DEFAULT_BENCH_SEED,
    val analyze: Boolean = false,
    val rebuild: Boolean = false,
)

internal class AndroidBenchSession(
    val scratchDir: File,
    val roomScope: CoroutineScope,
    val db: RocheDatabase,
    val ctx: BenchContext,
    val explainByKind: Map<AndroidCaseKind, String>,
) {
    suspend fun close() {
        closeBenchResources(roomScope, db, scratchDir)
    }
}

@Suppress("TooGenericExceptionCaught")
fun main(args: Array<String>) {
    val exitCode =
        try {
            val config = parseCliArgs(args)
            runBlocking { runAndroidBenchWorker(config) }
            0
        } catch (err: Throwable) {
            val msg = err.message?.takeIf { it.isNotBlank() } ?: err::class.java.simpleName
            System.err.println("roche-android-bench error: $msg")
            1
        } finally {
            System.out.flush()
            System.err.flush()
        }
    // Explicitly exit so Room/Coroutines background daemon executors never delay JVM termination.
    exitProcess(exitCode)
}

internal fun parseCliArgs(args: Array<String>): AndroidBenchConfig {
    var cfg = AndroidBenchConfig()
    var idx = 0
    while (idx < args.size) {
        val (nextCfg, consumed) = applyCliArg(cfg, args, idx)
        cfg = nextCfg
        idx += consumed
    }
    return cfg
}

private fun applyCliArg(
    cfg: AndroidBenchConfig,
    args: Array<String>,
    idx: Int,
): Pair<AndroidBenchConfig, Int> {
    val flag = args[idx]
    val flagUpdated = applyBooleanFlag(cfg, flag)
    if (flagUpdated != null) return flagUpdated to 1

    require(flag in VALUE_FLAGS) { "Unknown argument: $flag" }
    require(idx + 1 < args.size) { "$flag requires a value" }
    return applyValueFlag(cfg, flag, args[idx + 1]) to 2
}

private fun applyBooleanFlag(cfg: AndroidBenchConfig, flag: String): AndroidBenchConfig? =
    when (flag) {
        "--analyze" -> cfg.copy(analyze = true)
        "--rebuild" -> cfg.copy(rebuild = true)
        else -> null
    }

private fun applyValueFlag(
    cfg: AndroidBenchConfig,
    flag: String,
    value: String,
): AndroidBenchConfig =
    when (flag) {
        "--fixture" -> cfg.copy(fixture = File(value))
        "--scale" -> cfg.copy(scale = BenchScale.parse(value))
        "--cache-dir" -> cfg.copy(cacheDir = File(value))
        "--seed" -> cfg.copy(seed = value.toLong())
        else -> throw IllegalArgumentException("Unknown argument: $flag")
    }

internal suspend fun runAndroidBenchWorker(config: AndroidBenchConfig) {
    runAndroidBenchSession(config) { runtime, setup ->
        MelSuite.runMainSuspendWith(runtime = runtime, setup = setup)
    }
}

internal suspend fun runAndroidBenchWorker(
    config: AndroidBenchConfig,
    input: Reader,
    output: Writer,
) {
    runAndroidBenchSession(config) { runtime, setup ->
        MelSuite.runSuspendWith(input = input, output = output, runtime = runtime, setup = setup)
    }
}

private suspend fun runAndroidBenchSession(
    config: AndroidBenchConfig,
    driver: suspend (MelSuite.RuntimeOpts, suspend (MelSuite.InitCtx, MelSuite) -> Unit) -> Unit,
) {
    var session: AndroidBenchSession? = null
    val runtime =
        MelSuite.RuntimeOpts(
            jit = true,
            jitMinIters = JVM_JIT_MIN_ITERS,
            jitLoopIters = JVM_JIT_LOOP_ITERS,
        )
    try {
        driver(runtime) { init, suite ->
            if (init.isList) {
                registerAndroidCaseMetas(suite)
            } else if (AndroidCaseKind.entries.any { init.selected(it.id) }) {
                val opened = openAndroidBenchSession(config)
                session = opened
                registerAndroidCases(init, suite, opened)
            }
        }
    } finally {
        session?.close()
    }
}

internal suspend fun openAndroidBenchSession(config: AndroidBenchConfig): AndroidBenchSession {
    val sourceDbFile =
        config.fixture
            ?: ensureCachedAndroidFixture(
                cacheDir = config.cacheDir,
                scale = config.scale,
                seed = config.seed,
                analyze = config.analyze,
                rebuild = config.rebuild,
            )
    val (scratchDir, scratchDbFile) =
        copySqliteToScratchDir(sourceDbFile, "roche-android-bench-run-")
    val roomScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    var openedDb: RocheDatabase? = null
    var completed = false
    try {
        val db = openBenchRocheDatabase(scratchDbFile, roomScope)
        openedDb = db
        val handles =
            inspectAndroidFixtureHandles(
                dbFile = scratchDbFile,
                db = db,
                scaleEntries = config.scale.entries,
                analyzed = config.analyze,
            )
        val ctx =
            BenchContext(
                sourceDbFile = sourceDbFile,
                db = db,
                handles = handles,
                feedsById = db.dao().getAllFeeds().associateBy { it.id },
            )
        val explainByKind = collectExplainSummaries(scratchDbFile, handles)
        completed = true
        return AndroidBenchSession(
            scratchDir = scratchDir,
            roomScope = roomScope,
            db = db,
            ctx = ctx,
            explainByKind = explainByKind,
        )
    } finally {
        if (!completed) {
            closeBenchResources(roomScope, openedDb, scratchDir)
        }
    }
}

internal fun registerAndroidCaseMetas(suite: MelSuite) {
    for (kind in AndroidCaseKind.entries) {
        suite.caseMeta(kind.id, baseCaseOpts(kind, analyzed = null, explain = null))
    }
}

internal fun registerAndroidCases(
    init: MelSuite.InitCtx,
    suite: MelSuite,
    session: AndroidBenchSession,
) {
    val ctx = session.ctx
    for (kind in AndroidCaseKind.entries) {
        if (!init.selected(kind.id)) continue
        val opts =
            baseCaseOpts(
                kind,
                analyzed = if (kind.usesDb) ctx.handles.analyzed else null,
                explain = session.explainByKind[kind],
            )
        when (kind) {
            AndroidCaseKind.INBOX_WINDOW_UNREAD_ALL_COLD ->
                suite.caseTimed(kind.id, opts) { runCtx ->
                    measureColdInboxWindow(runCtx, ctx.sourceDbFile, ctx.handles)
                }
            AndroidCaseKind.INBOX_CONTENTION_WINDOW_VS_SUMMARY_AND_WRITE ->
                suite.caseTimed(kind.id, opts) { runCtx ->
                    measureContentionWindow(runCtx, ctx.db, ctx.handles)
                }
            else ->
                suite.caseTimed(kind.id, opts) { runCtx ->
                    runCtx.measureThen(finish = { it.toRunOut(ctx.handles) }) {
                        executeCaseOnce(ctx, kind)
                    }
                }
        }
    }
}

private fun baseCaseOpts(
    kind: AndroidCaseKind,
    analyzed: Boolean?,
    explain: String?,
): MelSuite.CaseOpts {
    val diagnostics =
        buildMap<String, Any?> {
                analyzed?.let { put("analyzed", it) }
                explain?.let { put("explain", it) }
            }
            .takeIf { it.isNotEmpty() }
    return if (kind == AndroidCaseKind.INBOX_WINDOW_UNREAD_ALL_COLD) {
        MelSuite.CaseOpts(
            group = kind.group,
            cold = true,
            iters = COLD_WINDOW_ITERS,
            warmupIters = COLD_WINDOW_WARMUP_ITERS,
            rounds = 1,
            diagnostics = diagnostics,
        )
    } else {
        MelSuite.CaseOpts(
            group = kind.group,
            targetMs = DEFAULT_TARGET_MS,
            diagnostics = diagnostics,
        )
    }
}
