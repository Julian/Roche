package com.grayvines.roche.core

import java.time.Instant
import java.util.Locale

internal const val MAX_HLC_WALL_MS = 999_999_999_999_999L
internal const val MAX_HLC_COUNTER = 0xFFFF
internal const val MAX_CLOCK_DRIFT_MS = 3_600_000L

private const val WALL_WIDTH = 15
private const val COUNTER_WIDTH = 4
private const val MIN_HLC_LENGTH = WALL_WIDTH + 1 + COUNTER_WIDTH + 2
private const val SECOND_DASH_INDEX = WALL_WIDTH + 1 + COUNTER_WIDTH
private const val MAX_NODE_ID_CHARS = 64
private const val HEX_RADIX = 16

internal class HlcClock(
    rawNodeId: String,
    initial: String? = null,
) {
    private val nodeId: String = sanitizeHlcNodeId(rawNodeId)
    private var last: HlcTimestamp? = HlcTimestamp.parse(initial)

    fun current(): HlcTimestamp? = last

    fun tick(nowMs: Long = System.currentTimeMillis()): HlcTimestamp {
        val phys = nowMs.coerceIn(0L, MAX_HLC_WALL_MS)
        val prev = last
        val next =
            when {
                prev == null || phys > prev.wallMs -> HlcTimestamp.create(phys, 0, nodeId)
                prev.counter < MAX_HLC_COUNTER ->
                    HlcTimestamp.create(prev.wallMs, prev.counter + 1, nodeId)
                prev.wallMs < MAX_HLC_WALL_MS -> HlcTimestamp.create(prev.wallMs + 1L, 0, nodeId)
                else -> HlcTimestamp.create(MAX_HLC_WALL_MS, MAX_HLC_COUNTER, nodeId)
            }
        last = next
        return next
    }

    fun witness(
        remote: HlcTimestamp,
        nowMs: Long = System.currentTimeMillis(),
    ): HlcTimestamp {
        val phys = nowMs.coerceIn(0L, MAX_HLC_WALL_MS)
        val maxAllowedWall = computeMaxAllowedWall(phys)
        val clampedRemote = remote.clampForDrift(nowMs)
        val remMs = clampedRemote.wallMs
        val remCounter = clampedRemote.counter
        val prev = last
        val next =
            if (prev == null) {
                witnessWithoutPrevious(phys, maxAllowedWall, remMs, remCounter)
            } else {
                witnessWithPrevious(phys, maxAllowedWall, prev, remMs, remCounter)
            }
        last = next
        return next
    }

    fun witnessStr(
        remoteRaw: String?,
        nowMs: Long = System.currentTimeMillis(),
    ): HlcTimestamp {
        val parsed = HlcTimestamp.parse(remoteRaw)
        return if (parsed != null) witness(parsed, nowMs) else tick(nowMs)
    }

    private fun witnessWithoutPrevious(
        phys: Long,
        maxAllowedWall: Long,
        remMs: Long,
        remCounter: Int,
    ): HlcTimestamp =
        when {
            phys > remMs -> HlcTimestamp.create(phys, 0, nodeId)
            remCounter < MAX_HLC_COUNTER -> HlcTimestamp.create(remMs, remCounter + 1, nodeId)
            else -> advanceCappedOnCounterOverflow(remMs, maxAllowedWall)
        }

    private fun witnessWithPrevious(
        phys: Long,
        maxAllowedWall: Long,
        prev: HlcTimestamp,
        remMs: Long,
        remCounter: Int,
    ): HlcTimestamp {
        val prevWall = minOf(prev.wallMs, maxAllowedWall)
        val prevCounter = if (prev.wallMs > maxAllowedWall) 0 else prev.counter
        val maxWall = maxOf(phys, prevWall, remMs)
        val rawCounter =
            when {
                maxWall == prevWall && maxWall == remMs -> maxOf(prevCounter, remCounter) + 1
                maxWall == prevWall -> prevCounter + 1
                maxWall == remMs -> remCounter + 1
                else -> 0
            }
        return if (rawCounter <= MAX_HLC_COUNTER) {
            HlcTimestamp.create(maxWall, rawCounter, nodeId)
        } else {
            advanceCappedOnCounterOverflow(maxWall, maxAllowedWall)
        }
    }

    private fun advanceCappedOnCounterOverflow(wallMs: Long, maxAllowedWall: Long): HlcTimestamp {
        val advancedWall = if (wallMs < MAX_HLC_WALL_MS) wallMs + 1L else MAX_HLC_WALL_MS
        val advancedCounter = if (wallMs < MAX_HLC_WALL_MS) 0 else MAX_HLC_COUNTER
        return if (advancedWall > maxAllowedWall) {
            HlcTimestamp.create(maxAllowedWall, MAX_HLC_COUNTER, nodeId)
        } else {
            HlcTimestamp.create(advancedWall, advancedCounter, nodeId)
        }
    }
}

internal fun computeMaxAllowedWall(phys: Long): Long =
    if (phys > MAX_HLC_WALL_MS - MAX_CLOCK_DRIFT_MS) {
        MAX_HLC_WALL_MS
    } else {
        phys + MAX_CLOCK_DRIFT_MS
    }

@Suppress("DataClassContainsFunctions")
data class HlcTimestamp(
    val wallMs: Long,
    val counter: Int,
    val nodeId: String,
) : Comparable<HlcTimestamp> {

    fun encode(): String = "%015d-%04x-%s".format(Locale.US, wallMs, counter, nodeId)

    fun clampForDrift(nowMs: Long = System.currentTimeMillis()): HlcTimestamp {
        val phys = nowMs.coerceIn(0L, MAX_HLC_WALL_MS)
        val maxAllowedWall = computeMaxAllowedWall(phys)
        val clampedWall = wallMs.coerceIn(0L, MAX_HLC_WALL_MS)
        return if (clampedWall > maxAllowedWall) {
            create(maxAllowedWall, 0, nodeId)
        } else {
            create(clampedWall, counter, nodeId)
        }
    }

    override fun toString(): String = encode()

    override fun compareTo(other: HlcTimestamp): Int {
        val wallCmp = wallMs.compareTo(other.wallMs)
        if (wallCmp != 0) return wallCmp
        val counterCmp = counter.compareTo(other.counter)
        return if (counterCmp != 0) counterCmp else nodeId.compareTo(other.nodeId)
    }

    companion object {
        fun create(wallMs: Long, counter: Int, rawNodeId: String): HlcTimestamp =
            HlcTimestamp(
                wallMs = wallMs.coerceIn(0L, MAX_HLC_WALL_MS),
                counter = counter.coerceIn(0, MAX_HLC_COUNTER),
                nodeId = sanitizeHlcNodeId(rawNodeId),
            )

        fun fromInstant(instant: Instant, nodeId: String): HlcTimestamp =
            create(instant.toEpochMilli(), 0, nodeId)

        fun fromIsoOrEpoch(rawIso: String?, nodeId: String): HlcTimestamp {
            val ms = parseIsoInstant(rawIso)?.toEpochMilli() ?: 0L
            return create(ms, 0, nodeId)
        }

        fun parse(raw: String?): HlcTimestamp? {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.length < MIN_HLC_LENGTH) return null
            val hasSeparators = trimmed[WALL_WIDTH] == '-' && trimmed[SECOND_DASH_INDEX] == '-'
            if (!hasSeparators) return null

            val wallStr = trimmed.substring(0, WALL_WIDTH)
            val wallMs = if (wallStr.all { it in '0'..'9' }) wallStr.toLongOrNull() else null
            val counterStr = trimmed.substring(WALL_WIDTH + 1, SECOND_DASH_INDEX)
            val counter =
                if (counterStr.all { it in '0'..'9' || it in 'a'..'f' }) {
                    counterStr.toIntOrNull(HEX_RADIX)
                } else {
                    null
                }
            val nodeId = trimmed.substring(SECOND_DASH_INDEX + 1).trim()
            val validNodeId =
                nodeId.isNotEmpty() &&
                    nodeId.length <= MAX_NODE_ID_CHARS &&
                    nodeId.all(::isValidHlcNodeChar)
            return if (wallMs != null && counter != null && validNodeId) {
                HlcTimestamp(wallMs = wallMs, counter = counter, nodeId = nodeId)
            } else {
                null
            }
        }

        internal fun sanitizeNodeId(raw: String): String {
            val filtered = buildString {
                for (ch in raw.trim()) {
                    if (isValidHlcNodeChar(ch)) {
                        append(ch)
                        if (length >= MAX_NODE_ID_CHARS) break
                    }
                }
            }
            return filtered.ifEmpty { "peer" }
        }

        private fun isValidHlcNodeChar(ch: Char): Boolean =
            ch in 'a'..'z' ||
                ch in 'A'..'Z' ||
                ch in '0'..'9' ||
                ch == '-' ||
                ch == '_' ||
                ch == '.' ||
                ch == ':'
    }
}

internal fun sanitizeHlcNodeId(raw: String): String = HlcTimestamp.sanitizeNodeId(raw)

internal fun compareHlc(a: String?, b: String?): Int {
    val parsedA = HlcTimestamp.parse(a)
    val parsedB = HlcTimestamp.parse(b)
    return when {
        parsedA != null && parsedB != null -> parsedA.compareTo(parsedB)
        parsedA != null -> 1
        parsedB != null -> -1
        else -> a.orEmpty().compareTo(b.orEmpty())
    }
}

internal fun maxHlc(a: String?, b: String?): String =
    if (compareHlc(a, b) >= 0) a.orEmpty() else b.orEmpty()

internal fun resolveOrSynthesizeHlc(
    rawHlc: String?,
    fallbackIso: String?,
    nowIso: String,
    peerId: String,
    nowMs: Long = System.currentTimeMillis(),
): String {
    val parsed = HlcTimestamp.parse(rawHlc)
    val ts =
        parsed
            ?: run {
                val fallbackMs =
                    parseIsoInstant(fallbackIso)?.toEpochMilli()
                        ?: parseIsoInstant(nowIso)?.toEpochMilli()
                        ?: nowMs
                HlcTimestamp.create(fallbackMs, 0, peerId)
            }
    return ts.clampForDrift(nowMs).encode()
}
