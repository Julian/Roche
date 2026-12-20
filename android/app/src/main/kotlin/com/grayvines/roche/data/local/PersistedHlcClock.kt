package com.grayvines.roche.data.local

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.FLAG_LOCAL_HLC
import uniffi.roche_core_ffi.hlcWitnessBatch

/**
 * Single persisted HLC coordinator backed by [FLAG_LOCAL_HLC] in `local_sync_flags`.
 *
 * Call [tickInTx] / [witnessInTx] inside an active write transaction to avoid unnecessary nested
 * savepoints, or [tick] when acquiring a standalone write transaction under [DbWriteLock].
 */
internal object PersistedHlcClock {
    suspend fun tickInTx(
        dao: SyncDao,
        nodeId: String = DEFAULT_LOCAL_HLC_NODE,
        nowMs: Long = System.currentTimeMillis(),
    ): String {
        val dbPrev = dao.getLocalSyncFlag(FLAG_LOCAL_HLC)
        val next =
            hlcWitnessBatch(
                last = dbPrev,
                nodeId = nodeId,
                remoteHlcs = emptyList(),
                nowMs = nowMs,
            )
        dao.upsertLocalSyncFlagIfGreater(FLAG_LOCAL_HLC, next)
        return next
    }

    suspend fun witnessInTx(
        dao: SyncDao,
        nodeId: String,
        remoteHlcValues: Iterable<String?>,
        nowMs: Long = System.currentTimeMillis(),
    ): String {
        val dbPrev = dao.getLocalSyncFlag(FLAG_LOCAL_HLC)
        val nonBlankHlcs = remoteHlcValues.mapNotNull { raw -> raw?.takeIf { it.isNotBlank() } }
        val next =
            hlcWitnessBatch(
                last = dbPrev,
                nodeId = nodeId,
                remoteHlcs = nonBlankHlcs,
                nowMs = nowMs,
            )
        dao.upsertLocalSyncFlagIfGreater(FLAG_LOCAL_HLC, next)
        return next
    }

    suspend fun tick(
        dao: SyncDao,
        writeLock: DbWriteLock,
        nodeId: String = DEFAULT_LOCAL_HLC_NODE,
        nowMs: Long = System.currentTimeMillis(),
    ): String = writeLock.withWriteTx(dao) { tickInTx(dao, nodeId, nowMs) }
}
