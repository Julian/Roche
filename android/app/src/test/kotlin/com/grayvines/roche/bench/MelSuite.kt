package com.grayvines.roche.bench

// Zero-dependency Melpomene Worker Protocol v1 adapter for Kotlin / JVM.
//
// Drop this single file into a Kotlin/JVM benchmark module (add a `package ...` declaration
// at the top when using from a named package) and compose cases directly:
//   fun main() {
//       MelSuite().apply {
//           case("solve_42") {
//               MelSuite.RunOut(parity = "ok", diagnostics = mapOf("nodes" to 42))
//           }
//       }.runMain()
//   }
//
// For lazy fixture initialization (skipping heavy setup on `--list` or filtered runs),
// untimed per-iteration / per-round hooks, or native Kotlin `suspend` functions (e.g. inside
// `runBlocking`), use `MelSuite.runMainSuspendWith` and `caseTimed`:
//   runBlocking {
//       MelSuite.runMainSuspendWith { init, suite ->
//           if (init.isList) {
//               suite.caseMeta("db[cold]")
//               return@runMainSuspendWith
//           }
//           suite.caseTimed("db[cold]") { ctx ->
//               ctx.measureEach(setup = { resetCache() }) { queryDb() }
//           }
//       }
//   }

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

private const val PROTOCOL_VERSION = 1
private const val DEFAULT_JIT_MIN_ITERS = 2_000
private const val MIN_TIMING_FD = 3
private const val HEX_RADIX = 16
private const val UNICODE_ESCAPE_LEN = 4
private const val CONTROL_CHAR_LIMIT = 0x20
private const val MAX_DIAGNOSTICS_BYTES = 16_384
private const val MAX_JSON_DEPTH = 64
private const val TRUE_LITERAL_LEN = 4
private const val FALSE_LITERAL_LEN = 5
private const val NULL_LITERAL_LEN = 4

class MelSuite(private val runtime: RuntimeOpts = RuntimeOpts()) {
    enum class Phase {
        WARM,
        CALIBRATE,
        MEASURE,
        SMOKE;

        internal companion object {
            fun fromWire(raw: String?): Phase =
                when (raw) {
                    "warm" -> WARM
                    "calibrate" -> CALIBRATE
                    "smoke" -> SMOKE
                    else -> MEASURE
                }
        }
    }

    enum class InitMode {
        BENCH,
        LIST,
        SMOKE;

        internal companion object {
            fun fromWire(raw: String?): InitMode =
                when (raw) {
                    "list" -> LIST
                    "smoke" -> SMOKE
                    else -> BENCH
                }
        }
    }

    data class InitCtx(
        val mode: InitMode,
        val filter: String?,
        val jit: Boolean,
        val seed: Long,
    ) {
        val isList: Boolean
            get() = mode == InitMode.LIST

        val isSmoke: Boolean
            get() = mode == InitMode.SMOKE

        fun selected(id: String): Boolean = filter == null || matchesFilter(filter, id)
    }

    data class RuntimeOpts(
        val jit: Boolean = true,
        val jitMinIters: Int? = DEFAULT_JIT_MIN_ITERS,
        val jitLoopIters: Int? = null,
        val minWarmIters: Int? = null,
        val minWarmMs: Int? = null,
    )

    data class CaseOpts(
        val group: String? = null,
        val cold: Boolean = false,
        val iters: Int? = null,
        val minIters: Int? = null,
        val maxIters: Int? = null,
        val warmupIters: Int? = null,
        val maxWarmupMs: Int? = null,
        val rounds: Int? = null,
        val targetMs: Int? = null,
        val extraInfo: Map<String, Any?>? = null,
        val diagnostics: Map<String, Any?>? = null,
    )

    data class RunOut(
        val parity: Any? = null,
        val extraInfo: Map<String, Any?>? = null,
        val diagnostics: Map<String, Any?>? = null,
    )

    data class TimedOut(val totalNs: Long, val out: RunOut)

    class RunCtx(
        val id: String,
        val iters: Int,
        val phase: Phase,
        val round: Int?,
    ) {
        init {
            require(iters >= 1) { "iters must be >= 1, got $iters" }
        }

        suspend fun measure(body: suspend (Int) -> RunOut): TimedOut {
            var last = RunOut()
            val t0 = System.nanoTime()
            var i = 0
            while (i < iters) {
                last = body(i)
                blackholeSink = last
                i += 1
            }
            val totalNs = (System.nanoTime() - t0).coerceAtLeast(0L)
            return TimedOut(totalNs = totalNs, out = last)
        }

        suspend fun <S> measureEach(
            setup: suspend (Int) -> S,
            teardown: suspend (S) -> Unit = {},
            body: suspend (S) -> RunOut,
        ): TimedOut {
            var totalNs = 0L
            var last = RunOut()
            var i = 0
            while (i < iters) {
                val state = setup(i)
                try {
                    val t0 = System.nanoTime()
                    val out = body(state)
                    blackholeSink = out
                    totalNs += (System.nanoTime() - t0).coerceAtLeast(0L)
                    last = out
                } finally {
                    teardown(state)
                }
                i += 1
            }
            return TimedOut(totalNs = totalNs, out = last)
        }
    }

    private data class Entry(
        val id: String,
        val group: String,
        val skipped: String?,
        val opts: CaseOpts,
        val body: (suspend (RunCtx) -> TimedOut)?,
    )

    private val entries = mutableListOf<Entry>()
    private val seen = mutableSetOf<String>()

    fun case(
        id: String,
        opts: CaseOpts = CaseOpts(),
        body: suspend () -> RunOut,
    ) {
        caseTimed(id, opts) { ctx -> ctx.measure { body() } }
    }

    fun caseTimed(
        id: String,
        opts: CaseOpts = CaseOpts(),
        body: suspend (RunCtx) -> TimedOut,
    ) {
        addEntry(id = id, opts = opts, skipped = null, body = body)
    }

    fun caseMeta(id: String, opts: CaseOpts = CaseOpts()) {
        addEntry(id = id, opts = opts, skipped = null, body = null)
    }

    fun skip(
        id: String,
        reason: String = "skipped",
        opts: CaseOpts = CaseOpts(),
    ) {
        addEntry(id = id, opts = opts, skipped = reason.ifEmpty { "skipped" }, body = null)
    }

    private fun addEntry(
        id: String,
        opts: CaseOpts,
        skipped: String?,
        body: (suspend (RunCtx) -> TimedOut)?,
    ) {
        require(id.isNotBlank()) { "suite case id must be non-blank" }
        require(seen.add(id)) { "duplicate suite case id: $id" }
        entries.add(
            Entry(
                id = id,
                group = opts.group ?: defaultGroup(id),
                skipped = skipped,
                opts = opts,
                body = body,
            )
        )
    }

    suspend fun runMainSuspend() {
        var used = false
        driveWorkerSuspend {
            check(!used) { "duplicate init command" }
            used = true
            this
        }
    }

    fun runMain() {
        runSyncSuspend { runMainSuspend() }
    }

    internal fun buildInitReply(): Map<String, Any?> {
        val casesJson = entries.map(::entryToInitMap)
        val capabilities =
            if (File("/dev/fd").isDirectory) listOf("gc", "timing_fd") else listOf("gc")
        val runtimeMap =
            buildMap<String, Any?> {
                put("jit", runtime.jit)
                runtime.jitMinIters?.let { put("jit_min_iters", it) }
                runtime.jitLoopIters?.let { put("jit_loop_iters", it) }
                runtime.minWarmIters?.let { put("min_warm_iters", it) }
                runtime.minWarmMs?.let { put("min_warm_ms", it) }
            }
        return mapOf(
            "protocol" to PROTOCOL_VERSION,
            "cases" to casesJson,
            "capabilities" to capabilities,
            "runtime" to runtimeMap,
        )
    }

    internal suspend fun executeRun(line: String, timingFd: MelTimingFd): Map<String, Any?> {
        val idxLong = MelJson.extractLong(line, "idx") ?: error("missing idx")
        val itersLong = MelJson.extractLong(line, "iters") ?: error("missing iters")
        require(idxLong in 0L until entries.size.toLong()) { "case idx out of range: $idxLong" }
        require(itersLong >= 1L && itersLong <= Int.MAX_VALUE.toLong()) {
            "invalid iters: $itersLong"
        }
        val entry = entries[idxLong.toInt()]
        val fn = entry.body ?: error("cannot run skipped or metadata-only case '${entry.id}'")
        val phase = Phase.fromWire(MelJson.extractString(line, "phase"))
        val round = MelJson.extractLong(line, "round")?.toInt()
        if (phase == Phase.MEASURE) {
            timingFd.emitReady()
        }
        val ctx = RunCtx(id = entry.id, iters = itersLong.toInt(), phase = phase, round = round)
        val timed = fn(ctx)
        require(timed.totalNs >= 0L) { "totalNs must be >= 0, got ${timed.totalNs}" }
        timed.out.diagnostics?.let(::validateDiagnosticsSize)
        return buildMap {
            put("iters", itersLong)
            put("total_ns", timed.totalNs)
            timed.out.parity?.let { put("parity", it) }
            (timed.out.extraInfo ?: entry.opts.extraInfo)?.let { put("extra_info", it) }
            timed.out.diagnostics?.let { put("diagnostics", it) }
        }
    }

    companion object {
        @Volatile internal var blackholeSink: Any? = null

        fun blackhole(value: Any?) {
            blackholeSink = value
        }

        suspend fun runMainSuspendWith(
            runtime: RuntimeOpts = RuntimeOpts(),
            setup: suspend (InitCtx, MelSuite) -> Unit,
        ) {
            var initialized = false
            driveWorkerSuspend { initCtx ->
                check(!initialized) { "duplicate init command" }
                initialized = true
                MelSuite(runtime).also { suite -> setup(initCtx, suite) }
            }
        }

        fun runMainWith(
            runtime: RuntimeOpts = RuntimeOpts(),
            setup: (InitCtx, MelSuite) -> Unit,
        ) {
            runSyncSuspend { runMainSuspendWith(runtime) { init, suite -> setup(init, suite) } }
        }

        fun matchesFilter(pattern: String, target: String): Boolean {
            val (pos, neg) = parseFilterClauses(pattern)
            val low = target.lowercase(Locale.US)
            val posOk = pos.isEmpty() || pos.any { clause -> clause.all { term -> term in low } }
            val negOk = neg.none { term -> term in low }
            return posOk && negOk
        }

        private fun entryToInitMap(entry: Entry): Map<String, Any?> = buildMap {
            put("id", entry.id)
            put("group", entry.group)
            entry.skipped?.let { put("skipped", it) }
            if (entry.opts.cold) put("cold", true)
            entry.opts.iters?.let { put("iters", it) }
            entry.opts.minIters?.let { put("min_iters", it) }
            entry.opts.maxIters?.let { put("max_iters", it) }
            entry.opts.warmupIters?.let { put("warmup_iters", it) }
            entry.opts.maxWarmupMs?.let { put("max_warmup_ms", it) }
            entry.opts.rounds?.let { put("rounds", it) }
            entry.opts.targetMs?.let { put("target_ms", it) }
            entry.opts.extraInfo?.let { put("extra_info", it) }
            entry.opts.diagnostics?.let { diag ->
                validateDiagnosticsSize(diag)
                put("diagnostics", diag)
            }
        }
    }
}

private fun validateDiagnosticsSize(diagnostics: Map<String, Any?>) {
    val bytes = MelJson.encode(diagnostics).toByteArray(StandardCharsets.UTF_8).size
    require(bytes <= MAX_DIAGNOSTICS_BYTES) {
        "diagnostics JSON exceeds maximum size of $MAX_DIAGNOSTICS_BYTES bytes (got $bytes)"
    }
}

private suspend fun driveWorkerSuspend(onInit: suspend (MelSuite.InitCtx) -> MelSuite) {
    val protoOut: PrintStream = System.out
    protoOut.flush()
    // Redirect user `println(...)` calls to stderr so JSONL replies on real stdout stay clean.
    System.setOut(System.err)
    val reader = BufferedReader(InputStreamReader(System.`in`, StandardCharsets.UTF_8))
    val writer = BufferedWriter(OutputStreamWriter(protoOut, StandardCharsets.UTF_8))
    val timingFd = MelTimingFd.fromEnv()
    var suite: MelSuite? = null
    try {
        var keepRunning = true
        while (keepRunning) {
            val raw = reader.readLine()
            if (raw == null) {
                keepRunning = false
            } else {
                val line = raw.trim()
                if (line.isNotEmpty()) {
                    val outcome =
                        dispatchWorkerLine(
                            line = line,
                            currentSuite = suite,
                            timingFd = timingFd,
                            writer = writer,
                            onInit = onInit,
                        )
                    suite = outcome.suite
                    keepRunning = outcome.keepRunning
                }
            }
        }
    } finally {
        try {
            closeTimingAndFlushQuietly(timingFd, writer)
        } finally {
            System.setOut(protoOut)
        }
    }
}

private fun closeTimingAndFlushQuietly(timingFd: MelTimingFd, writer: BufferedWriter) {
    try {
        timingFd.close()
    } finally {
        try {
            writer.flush()
        } catch (_: IOException) {
            // Ignore broken-pipe flush errors during teardown so stdout is always restored.
        }
    }
}

private data class DispatchOutcome(val suite: MelSuite?, val keepRunning: Boolean)

@Suppress("ExplicitGarbageCollectionCall")
private fun requestWorkerGc() {
    System.gc()
}

@Suppress("TooGenericExceptionCaught")
private suspend fun dispatchWorkerLine(
    line: String,
    currentSuite: MelSuite?,
    timingFd: MelTimingFd,
    writer: BufferedWriter,
    onInit: suspend (MelSuite.InitCtx) -> MelSuite,
): DispatchOutcome {
    return try {
        require(MelJson.validateObject(line)) { "malformed JSON request" }
        when (val cmd = MelJson.extractString(line, "cmd")) {
            "init" -> {
                val built = onInit(parseInitCtx(line))
                writeJsonLine(writer, MelJson.encode(built.buildInitReply()))
                DispatchOutcome(suite = built, keepRunning = true)
            }
            "gc" -> {
                requestWorkerGc()
                writeJsonLine(writer, """{"ok":true}""")
                DispatchOutcome(suite = currentSuite, keepRunning = true)
            }
            "run" -> {
                val active = checkNotNull(currentSuite) { "received 'run' before 'init'" }
                val reply = active.executeRun(line, timingFd)
                writeJsonLine(writer, MelJson.encode(reply))
                DispatchOutcome(suite = active, keepRunning = true)
            }
            "quit" -> {
                timingFd.emitDone()
                DispatchOutcome(suite = currentSuite, keepRunning = false)
            }
            else -> {
                error("unknown worker command: $cmd")
            }
        }
    } catch (err: Throwable) {
        val msg = err.message?.takeIf { it.isNotBlank() } ?: err::class.java.simpleName
        try {
            writeJsonLine(writer, MelJson.encode(mapOf("ok" to false, "error" to msg)))
        } catch (_: IOException) {
            // Preserve the original failure when stdout is already closed.
        }
        throw err
    }
}

private fun parseInitCtx(line: String): MelSuite.InitCtx {
    val mode = MelSuite.InitMode.fromWire(MelJson.extractString(line, "mode"))
    val filter = MelJson.extractString(line, "filter")?.trim()?.takeIf { it.isNotEmpty() }
    val jit = MelJson.extractBoolean(line, "jit") ?: false
    val seed = MelJson.extractLong(line, "seed") ?: 1L
    return MelSuite.InitCtx(mode = mode, filter = filter, jit = jit, seed = seed)
}

private fun writeJsonLine(writer: BufferedWriter, payload: String) {
    writer.write(payload)
    writer.newLine()
    writer.flush()
}

private fun defaultGroup(id: String): String {
    var best = id.length
    for (sep in listOf("[", "::")) {
        val idx = id.indexOf(sep)
        if (idx in 1 until best) best = idx
    }
    return if (best < id.length) id.substring(0, best) else id
}

private fun parseFilterClauses(pattern: String): Pair<List<List<String>>, List<String>> {
    val pos = ArrayList<List<String>>()
    val neg = ArrayList<String>()
    for (rawPart in pattern.split(',')) {
        val part = rawPart.trim()
        if (part.isEmpty()) continue
        if (part.startsWith('!')) {
            val term = part.drop(1).trim().lowercase(Locale.US)
            if (term.isNotEmpty()) neg.add(term)
        } else {
            val subs =
                part.split('+').map { it.trim().lowercase(Locale.US) }.filter { it.isNotEmpty() }
            if (subs.isNotEmpty()) pos.add(subs)
        }
    }
    return pos to neg
}

private fun runSyncSuspend(block: suspend () -> Unit) {
    val latch = CountDownLatch(1)
    val outcome = AtomicReference<Result<Unit>>()
    block.startCoroutine(
        object : Continuation<Unit> {
            override val context: CoroutineContext = EmptyCoroutineContext

            override fun resumeWith(result: Result<Unit>) {
                outcome.set(result)
                latch.countDown()
            }
        }
    )
    latch.await()
    outcome.get().getOrThrow()
}

internal class MelTimingFd(private val fd: Int?) : AutoCloseable {
    private var stream: FileOutputStream? = null
    private var sentReady = false
    private var sentDone = false
    private var disabled = false

    fun emitReady() {
        if (sentReady || disabled || fd == null) return
        if (writeSignal(fd, "READY\n")) {
            sentReady = true
        } else {
            disabled = true
        }
    }

    fun emitDone() {
        val targetFd = fd ?: return
        if (!sentReady || sentDone || disabled) return
        try {
            writeSignal(targetFd, "DONE\n")
        } finally {
            sentDone = true
            closeStreamQuietly()
        }
    }

    override fun close() {
        emitDone()
        closeStreamQuietly()
    }

    private fun writeSignal(targetFd: Int, payload: String): Boolean =
        try {
            val out = stream ?: FileOutputStream("/dev/fd/$targetFd", true).also { stream = it }
            out.write(payload.toByteArray(StandardCharsets.US_ASCII))
            out.flush()
            true
        } catch (_: IOException) {
            disabled = true
            closeStreamQuietly()
            false
        }

    private fun closeStreamQuietly() {
        val open = stream ?: return
        stream = null
        try {
            open.close()
        } catch (_: IOException) {
            // Ignore close failures during timing pipe teardown.
        }
    }

    companion object {
        fun fromEnv(): MelTimingFd {
            val raw = System.getenv("MEL_TIMING_FD")?.trim().orEmpty()
            val fd = raw.toIntOrNull()?.takeIf { it >= MIN_TIMING_FD }
            return MelTimingFd(fd)
        }
    }
}

internal object MelJson {
    fun encode(value: Any?): String =
        when (value) {
            null -> "null"
            is Boolean,
            is Int,
            is Long,
            is Short,
            is Byte -> value.toString()
            is Double -> encodeFiniteNumber(value.isFinite(), value)
            is Float -> encodeFiniteNumber(value.isFinite(), value)
            is String -> escapeString(value)
            is Iterable<*> -> value.joinToString(",", "[", "]") { encode(it) }
            is Array<*> -> value.joinToString(",", "[", "]") { encode(it) }
            is Map<*, *> -> encodeMap(value)
            else -> encodePrimitiveArrayOrFallback(value)
        }

    private fun encodeFiniteNumber(finite: Boolean, value: Number): String {
        require(finite) { "non-finite floating-point value in JSON output: $value" }
        return value.toString()
    }

    private fun encodeMap(map: Map<*, *>): String =
        map.entries.joinToString(",", "{", "}") { (k, v) ->
            "${escapeString(k.toString())}:${encode(v)}"
        }

    private fun encodePrimitiveArrayOrFallback(value: Any): String =
        when (value) {
            is IntArray -> value.joinToString(",", "[", "]")
            is LongArray -> value.joinToString(",", "[", "]")
            is DoubleArray -> value.joinToString(",", "[", "]") { encode(it) }
            is FloatArray -> value.joinToString(",", "[", "]") { encode(it) }
            is BooleanArray -> value.joinToString(",", "[", "]")
            is ShortArray -> value.joinToString(",", "[", "]")
            is ByteArray -> value.joinToString(",", "[", "]")
            else -> escapeString(value.toString())
        }

    private fun escapeString(s: String): String =
        buildString(s.length + 2) {
            append('"')
            for (ch in s) {
                appendEscapedChar(ch)
            }
            append('"')
        }

    private fun StringBuilder.appendEscapedChar(ch: Char) {
        when (ch) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else ->
                if (ch.code < CONTROL_CHAR_LIMIT) {
                    append("\\u")
                        .append(ch.code.toString(HEX_RADIX).padStart(UNICODE_ESCAPE_LEN, '0'))
                } else {
                    append(ch)
                }
        }
    }

    fun validateObject(line: String): Boolean {
        val start = skipWs(line, 0)
        if (start >= line.length || line[start] != '{') return false
        val end = skipObject(line, start, 0) ?: return false
        return skipWs(line, end) == line.length
    }

    fun extractString(line: String, key: String): String? {
        val start = findFieldValueStart(line, key) ?: return null
        return parseStringAt(line, start)?.first
    }

    fun extractLong(line: String, key: String): Long? {
        val start = findFieldValueStart(line, key) ?: return null
        val end = scanIntegerEnd(line, start) ?: return null
        return line.substring(start, end).toLongOrNull()
    }

    fun extractBoolean(line: String, key: String): Boolean? {
        val start = findFieldValueStart(line, key) ?: return null
        return when {
            matchesLiteral(line, start, "true", TRUE_LITERAL_LEN) -> true
            matchesLiteral(line, start, "false", FALSE_LITERAL_LEN) -> false
            else -> null
        }
    }

    private fun scanIntegerEnd(s: String, start: Int): Int? {
        var i = start
        if (i < s.length && s[i] == '-') i += 1
        val digitStart = i
        while (i < s.length && s[i] in '0'..'9') i += 1
        val digitCount = i - digitStart
        val hasLeadingZero = digitCount > 1 && s[digitStart] == '0'
        return if (digitCount == 0 || hasLeadingZero || !isValueBoundary(s, i)) null else i
    }

    private fun matchesLiteral(s: String, start: Int, lit: String, len: Int): Boolean =
        s.startsWith(lit, startIndex = start) && isValueBoundary(s, start + len)

    private fun isValueBoundary(s: String, idx: Int): Boolean =
        idx >= s.length || isDelimiterChar(s[idx]) || isJsonWs(s[idx])

    private fun isDelimiterChar(c: Char): Boolean = c == ',' || c == '}' || c == ']'

    private fun skipWs(s: String, start: Int): Int {
        var i = start
        while (i < s.length && isJsonWs(s[i])) i += 1
        return i
    }

    private fun isJsonWs(c: Char): Boolean = c == ' ' || c == '\t' || c == '\r' || c == '\n'

    private fun isAsciiHexDigit(c: Char): Boolean = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

    private fun parseStringAt(s: String, start: Int): Pair<String, Int>? {
        if (start >= s.length || s[start] != '"') return null
        var i = start + 1
        val sb = StringBuilder()
        var found: Pair<String, Int>? = null
        var failed = false
        while (i < s.length && found == null && !failed) {
            val ch = s[i]
            i += 1
            if (ch == '"') {
                found = sb.toString() to i
            } else if (ch == '\\') {
                val next = decodeEscape(s, i, sb)
                if (next == null) failed = true else i = next
            } else if (ch.code < CONTROL_CHAR_LIMIT) {
                failed = true
            } else {
                sb.append(ch)
            }
        }
        return found
    }

    private fun decodeEscape(s: String, idx: Int, sb: StringBuilder): Int? {
        if (idx >= s.length) return null
        val esc = s[idx]
        if (esc == 'u') return decodeUnicodeEscape(s, idx + 1, sb)
        val decoded = decodeSimpleEscape(esc) ?: return null
        sb.append(decoded)
        return idx + 1
    }

    private fun decodeUnicodeEscape(s: String, hexStart: Int, sb: StringBuilder): Int? {
        val end = hexStart + UNICODE_ESCAPE_LEN
        if (end > s.length) return null
        var validHex = true
        for (idx in hexStart until end) {
            if (!isAsciiHexDigit(s[idx])) validHex = false
        }
        if (!validHex) return null
        val cp = s.substring(hexStart, end).toInt(HEX_RADIX)
        sb.append(Char(cp))
        return end
    }

    private fun decodeSimpleEscape(esc: Char): Char? =
        when (esc) {
            '"' -> '"'
            '\\' -> '\\'
            '/' -> '/'
            'b' -> '\b'
            'f' -> '\u000C'
            'n' -> '\n'
            'r' -> '\r'
            't' -> '\t'
            else -> null
        }

    private fun matchLiteralEnd(s: String, start: Int, lit: String, len: Int): Int? =
        if (matchesLiteral(s, start, lit, len)) start + len else null

    private fun skipValue(s: String, start: Int, depth: Int): Int? {
        if (depth > MAX_JSON_DEPTH) return null
        val i = skipWs(s, start)
        if (i >= s.length) return null
        return when (s[i]) {
            '"' -> parseStringAt(s, i)?.second
            '{' -> skipObject(s, i, depth)
            '[' -> skipArray(s, i, depth)
            't' -> matchLiteralEnd(s, i, "true", TRUE_LITERAL_LEN)
            'f' -> matchLiteralEnd(s, i, "false", FALSE_LITERAL_LEN)
            'n' -> matchLiteralEnd(s, i, "null", NULL_LITERAL_LEN)
            else -> skipNumber(s, i)
        }
    }

    private fun advanceContainer(s: String, afterVal: Int, closeChar: Char): Int? {
        val sep = skipWs(s, afterVal)
        if (sep >= s.length) return null
        return when (s[sep]) {
            closeChar -> -(sep + 1)
            ',' -> skipWs(s, sep + 1).takeIf { it < s.length && s[it] != closeChar }
            else -> null
        }
    }

    private fun skipObject(s: String, start: Int, depth: Int): Int? {
        var i = skipWs(s, start + 1)
        if (i < s.length && s[i] == '}') return i + 1
        var endIdx: Int? = null
        var failed = false
        while (endIdx == null && !failed) {
            val header = parseObjectFieldHeader(s, i)
            val afterVal = header?.let { skipValue(s, it.second, depth + 1) }
            val step = afterVal?.let { advanceContainer(s, it, '}') }
            if (step == null) {
                failed = true
            } else if (step < 0) {
                endIdx = -step
            } else {
                i = step
            }
        }
        return endIdx
    }

    private fun skipArray(s: String, start: Int, depth: Int): Int? {
        var i = skipWs(s, start + 1)
        if (i < s.length && s[i] == ']') return i + 1
        var endIdx: Int? = null
        var failed = false
        while (endIdx == null && !failed) {
            val afterVal = skipValue(s, i, depth + 1)
            val step = afterVal?.let { advanceContainer(s, it, ']') }
            if (step == null) {
                failed = true
            } else if (step < 0) {
                endIdx = -step
            } else {
                i = step
            }
        }
        return endIdx
    }

    private fun skipNumber(s: String, start: Int): Int? {
        var i = scanNumberIntPart(s, start) ?: return null
        if (i < s.length && s[i] == '.') {
            i = scanDigitsRequired(s, i + 1) ?: return null
        }
        if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
            var exp = i + 1
            if (exp < s.length && (s[exp] == '+' || s[exp] == '-')) exp += 1
            i = scanDigitsRequired(s, exp) ?: return null
        }
        return if (isValueBoundary(s, i)) i else null
    }

    private fun scanNumberIntPart(s: String, start: Int): Int? {
        var i = start
        if (i < s.length && s[i] == '-') i += 1
        if (i >= s.length) return null
        val ch = s[i]
        return if (ch == '0') {
            i + 1
        } else if (ch in '1'..'9') {
            scanDigitsRequired(s, i)
        } else {
            null
        }
    }

    private fun scanDigitsRequired(s: String, start: Int): Int? {
        var i = start
        while (i < s.length && s[i] in '0'..'9') i += 1
        return if (i > start) i else null
    }

    private fun parseObjectFieldHeader(line: String, start: Int): Pair<String, Int>? {
        val (key, afterKey) = parseStringAt(line, start) ?: return null
        val colon = skipWs(line, afterKey)
        if (colon >= line.length || line[colon] != ':') return null
        return key to skipWs(line, colon + 1)
    }

    private fun advancePastFieldValue(line: String, valStart: Int): Int? {
        val afterVal = skipValue(line, valStart, 1) ?: return null
        val next = skipWs(line, afterVal)
        if (next >= line.length) return null
        return when (line[next]) {
            ',' -> skipWs(line, next + 1).takeIf { it < line.length && line[it] != '}' }
            '}' -> next
            else -> null
        }
    }

    private fun findFieldValueStart(line: String, targetKey: String): Int? {
        var i = skipWs(line, 0)
        if (i >= line.length || line[i] != '{') return null
        i = skipWs(line, i + 1)
        var found: Int? = null
        while (found == null && i in line.indices && line[i] != '}') {
            val header = parseObjectFieldHeader(line, i)
            if (header == null) {
                i = line.length
            } else if (header.first == targetKey) {
                found = header.second
            } else {
                i = advancePastFieldValue(line, header.second) ?: line.length
            }
        }
        return found
    }
}
