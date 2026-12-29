package com.grayvines.roche.bench

import com.grayvines.roche.data.local.RocheDatabase
import java.io.File
import kotlin.system.exitProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val DEFAULT_CACHE_DIR = ".cache/benchmarks"
private const val AUTO_CALIBRATE_TARGET_NS = 25_000_000L
private const val MAX_CALIBRATED_ITERS = 2_000
private const val JIT_WARMUP_BUDGET_NS = 150_000_000L
private const val JIT_MIN_WARMUP_CALLS = 3

internal data class AndroidBenchConfig(
    val fixture: File? = null,
    val scale: BenchScale = BenchScale.PROD,
    val cacheDir: File = File(DEFAULT_CACHE_DIR),
    val seed: Long = DEFAULT_BENCH_SEED,
    val filter: String? = null,
    val explicitIters: Int? = null,
    val smoke: Boolean = false,
    val listOnly: Boolean = false,
    val analyze: Boolean = false,
    val rebuild: Boolean = false,
    val explain: Boolean = false,
)

private data class PlannedCase(
    val kind: AndroidCaseKind,
    val iters: Int,
    val warmParity: String,
)

fun main(args: Array<String>) {
    val config = parseCliArgs(args)
    val env = MelpomeneEnv.fromSystemEnv()
    val output = runBlocking { runAndroidBench(config, env) }
    emitOutput(output, env)
    System.out.flush()
    System.err.flush()
    // Explicitly exit so Room/Coroutines background daemon executors never delay JVM termination.
    exitProcess(0)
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

    require(idx + 1 < args.size) { "$flag requires a value" }
    return applyValueFlag(cfg, flag, args[idx + 1]) to 2
}

private fun applyBooleanFlag(cfg: AndroidBenchConfig, flag: String): AndroidBenchConfig? =
    when (flag) {
        "--smoke" -> cfg.copy(smoke = true)
        "--list" -> cfg.copy(listOnly = true)
        "--analyze" -> cfg.copy(analyze = true)
        "--rebuild" -> cfg.copy(rebuild = true)
        "--explain" -> cfg.copy(explain = true)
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
        "--filter" -> cfg.copy(filter = value)
        "--iters" -> cfg.copy(explicitIters = parsePositiveIters(value))
        else -> throw IllegalArgumentException("Unknown argument: $flag")
    }

private fun parsePositiveIters(raw: String): Int {
    val parsed = raw.toIntOrNull()
    require(parsed != null && parsed >= 1) { "--iters must be >= 1" }
    return parsed
}

internal suspend fun runAndroidBench(
    config: AndroidBenchConfig,
    env: MelpomeneEnv,
): SuiteOutput {
    val effectiveFilter = env.filter ?: config.filter
    val matched =
        AndroidCaseKind.entries.filter { kind ->
            effectiveFilter == null || matchesMelpomeneFilter(effectiveFilter, kind.id)
        }
    require(matched.isNotEmpty()) {
        "No Android benchmark cases matched filter '${effectiveFilter.orEmpty()}'"
    }
    if (env.listOnly || config.listOnly) {
        return SuiteOutput(
            matched.map { kind ->
                SuiteCaseResult(id = kind.id, group = kind.group, totalNs = 0L, iters = 1)
            }
        )
    }
    val sourceDbFile =
        config.fixture
            ?: ensureCachedAndroidFixture(
                cacheDir = config.cacheDir,
                scale = config.scale,
                seed = config.seed,
                analyze = config.analyze,
                rebuild = config.rebuild,
            )
    return runBenchWithSourceDatabase(sourceDbFile, matched, config, env)
}

private suspend fun runBenchWithSourceDatabase(
    sourceDbFile: File,
    matched: List<AndroidCaseKind>,
    config: AndroidBenchConfig,
    env: MelpomeneEnv,
): SuiteOutput {
    val (scratchDir, scratchDbFile) =
        copySqliteToScratchDir(sourceDbFile, "roche-android-bench-run-")
    val roomScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    var db: RocheDatabase? = null
    try {
        val opened = openBenchRocheDatabase(scratchDbFile, roomScope)
        db = opened
        val handles =
            inspectAndroidFixtureHandles(
                dbFile = scratchDbFile,
                db = opened,
                scaleEntries = config.scale.entries,
                analyzed = config.analyze,
            )
        val ctx =
            BenchContext(
                sourceDbFile = sourceDbFile,
                db = opened,
                handles = handles,
                feedsById = opened.dao().getAllFeeds().associateBy { it.id },
            )
        if (config.explain) {
            printExplainSummariesToStderr(scratchDbFile, handles, matched)
        }
        val planned = planCases(ctx, matched, config, env)
        return executeMeasuredCases(ctx, planned, env)
    } finally {
        roomScope.coroutineContext[Job]?.cancelAndJoin()
        db?.close()
        deleteScratchDirQuietly(scratchDir)
    }
}

private suspend fun planCases(
    ctx: BenchContext,
    matched: List<AndroidCaseKind>,
    config: AndroidBenchConfig,
    env: MelpomeneEnv,
): List<PlannedCase> {
    val smoke = env.smokeOnly || config.smoke
    return matched.map { kind ->
        if (smoke) {
            PlannedCase(kind = kind, iters = 1, warmParity = "")
        } else {
            val warmOutcome = warmupCase(ctx, kind)
            val iters = resolveCaseIters(ctx, kind, config, env)
            PlannedCase(kind = kind, iters = iters, warmParity = warmOutcome.parity)
        }
    }
}

private suspend fun resolveCaseIters(
    ctx: BenchContext,
    kind: AndroidCaseKind,
    config: AndroidBenchConfig,
    env: MelpomeneEnv,
): Int {
    val locked = env.calibration[kind.id]
    return when {
        locked != null -> locked.coerceAtLeast(1)
        config.explicitIters != null -> config.explicitIters.coerceAtLeast(1)
        else -> calibrateCaseIters(ctx, kind)
    }
}

private suspend fun executeMeasuredCases(
    ctx: BenchContext,
    planned: List<PlannedCase>,
    env: MelpomeneEnv,
): SuiteOutput {
    val results = ArrayList<SuiteCaseResult>(planned.size)
    TimingFd(env.timingFd).use { timing ->
        timing.emitReady()
        for (plan in planned) {
            val (totalNs, outcome) = measureCase(ctx, plan.kind, plan.iters)
            if (plan.warmParity.isNotEmpty() && outcome.parity != plan.warmParity) {
                error(
                    "Non-deterministic parity in case '${plan.kind.id}': " +
                        "warmup='${plan.warmParity}' measured='${outcome.parity}'"
                )
            }
            val extra = buildExtraInfo(ctx.handles, outcome.resultCount)
            results.add(
                SuiteCaseResult(
                    id = plan.kind.id,
                    group = plan.kind.group,
                    totalNs = totalNs,
                    iters = plan.iters,
                    parity = outcome.parity,
                    extraInfo = extra,
                )
            )
        }
        timing.emitDone()
    }
    return SuiteOutput(results)
}

private suspend fun warmupCase(
    ctx: BenchContext,
    kind: AndroidCaseKind,
): CaseRunOutcome {
    val first = executeCaseOnce(ctx, kind)
    if (kind == AndroidCaseKind.INBOX_WINDOW_UNREAD_ALL_COLD) {
        return first
    }
    val startNs = System.nanoTime()
    var calls = 1
    while (calls < JIT_MIN_WARMUP_CALLS || System.nanoTime() - startNs < JIT_WARMUP_BUDGET_NS) {
        val next = executeCaseOnce(ctx, kind)
        check(next.parity == first.parity) {
            "Warmup parity mismatch on ${kind.id}: ${first.parity} vs ${next.parity}"
        }
        calls += 1
    }
    return first
}

private suspend fun calibrateCaseIters(ctx: BenchContext, kind: AndroidCaseKind): Int {
    if (kind == AndroidCaseKind.INBOX_WINDOW_UNREAD_ALL_COLD) {
        return 3
    }
    var n = 1
    repeat(7) {
        val (dtNs, _) = measureCase(ctx, kind, n)
        if (dtNs >= AUTO_CALIBRATE_TARGET_NS || n >= MAX_CALIBRATED_ITERS) {
            return n
        }
        val next =
            if (dtNs <= 0L) {
                n * 8
            } else {
                val scaled =
                    (n.toDouble() * AUTO_CALIBRATE_TARGET_NS.toDouble() / dtNs.toDouble()).toInt()
                scaled.coerceAtLeast(n * 2)
            }
        n = next.coerceIn(1, MAX_CALIBRATED_ITERS)
    }
    return n
}

private suspend fun measureCase(
    ctx: BenchContext,
    kind: AndroidCaseKind,
    iters: Int,
): Pair<Long, CaseRunOutcome> {
    val count = iters.coerceAtLeast(1)
    if (kind == AndroidCaseKind.INBOX_WINDOW_UNREAD_ALL_COLD) {
        return measureColdInboxWindow(ctx.sourceDbFile, count)
    }
    if (kind == AndroidCaseKind.INBOX_CONTENTION_WINDOW_VS_SUMMARY_AND_WRITE) {
        return measureContentionWindow(ctx.db, count)
    }
    var last: CaseRunOutcome? = null
    val t0 = System.nanoTime()
    repeat(count) {
        val outcome = executeCaseOnce(ctx, kind)
        blackholeSink = outcome
        last = outcome
    }
    val elapsed = (System.nanoTime() - t0).coerceAtLeast(0L)
    return elapsed to requireNotNull(last)
}

private fun buildExtraInfo(
    handles: AndroidFixtureHandles,
    resultCount: Int,
): JsonObject = buildJsonObject {
    put("scale", handles.scaleEntries)
    put("analyzed", handles.analyzed)
    put("total_entries", handles.totalEntries)
    put("feed_count", handles.feedCount)
    put("result_count", resultCount)
}

private fun emitOutput(output: SuiteOutput, env: MelpomeneEnv) {
    val outFile = env.suiteOut
    if (outFile != null) {
        writeSuiteJsonAtomic(outFile, output)
        // Strictly deterministic stdout for Melpomene stdout parity checks.
        println("cases=${output.cases.size}")
    } else if (env.isMelManaged) {
        for (item in output.cases) {
            println("${item.id}=${item.parity ?: "ok"}")
        }
        System.err.print(formatHumanTable(output))
    } else {
        print(formatHumanTable(output))
        println()
        println(output.toJsonString())
    }
}
