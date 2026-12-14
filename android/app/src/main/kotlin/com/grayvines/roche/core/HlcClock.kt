package com.grayvines.roche.core

import java.time.Instant
import uniffi.roche_core_ffi.FfiHlcTimestamp
import uniffi.roche_core_ffi.hlcClampForDrift
import uniffi.roche_core_ffi.hlcCompare
import uniffi.roche_core_ffi.hlcCompareTimestamps
import uniffi.roche_core_ffi.hlcComputeMaxAllowedWall
import uniffi.roche_core_ffi.hlcCreate
import uniffi.roche_core_ffi.hlcEncode
import uniffi.roche_core_ffi.hlcMax
import uniffi.roche_core_ffi.hlcParse
import uniffi.roche_core_ffi.hlcResolveOrSynthesize
import uniffi.roche_core_ffi.hlcSanitizeNodeId
import uniffi.roche_core_ffi.hlcTick
import uniffi.roche_core_ffi.hlcWitness
import uniffi.roche_core_ffi.hlcWitnessStr

internal const val MAX_HLC_WALL_MS = 999_999_999_999_999L
internal const val MAX_HLC_COUNTER = 0xFFFF
internal const val MAX_CLOCK_DRIFT_MS = 3_600_000L

internal class HlcClock(
    rawNodeId: String,
    initial: String? = null,
) {
    private val nodeId: String = sanitizeHlcNodeId(rawNodeId)
    private var last: HlcTimestamp? = HlcTimestamp.parse(initial)

    @Synchronized fun current(): HlcTimestamp? = last

    @Synchronized
    fun tick(nowMs: Long = System.currentTimeMillis()): HlcTimestamp {
        val next = hlcTick(last?.toFfi(), nodeId, nowMs).toDomain()
        last = next
        return next
    }

    @Synchronized
    fun witness(
        remote: HlcTimestamp,
        nowMs: Long = System.currentTimeMillis(),
    ): HlcTimestamp {
        val next = hlcWitness(last?.toFfi(), nodeId, remote.toFfi(), nowMs).toDomain()
        last = next
        return next
    }

    @Synchronized
    fun witnessStr(
        remoteRaw: String?,
        nowMs: Long = System.currentTimeMillis(),
    ): HlcTimestamp {
        val next = hlcWitnessStr(last?.toFfi(), nodeId, remoteRaw, nowMs).toDomain()
        last = next
        return next
    }
}

internal fun computeMaxAllowedWall(phys: Long): Long = hlcComputeMaxAllowedWall(phys)

data class HlcTimestamp(
    val wallMs: Long,
    val counter: Int,
    val nodeId: String,
) : Comparable<HlcTimestamp> {

    fun encode(): String = hlcEncode(toFfi())

    fun clampForDrift(nowMs: Long = System.currentTimeMillis()): HlcTimestamp =
        hlcClampForDrift(toFfi(), nowMs).toDomain()

    override fun toString(): String = encode()

    override fun compareTo(other: HlcTimestamp): Int = hlcCompareTimestamps(toFfi(), other.toFfi())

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

        internal fun sanitizeNodeId(raw: String): String = hlcSanitizeNodeId(raw)
    }
}

internal fun sanitizeHlcNodeId(raw: String): String = hlcSanitizeNodeId(raw)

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

internal fun HlcTimestamp.toFfi(): FfiHlcTimestamp =
    FfiHlcTimestamp(
        wallMs = wallMs,
        counter = counter.coerceIn(0, MAX_HLC_COUNTER).toUShort(),
        nodeId = nodeId,
    )

internal fun FfiHlcTimestamp.toDomain(): HlcTimestamp =
    HlcTimestamp(wallMs = wallMs, counter = counter.toInt(), nodeId = nodeId)
