package com.grayvines.roche.data.catalog

import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.RocheDispatchers
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_GENERATOR
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COMPARISON
import com.grayvines.roche.core.TOMBSTONE_ENTITY_CONSUMPTION_LOG
import com.grayvines.roche.core.canonicalOrderingJson
import com.grayvines.roche.core.deterministicComparisonId
import com.grayvines.roche.core.formatUtcMillisIso
import com.grayvines.roche.data.local.CollectionGeneratorEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ComparisonEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.local.deleteMemberWithTombstoneInTx
import com.grayvines.roche.data.local.followMergedIdInDao
import com.grayvines.roche.data.local.listSatisfiedRebroadcastIds
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.ranking.EpRankingEngine
import java.time.Instant
import kotlinx.coroutines.withContext

internal data class CatalogWriteTxContext(
    val now: Instant,
    val nowIso: String,
    val nodeId: String,
)

internal class CatalogWriteExecutor(
    internal val dao: RocheDao,
    private val writeLock: DbWriteLock,
    private val ensureSystemSeeded: suspend () -> Unit,
    private val resolveLocalPeerId: suspend () -> String,
    private val notifyLocalMutation: () -> Unit,
    private val dispatchers: RocheDispatchers,
    private val drawRandomRemaining: suspend (String) -> String?,
) {
    internal suspend fun <T> runWrite(
        shouldNotify: (T) -> Boolean = { true },
        block: suspend () -> T,
    ): T =
        withContext(dispatchers.default) {
            val result = writeLock.withLock {
                ensureSystemSeeded()
                block()
            }
            if (shouldNotify(result)) {
                notifyLocalMutation()
            }
            result
        }

    internal suspend fun <T> executeWriteTxLocked(block: suspend (CatalogWriteTxContext) -> T): T {
        val now = Instant.now()
        val ctx =
            CatalogWriteTxContext(
                now = now,
                nowIso = formatUtcMillisIso(now),
                nodeId = resolveLocalPeerId(),
            )
        return dao.executeInTransaction { block(ctx) }
    }

    internal suspend fun <T> runWriteTx(
        shouldNotify: (T) -> Boolean = { true },
        block: suspend (CatalogWriteTxContext) -> T,
    ): T = runWrite(shouldNotify = shouldNotify) { executeWriteTxLocked(block) }

    internal suspend fun upsertTombstoneInTx(
        entityType: String,
        naturalKey: String,
        nowIso: String,
        hlc: String,
    ) {
        dao.upsertTombstone(
            TombstoneEntity(
                entityType = entityType,
                naturalKey = naturalKey,
                deletedAt = nowIso,
                hlc = hlc,
                isLocalDirty = true,
            )
        )
    }

    internal suspend fun addCollectionMemberInTx(
        spec: CollectionSpecEntity,
        entryId: String,
        ctx: CatalogWriteTxContext,
        position: Double? = null,
    ) {
        addCollectionMemberInDao(
            dao = dao,
            spec = spec,
            entryId = entryId,
            position = position,
            nowIso = ctx.nowIso,
            markDirty = true,
            nodeId = ctx.nodeId,
        )
    }

    internal suspend fun appendConsumptionAndAdvanceDrawsInTx(
        entryId: String,
        status: ConsumptionStatus,
        notes: String?,
        ctx: CatalogWriteTxContext,
    ): String {
        val logId =
            appendConsumptionInDao(
                dao = dao,
                entryId = entryId,
                status = status,
                notes = notes,
                tsIso = ctx.nowIso,
                nowIso = ctx.nowIso,
                markDirty = true,
                nodeId = ctx.nodeId,
            )
        advanceActiveDrawsLocked(entryId, status, ctx.nowIso, ctx.nodeId)
        return logId
    }

    internal suspend fun deleteMemberWithTombstoneInTx(
        collectionId: String,
        entryId: String,
        ctx: CatalogWriteTxContext,
    ) {
        val hlc = PersistedHlcClock.tickInTx(dao, ctx.nodeId)
        dao.deleteMemberWithTombstoneInTx(
            collectionId = collectionId,
            entryId = entryId,
            nowIso = ctx.nowIso,
            hlc = hlc,
        )
    }

    internal suspend fun deleteEntityWithTombstone(
        rawId: String,
        entityType: String,
        exists: suspend (String) -> Boolean,
        deleteInTx: suspend (String) -> Unit,
    ): Boolean {
        val cleanId = rawId.trim()
        if (cleanId.isEmpty()) return false
        return runWrite(shouldNotify = { it }) {
            if (!exists(cleanId)) {
                false
            } else {
                executeWriteTxLocked { ctx ->
                    val hlc = PersistedHlcClock.tickInTx(dao, ctx.nodeId)
                    deleteInTx(cleanId)
                    upsertTombstoneInTx(entityType, cleanId, ctx.nowIso, hlc)
                }
                true
            }
        }
    }

    internal suspend fun drawRandomRemainingId(collectionId: String): String? =
        drawRandomRemaining(collectionId)

    internal suspend fun advanceActiveDrawsLocked(
        entryId: String,
        status: ConsumptionStatus,
        nowIso: String,
        nodeId: String,
    ) {
        if (status != ConsumptionStatus.CONSUMED && status != ConsumptionStatus.ABANDONED) return
        for (gen in dao.getAllCollectionGenerators()) {
            val canonCur =
                gen.currentEntryId?.takeIf { it.isNotBlank() }?.let { followMergedIdInDao(dao, it) }
            if (canonCur == entryId) {
                advanceSingleGeneratorLocked(
                    collectionId = gen.collectionId,
                    enabled = gen.enabled,
                    nowIso = nowIso,
                    markDirty = true,
                    nodeId = nodeId,
                )
            }
        }
    }

    private suspend fun advanceSingleGeneratorLocked(
        collectionId: String,
        enabled: Boolean,
        nowIso: String,
        markDirty: Boolean,
        nodeId: String,
    ): String? {
        val nextId = if (enabled) drawRandomRemaining(collectionId) else null
        val hlc =
            if (markDirty) {
                PersistedHlcClock.tickInTx(dao, nodeId)
            } else {
                HlcTimestamp.fromIsoOrEpoch(nowIso, nodeId).encode()
            }
        if (markDirty) {
            dao.deleteTombstone(TOMBSTONE_ENTITY_COLLECTION_GENERATOR, collectionId)
        }
        dao.upsertCollectionGenerator(
            CollectionGeneratorEntity(
                collectionId = collectionId,
                enabled = enabled,
                currentEntryId = nextId,
                drawnAt = nextId?.let { nowIso },
                updatedAt = nowIso,
                hlc = hlc,
                isLocalDirty = markDirty,
            )
        )
        return nextId
    }
}

internal suspend fun upsertEntryInStore(
    exec: CatalogWriteExecutor,
    input: UpsertCatalogEntryInput,
    markDirty: Boolean,
): String =
    exec.runWriteTx(shouldNotify = { markDirty }) { ctx ->
        upsertEntryInDao(
            dao = exec.dao,
            input = input,
            nowIso = ctx.nowIso,
            markDirty = markDirty,
            nodeId = ctx.nodeId,
        )
    }

internal suspend fun updateEntryInStore(
    exec: CatalogWriteExecutor,
    entryId: String,
    input: UpdateCatalogEntryInput,
): CatalogEntryItem = exec.runWriteTx { ctx ->
    updateEntryInDao(
        dao = exec.dao,
        entryId = entryId,
        input = input,
        nowIso = ctx.nowIso,
        nodeId = ctx.nodeId,
    )
}

internal suspend fun logEntryInStore(
    exec: CatalogWriteExecutor,
    input: UpsertCatalogEntryInput,
    status: ConsumptionStatus,
    notes: String?,
): String = exec.runWriteTx { ctx ->
    val resolved =
        upsertEntryInDao(
            dao = exec.dao,
            input = input,
            nowIso = ctx.nowIso,
            markDirty = true,
            nodeId = ctx.nodeId,
        )
    exec.appendConsumptionAndAdvanceDrawsInTx(resolved, status, notes, ctx)
    resolved
}

internal suspend fun logExistingEntryWithLogIdInStore(
    exec: CatalogWriteExecutor,
    entryId: String,
    status: ConsumptionStatus,
    notes: String?,
): Pair<String, String>? =
    exec.runWrite(shouldNotify = { it != null }) {
        followMergedIdInDao(exec.dao, entryId)?.let { resolved ->
            exec.executeWriteTxLocked { ctx ->
                resolved to exec.appendConsumptionAndAdvanceDrawsInTx(resolved, status, notes, ctx)
            }
        }
    }

internal suspend fun updateConsumptionLogInStore(
    exec: CatalogWriteExecutor,
    logId: String,
    status: ConsumptionStatus?,
    notes: String?,
    clearNotes: Boolean,
    tsIso: String?,
): Boolean {
    val cleanId = logId.trim()
    if (cleanId.isEmpty()) return false
    return exec.runWrite(shouldNotify = { it }) {
        val existing = exec.dao.getConsumptionLogById(cleanId)
        if (existing == null) {
            false
        } else {
            val nextStatus = status ?: ConsumptionStatus.fromWireValue(existing.status)
            val nextNotes =
                when {
                    clearNotes -> null
                    notes != null -> notes.trim().takeIf { it.isNotEmpty() }
                    else -> existing.notes
                }
            val nextTs = tsIso?.trim()?.takeIf { it.isNotEmpty() } ?: existing.ts
            applyConsumptionLogUpdateLocked(exec, existing, nextStatus, nextNotes, nextTs)
            true
        }
    }
}

private suspend fun applyConsumptionLogUpdateLocked(
    exec: CatalogWriteExecutor,
    existing: ConsumptionLogEntity,
    nextStatus: ConsumptionStatus,
    nextNotes: String?,
    nextTs: String,
) {
    val dao = exec.dao
    exec.executeWriteTxLocked { ctx ->
        val hlc = PersistedHlcClock.tickInTx(dao, ctx.nodeId)
        dao.deleteTombstone(TOMBSTONE_ENTITY_CONSUMPTION_LOG, existing.id)
        dao.upsertConsumptionLog(
            existing.copy(
                ts = nextTs,
                status = nextStatus.wireValue,
                notes = nextNotes,
                hlc = hlc,
                isLocalDirty = true,
            )
        )
        applyConsumptionStatusTransitionInTx(exec, existing, nextStatus, nextTs, hlc, ctx)
    }
}

private suspend fun applyConsumptionStatusTransitionInTx(
    exec: CatalogWriteExecutor,
    existing: ConsumptionLogEntity,
    nextStatus: ConsumptionStatus,
    nextTs: String,
    hlc: String,
    ctx: CatalogWriteTxContext,
) {
    val dao = exec.dao
    val wasConsumed = ConsumptionStatus.fromWireValue(existing.status) == ConsumptionStatus.CONSUMED
    if (
        wasConsumed &&
            nextStatus != ConsumptionStatus.CONSUMED &&
            !dao.hasConsumedLogForEntry(existing.entryId)
    ) {
        recordAutoUnfinishTombstoneIfSafeInTx(
            dao = dao,
            entryId = existing.entryId,
            alreadyTombstonedIds = setOf(existing.id),
            nowIso = ctx.nowIso,
            nodeId = ctx.nodeId,
        )
    }
    if (nextStatus == ConsumptionStatus.CONSUMED) {
        removeFromWantQueuesInDao(dao, existing.entryId, ctx.nowIso, ctx.nodeId)
        for (satId in dao.listSatisfiedRebroadcastIds(existing.entryId)) {
            removeFromWantQueuesInDao(dao, satId, ctx.nowIso, ctx.nodeId)
        }
        dao.getEntryStateById(existing.entryId)
            ?.takeIf { it.readAt == null }
            ?.let { st ->
                dao.upsertEntryState(
                    st.copy(
                        readAt = nextTs,
                        interactionUpdatedAt = ctx.nowIso,
                        updatedAt = ctx.nowIso,
                        hlc = hlc,
                        isLocalDirty = true,
                    )
                )
            }
        engageParentArtistsInDao(
            dao = dao,
            entryId = existing.entryId,
            tsIso = nextTs,
            nowIso = ctx.nowIso,
            markDirty = true,
            nodeId = ctx.nodeId,
        )
    }
    if (nextStatus == ConsumptionStatus.CONSUMED || nextStatus == ConsumptionStatus.ABANDONED) {
        exec.advanceActiveDrawsLocked(existing.entryId, nextStatus, ctx.nowIso, ctx.nodeId)
    }
}

internal suspend fun deleteConsumptionLogInStore(
    exec: CatalogWriteExecutor,
    logId: String,
): Boolean {
    val cleanId = logId.trim()
    if (cleanId.isEmpty()) return false
    return exec.runWriteTx(shouldNotify = { it }) { ctx ->
        val existing = exec.dao.getConsumptionLogById(cleanId)
        if (existing == null) {
            false
        } else {
            exec.dao.deleteConsumptionLogById(cleanId)
            val hlc = PersistedHlcClock.tickInTx(exec.dao, ctx.nodeId)
            exec.upsertTombstoneInTx(TOMBSTONE_ENTITY_CONSUMPTION_LOG, cleanId, ctx.nowIso, hlc)
            val wasConsumed =
                ConsumptionStatus.fromWireValue(existing.status) == ConsumptionStatus.CONSUMED
            if (wasConsumed && !exec.dao.hasConsumedLogForEntry(existing.entryId)) {
                recordAutoUnfinishTombstoneIfSafeInTx(
                    dao = exec.dao,
                    entryId = existing.entryId,
                    alreadyTombstonedIds = setOf(cleanId),
                    nowIso = ctx.nowIso,
                    nodeId = ctx.nodeId,
                )
            }
            true
        }
    }
}

internal suspend fun wantEntryInStore(
    exec: CatalogWriteExecutor,
    input: UpsertCatalogEntryInput,
): String = exec.runWriteTx { ctx ->
    val resolved =
        upsertEntryInDao(
            dao = exec.dao,
            input = input,
            nowIso = ctx.nowIso,
            markDirty = true,
            nodeId = ctx.nodeId,
        )
    val queueSpec = ensureWantCollectionInDao(exec.dao, ctx.nowIso, ctx.nodeId)
    exec.addCollectionMemberInTx(queueSpec, resolved, ctx)
    resolved
}

internal suspend fun wantExistingEntryInStore(
    exec: CatalogWriteExecutor,
    entryId: String,
): Pair<String, String>? =
    exec.runWrite(shouldNotify = { it != null }) {
        val dao = exec.dao
        val resolved = followMergedIdInDao(dao, entryId) ?: entryId.trim()
        dao.getEntryById(resolved)?.let {
            exec.executeWriteTxLocked { ctx ->
                val queueSpec = ensureWantCollectionInDao(dao, ctx.nowIso, ctx.nodeId)
                exec.addCollectionMemberInTx(queueSpec, resolved, ctx)
                queueSpec.collectionId to lookupSpecTitleInDao(dao, queueSpec)
            }
        }
    }

internal suspend fun recordComparisonInStore(
    exec: CatalogWriteExecutor,
    ordering: List<List<String>>,
    scopeCollectionId: String?,
): String = exec.runWrite {
    val dao = exec.dao
    EpRankingEngine.validateOrdering(ordering).getOrThrow()
    val resolvedGroups = ordering.map { group ->
        group.map { id -> followMergedIdInDao(dao, id) ?: id.trim() }.distinct()
    }
    EpRankingEngine.validateOrdering(resolvedGroups).getOrThrow()
    val cleanScope = scopeCollectionId?.trim()?.takeIf { it.isNotEmpty() }
    exec.executeWriteTxLocked { ctx ->
        val id =
            deterministicComparisonId(
                scopeCollectionId = cleanScope,
                tsMillis = ctx.now.toEpochMilli(),
                ordering = resolvedGroups,
            )
        val hlc = PersistedHlcClock.tickInTx(dao, ctx.nodeId)
        dao.insertComparisonIgnore(
            ComparisonEntity(
                id = id,
                ts = ctx.nowIso,
                scopeCollectionId = cleanScope,
                orderingJson = canonicalOrderingJson(resolvedGroups),
                createdAt = ctx.nowIso,
                hlc = hlc,
                isLocalDirty = true,
            )
        )
        id
    }
}

internal suspend fun deleteComparisonInStore(
    exec: CatalogWriteExecutor,
    comparisonId: String,
): Boolean =
    exec.deleteEntityWithTombstone(
        rawId = comparisonId,
        entityType = TOMBSTONE_ENTITY_COMPARISON,
        exists = { exec.dao.getComparisonById(it) != null },
        deleteInTx = { exec.dao.deleteComparisonById(it) },
    )

internal suspend fun logFeedItemCompletionInStoreTx(
    exec: CatalogWriteExecutor,
    itemId: String,
    nowIso: String,
    nodeId: String,
): String {
    val id =
        logFeedItemConsumedInDao(
            dao = exec.dao,
            itemId = itemId,
            nowIso = nowIso,
            nodeId = nodeId,
        )
    exec.advanceActiveDrawsLocked(id, ConsumptionStatus.CONSUMED, nowIso, nodeId)
    return id
}

internal suspend fun logCompletionIfUnloggedInStoreTx(
    exec: CatalogWriteExecutor,
    itemId: String,
    nowIso: String,
    nodeId: String,
): String? {
    val targetId = followMergedIdInDao(exec.dao, itemId) ?: itemId
    return if (exec.dao.countTerminalLogsForEntry(targetId) > 0) {
        null
    } else {
        logFeedItemCompletionInStoreTx(exec, itemId = itemId, nowIso = nowIso, nodeId = nodeId)
    }
}
