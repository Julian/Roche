package com.grayvines.roche.core

import java.time.Instant
import java.util.Arrays
import uniffi.roche_core.HlcTimestamp as CoreHlcTimestamp
import uniffi.roche_core_ffi.hlcCompare
import uniffi.roche_core_ffi.hlcCreate
import uniffi.roche_core_ffi.hlcEncode
import uniffi.roche_core_ffi.hlcMax
import uniffi.roche_core_ffi.hlcParse
import uniffi.roche_core_ffi.hlcResolveOrSynthesize
import uniffi.roche_core_ffi.hlcWitnessBatch

internal const val MAX_HLC_WALL_MS = 999_999_999_999_999L
internal const val MAX_HLC_COUNTER = 0xFFFF
internal const val MAX_CLOCK_DRIFT_MS = 3_600_000L

internal class HlcClock(
    private val rawNodeId: String,
    initial: String? = null,
) {
    private var lastEncoded: String? = HlcTimestamp.parse(initial)?.encode()

    @Synchronized
    fun tick(nowMs: Long = System.currentTimeMillis()): HlcTimestamp =
        advance(remoteHlcs = emptyList(), nowMs = nowMs)

    @Synchronized
    fun witness(
        remote: HlcTimestamp,
        nowMs: Long = System.currentTimeMillis(),
    ): HlcTimestamp {
        val normalizedRemote =
            HlcTimestamp.create(remote.wallMs, remote.counter, remote.nodeId).encode()
        return advance(remoteHlcs = listOf(normalizedRemote), nowMs = nowMs)
    }

    private fun advance(remoteHlcs: List<String>, nowMs: Long): HlcTimestamp {
        val encoded =
            hlcWitnessBatch(
                last = lastEncoded,
                nodeId = rawNodeId,
                remoteHlcs = remoteHlcs,
                nowMs = nowMs,
            )
        val next = checkNotNull(HlcTimestamp.parse(encoded)) { "Invalid HLC from core: $encoded" }
        lastEncoded = encoded
        return next
    }
}

data class HlcTimestamp(
    val wallMs: Long,
    val counter: Int,
    val nodeId: String,
) : Comparable<HlcTimestamp> {

    fun encode(): String = hlcEncode(toCore())

    override fun toString(): String = encode()

    override fun compareTo(other: HlcTimestamp): Int =
        wallMs.compareTo(other.wallMs).takeIf { it != 0 }
            ?: counter
                .coerceIn(0, MAX_HLC_COUNTER)
                .compareTo(other.counter.coerceIn(0, MAX_HLC_COUNTER))
                .takeIf { it != 0 }
            ?: if (nodeId == other.nodeId) {
                0
            } else {
                Arrays.compareUnsigned(
                    nodeId.toByteArray(Charsets.UTF_8),
                    other.nodeId.toByteArray(Charsets.UTF_8),
                )
            }

    companion object {
        fun create(wallMs: Long, counter: Int, rawNodeId: String): HlcTimestamp =
            hlcCreate(wallMs, counter, rawNodeId).toDomain()

        fun fromInstant(instant: Instant, nodeId: String): HlcTimestamp =
            create(instant.toSafeEpochMilli(), 0, nodeId)

        fun fromIsoOrEpoch(rawIso: String?, nodeId: String): HlcTimestamp {
            val ms = parseIsoInstant(rawIso)?.toSafeEpochMilli() ?: 0L
            return create(ms, 0, nodeId)
        }

        fun parse(raw: String?): HlcTimestamp? = hlcParse(raw)?.toDomain()
    }
}

internal fun compareHlc(a: String?, b: String?): Int = hlcCompare(a, b)

internal fun maxHlc(a: String?, b: String?): String = hlcMax(a, b)

internal fun resolveOrSynthesizeHlc(
    rawHlc: String?,
    fallbackIso: String?,
    nowIso: String,
    peerId: String,
    nowMs: Long = System.currentTimeMillis(),
): String {
    val fallbackMs =
        if (!rawHlc.isNullOrBlank() && hlcParse(rawHlc) != null) {
            null
        } else {
            parseIsoInstant(fallbackIso)?.toSafeEpochMilli()
                ?: parseIsoInstant(nowIso)?.toSafeEpochMilli()
        }
    return hlcResolveOrSynthesize(rawHlc, fallbackMs, nowMs, peerId)
}

internal fun HlcTimestamp.toCore(): CoreHlcTimestamp =
    CoreHlcTimestamp(
        wallMs = wallMs,
        counter = counter.coerceIn(0, MAX_HLC_COUNTER).toUShort(),
        nodeId = nodeId,
    )

internal fun CoreHlcTimestamp.toDomain(): HlcTimestamp =
    HlcTimestamp(wallMs = wallMs, counter = counter.toInt(), nodeId = nodeId)
