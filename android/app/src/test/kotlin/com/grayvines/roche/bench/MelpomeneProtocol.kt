package com.grayvines.roche.bench

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

private val prettyJson = Json { prettyPrint = true }

internal data class MelpomeneEnv(
    val suiteOut: File? = null,
    val filter: String? = null,
    val calibration: Map<String, Int> = emptyMap(),
    val listOnly: Boolean = false,
    val smokeOnly: Boolean = false,
    val isJit: Boolean = false,
    val timingFd: Int? = null,
) {
    val isMelManaged: Boolean
        get() = suiteOut != null || timingFd != null

    companion object {
        fun fromSystemEnv(envReader: (String) -> String? = System::getenv): MelpomeneEnv {
            val suiteOut = nonEmpty(envReader("MEL_SUITE_OUT"))?.let(::File)
            val filter = nonEmpty(envReader("MEL_SUITE_FILTER"))
            val listOnly = nonEmpty(envReader("MEL_SUITE_LIST")) == "1"
            val smokeOnly = nonEmpty(envReader("MEL_SUITE_SMOKE")) == "1"
            val isJit = nonEmpty(envReader("MEL_SUITE_JIT")) == "1"
            val timingFd = nonEmpty(envReader("MEL_TIMING_FD"))?.toIntOrNull()?.takeIf { it >= 3 }
            val calPath = nonEmpty(envReader("MEL_SUITE_CALIBRATION"))
            val calibration =
                if (calPath != null) {
                    parseCalibrationJson(File(calPath).readText(StandardCharsets.UTF_8))
                } else {
                    emptyMap()
                }
            return MelpomeneEnv(
                suiteOut = suiteOut,
                filter = filter,
                calibration = calibration,
                listOnly = listOnly,
                smokeOnly = smokeOnly,
                isJit = isJit,
                timingFd = timingFd,
            )
        }

        private fun nonEmpty(raw: String?): String? = raw?.trim()?.takeIf { it.isNotEmpty() }
    }
}

internal fun parseCalibrationJson(raw: String): Map<String, Int> {
    val parsed = Json.parseToJsonElement(raw).jsonObject
    val out = LinkedHashMap<String, Int>(parsed.size)
    for ((key, value) in parsed) {
        val prim = value as? JsonPrimitive
        val num = prim?.longOrNull
        require(num != null && num >= 1L && num <= Int.MAX_VALUE.toLong()) {
            "Invalid calibration iters for case '$key': $value"
        }
        out[key.trim()] = num.toInt()
    }
    return out
}

internal fun matchesMelpomeneFilter(pattern: String, target: String): Boolean {
    val (pos, neg) = parseFilterClauses(pattern)
    val low = target.lowercase(Locale.US)
    val posOk = pos.isEmpty() || pos.any { clause -> clause.all { term -> term in low } }
    val negOk = neg.none { term -> term in low }
    return posOk && negOk
}

private fun parseFilterClauses(pattern: String): Pair<List<List<String>>, List<String>> {
    val pos = ArrayList<List<String>>()
    val neg = ArrayList<String>()
    for (rawPart in pattern.split(',')) {
        val part = rawPart.trim()
        if (part.isEmpty()) continue
        if (part.startsWith('!')) {
            val term = part.drop(1).trim().lowercase(Locale.US)
            if (term.isNotEmpty()) {
                neg.add(term)
            }
        } else {
            val subs =
                part.split('+').map { it.trim().lowercase(Locale.US) }.filter { it.isNotEmpty() }
            if (subs.isNotEmpty()) {
                pos.add(subs)
            }
        }
    }
    return pos to neg
}

internal class TimingFd(private val fd: Int?) : AutoCloseable {
    private var stream: FileOutputStream? = null
    private var sentReady = false
    private var sentDone = false

    fun emitReady() {
        if (sentReady || fd == null) return
        if (writeSignal(fd, "READY\n")) {
            sentReady = true
        }
    }

    fun emitDone() {
        if (!sentReady || sentDone || fd == null) return
        try {
            writeSignal(fd, "DONE\n")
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
            // Ignore closed/unavailable timing pipe outside Melpomene.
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
}

internal data class SuiteCaseResult(
    val id: String,
    val group: String,
    val totalNs: Long? = null,
    val iters: Int? = null,
    val parity: String? = null,
    val extraInfo: JsonObject? = null,
    val skipped: String? = null,
) {
    fun toJsonObject(): JsonObject = buildJsonObject {
        put("id", id)
        put("group", group)
        if (skipped != null) {
            put("skipped", skipped)
        } else {
            put("total_ns", totalNs ?: 0L)
            put("iters", iters ?: 1)
            parity?.let { put("parity", it) }
            extraInfo?.let { put("extra_info", it) }
        }
    }
}

internal data class SuiteOutput(val cases: List<SuiteCaseResult>) {
    fun toJsonString(): String {
        val root = buildJsonObject {
            put("cases", buildJsonArray { cases.forEach { add(it.toJsonObject()) } })
        }
        return prettyJson.encodeToString(JsonElement.serializer(), root)
    }
}

internal fun writeSuiteJsonAtomic(dest: File, output: SuiteOutput) {
    dest.parentFile?.mkdirs()
    val pid = ProcessHandle.current().pid()
    val tmp = File(dest.parentFile ?: File("."), ".${dest.name}.$pid.tmp")
    val payload = output.toJsonString()
    try {
        tmp.writeText(payload, StandardCharsets.UTF_8)
        try {
            Files.move(
                tmp.toPath(),
                dest.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: IOException) {
            Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    } catch (err: IOException) {
        tmp.delete()
        throw err
    }
}

internal fun formatHumanTable(output: SuiteOutput): String = buildString {
    appendLine(
        String.format(Locale.US, "%-44s %12s %8s  %s", "CASE", "MS / ITER", "ITERS", "PARITY")
    )
    appendLine("-".repeat(92))
    for (item in output.cases) {
        if (item.skipped != null) {
            appendLine(
                String.format(
                    Locale.US,
                    "%-44s %12s %8d  SKIPPED (%s)",
                    item.id,
                    "-",
                    0,
                    item.skipped,
                )
            )
        } else {
            val iters = (item.iters ?: 1).coerceAtLeast(1)
            val totalNs = item.totalNs ?: 0L
            val msPerIter = totalNs.toDouble() / iters.toDouble() / 1_000_000.0
            appendLine(
                String.format(
                    Locale.US,
                    "%-44s %12.3f %8d  %s",
                    item.id,
                    msPerIter,
                    iters,
                    item.parity ?: "-",
                )
            )
        }
    }
}

internal class Fnv1a64 {
    private var state: ULong = 0xcbf29ce484222325uL

    fun updateBytes(bytes: ByteArray) {
        for (b in bytes) {
            state = (state xor b.toUByte().toULong()) * 0x0100000001b3uL
        }
    }

    fun updateString(value: String) {
        updateBytes(value.toByteArray(StandardCharsets.UTF_8))
        state = (state xor 0xffuL) * 0x0100000001b3uL
    }

    fun updateLong(value: Long) {
        var x = value.toULong()
        repeat(8) {
            state = (state xor (x and 0xffuL)) * 0x0100000001b3uL
            x = x shr 8
        }
    }

    fun updateInt(value: Int) {
        updateLong(value.toLong())
    }

    fun finishHex(): String = state.toString(16).padStart(16, '0')
}
