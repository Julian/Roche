package com.grayvines.roche.data.sync

import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.compareHlc
import com.grayvines.roche.core.maxHlc
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.deleteEntryCascade
import uniffi.roche_core_ffi.crdtTombstoneBeatsRecord

private const val ROLE_LIST = "list"
private const val ROLE_WANT = "want"
private const val ROLE_TAG = "tag"

/**
 * Bulk-preloaded catalog history lookup for incoming tombstone batches.
 *
 * Replaces per-item `hasCatalogHistoryRaw` (`comparisons LIKE '%"id"%'`) N+1 scans with chunked
 * IN-queries for `consumption_log`, `collection_entries`, and `collection_generators` plus the
 * transaction-scoped [ComparisonOrderingRefIndex].
 */
internal class BulkCatalogHistoryLookup
private constructor(
    private val queriedIds: Set<String>,
    private val logEntryIds: Set<String>,
    private val generatorCurrentEntryIds: Set<String>,
    private val manualOrWantMemberIds: Set<String>,
) {
    private var membershipsMutated: Boolean = false
    private var generatorsMutated: Boolean = false

    fun markMembershipsMutated() {
        membershipsMutated = true
    }

    fun markGeneratorsMutated() {
        generatorsMutated = true
    }

    suspend fun hasNonMembershipCatalogHistory(
        txCtx: SyncTransactionContext,
        entryId: String,
    ): Boolean =
        hasLogHistory(txCtx, entryId) ||
            hasGeneratorHistory(txCtx, entryId) ||
            txCtx.comparisonOrderingRefIndex().containsEntryId(entryId)

    private suspend fun hasLogHistory(txCtx: SyncTransactionContext, entryId: String): Boolean =
        if (entryId in queriedIds) {
            entryId in logEntryIds
        } else {
            txCtx.dao.getLogEntryIdsIn(listOf(entryId)).isNotEmpty()
        }

    private suspend fun hasGeneratorHistory(
        txCtx: SyncTransactionContext,
        entryId: String,
    ): Boolean =
        if (!generatorsMutated && entryId in queriedIds) {
            entryId in generatorCurrentEntryIds
        } else {
            txCtx.dao.getGeneratorCurrentEntryIdsIn(listOf(entryId)).isNotEmpty()
        }

    suspend fun hasAnyCatalogHistory(
        txCtx: SyncTransactionContext,
        entryId: String,
    ): Boolean {
        if (hasNonMembershipCatalogHistory(txCtx, entryId)) return true
        return if (!membershipsMutated && entryId in queriedIds) {
            entryId in manualOrWantMemberIds
        } else {
            txCtx.dao.getManualOrWantMemberEntryIdsIn(listOf(entryId)).isNotEmpty()
        }
    }

    companion object {
        val EMPTY =
            BulkCatalogHistoryLookup(
                queriedIds = emptySet(),
                logEntryIds = emptySet(),
                generatorCurrentEntryIds = emptySet(),
                manualOrWantMemberIds = emptySet(),
            )

        suspend fun preload(
            dao: RocheDao,
            candidateIds: Collection<String>,
        ): BulkCatalogHistoryLookup {
            if (candidateIds.isEmpty()) return EMPTY
            val distinctIds = candidateIds.distinct()
            val queried = distinctIds.toHashSet()
            val logIds = HashSet<String>()
            val genIds = HashSet<String>()
            val memberIds = HashSet<String>()
            for (chunk in distinctIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
                logIds.addAll(dao.getLogEntryIdsIn(chunk))
                genIds.addAll(dao.getGeneratorCurrentEntryIdsIn(chunk))
                memberIds.addAll(dao.getManualOrWantMemberEntryIdsIn(chunk))
            }
            return BulkCatalogHistoryLookup(
                queriedIds = queried,
                logEntryIds = logIds,
                generatorCurrentEntryIds = genIds,
                manualOrWantMemberIds = memberIds,
            )
        }
    }
}

internal data class SyncedItemDeleteOutcome(
    val evicted: Boolean,
    val entryPreserved: Boolean,
)

internal suspend fun hasCatalogHistoryInTx(
    txCtx: SyncTransactionContext,
    entryId: String,
    bulkLookup: BulkCatalogHistoryLookup? = null,
): Boolean {
    if (bulkLookup != null) {
        return bulkLookup.hasAnyCatalogHistory(txCtx, entryId)
    }
    if (hasNonMembershipCatalogHistoryInTx(txCtx, entryId)) return true
    return txCtx.dao.getManualOrWantMemberEntryIdsIn(listOf(entryId)).isNotEmpty()
}

internal suspend fun hasNonMembershipCatalogHistoryInTx(
    txCtx: SyncTransactionContext,
    entryId: String,
): Boolean {
    val dao = txCtx.dao
    return dao.getLogEntryIdsIn(listOf(entryId)).isNotEmpty() ||
        dao.getGeneratorCurrentEntryIdsIn(listOf(entryId)).isNotEmpty() ||
        txCtx.comparisonOrderingRefIndex().containsEntryId(entryId)
}

/**
 * Sync-replay equivalent of `RocheDao.deleteItemPreservingHistory(..., recordTombstones = false,
 * isSyncReplay = true)` that avoids per-item `comparisons LIKE` full table scans and redundant
 * membership/spec queries.
 */
internal suspend fun deleteSyncedItemPreservingHistoryBulk(
    txCtx: SyncTransactionContext,
    entry: EntryEntity,
    prevState: EntryStateEntity?,
    initialMemberships: List<CollectionEntryEntity>?,
    detachWantQueues: Boolean,
    syncHlc: String,
    deletedAtIso: String?,
    historyLookup: BulkCatalogHistoryLookup? = null,
): SyncedItemDeleteOutcome {
    val cleanHlc = syncHlc.trim()
    val blocked =
        !crdtTombstoneBeatsRecord(cleanHlc, entry.hlc) ||
            prevState != null && !crdtTombstoneBeatsRecord(cleanHlc, prevState.hlc)
    if (blocked) {
        return SyncedItemDeleteOutcome(evicted = false, entryPreserved = true)
    }
    val dao = txCtx.dao
    val specsById = txCtx.specsById()
    val remaining = ArrayList(initialMemberships ?: dao.getCollectionEntriesForEntry(entry.id))
    if (detachWantQueues) {
        detachWantMembershipsInSyncReplay(
            dao,
            entry.id,
            remaining,
            specsById,
            cleanHlc,
            historyLookup,
        )
    }
    val keepReadable = isKeepReadableAfterDetach(remaining, specsById, cleanHlc)
    val hasHistory = keepReadable || hasNonMembershipHistory(txCtx, entry.id, historyLookup)
    return if (hasHistory) {
        preserveDeletedSyncItemHistory(
            dao = dao,
            entry = entry,
            prevState = prevState,
            remaining = remaining,
            specsById = specsById,
            keepReadable = keepReadable,
            syncHlc = cleanHlc,
            deletedAtIso = deletedAtIso,
            historyLookup = historyLookup,
        )
        SyncedItemDeleteOutcome(evicted = true, entryPreserved = true)
    } else {
        cascadeDeleteSyncItem(dao, entry.id, remaining, specsById, historyLookup)
        SyncedItemDeleteOutcome(evicted = true, entryPreserved = false)
    }
}

private suspend fun hasNonMembershipHistory(
    txCtx: SyncTransactionContext,
    entryId: String,
    historyLookup: BulkCatalogHistoryLookup?,
): Boolean =
    if (historyLookup != null) {
        historyLookup.hasNonMembershipCatalogHistory(txCtx, entryId)
    } else {
        hasNonMembershipCatalogHistoryInTx(txCtx, entryId)
    }

private suspend fun cascadeDeleteSyncItem(
    dao: RocheDao,
    entryId: String,
    remaining: List<CollectionEntryEntity>,
    specsById: Map<String, CollectionSpecEntity>,
    historyLookup: BulkCatalogHistoryLookup?,
) {
    dao.deleteEntryCascade(entryId)
    if (entryId in specsById) {
        historyLookup?.markGeneratorsMutated()
    }
    if (remaining.isNotEmpty()) {
        historyLookup?.markMembershipsMutated()
    }
}

private suspend fun detachWantMembershipsInSyncReplay(
    dao: RocheDao,
    itemId: String,
    remaining: MutableList<CollectionEntryEntity>,
    specsById: Map<String, CollectionSpecEntity>,
    syncHlc: String,
    historyLookup: BulkCatalogHistoryLookup?,
) {
    val toDelete = ArrayList<String>()
    val iter = remaining.iterator()
    while (iter.hasNext()) {
        val mem = iter.next()
        val isWantOrStarred =
            mem.collectionId == STARRED_COLLECTION_ID ||
                mem.collectionId == WANT_TO_READ_COLLECTION_ID ||
                specsById[mem.collectionId]?.role == ROLE_WANT
        if (isWantOrStarred && compareHlc(mem.hlc, syncHlc) <= 0) {
            toDelete.add(mem.collectionId)
            iter.remove()
        }
    }
    if (toDelete.isNotEmpty()) {
        for (chunk in toDelete.chunked(SYNC_BIND_CHUNK_SIZE)) {
            dao.deleteCollectionEntriesForEntry(itemId, chunk)
        }
        historyLookup?.markMembershipsMutated()
    }
}

private val READABLE_COLLECTION_ROLES = setOf(ROLE_LIST, ROLE_WANT)
private val READABLE_SYSTEM_COLLECTION_IDS =
    setOf(WANT_TO_READ_COLLECTION_ID, STARRED_COLLECTION_ID)

private fun isKeepReadableAfterDetach(
    remaining: List<CollectionEntryEntity>,
    specsById: Map<String, CollectionSpecEntity>,
    syncHlc: String,
): Boolean {
    var hasReadableList = false
    var hasNewerUpNext = false
    for (mem in remaining) {
        val role = specsById[mem.collectionId]?.role
        if (
            role in READABLE_COLLECTION_ROLES || mem.collectionId in READABLE_SYSTEM_COLLECTION_IDS
        ) {
            hasReadableList = true
        }
        if (mem.collectionId == UP_NEXT_COLLECTION_ID && compareHlc(mem.hlc, syncHlc) > 0) {
            hasNewerUpNext = true
        }
    }
    return hasReadableList || hasNewerUpNext
}

private suspend fun preserveDeletedSyncItemHistory(
    dao: RocheDao,
    entry: EntryEntity,
    prevState: EntryStateEntity?,
    remaining: List<CollectionEntryEntity>,
    specsById: Map<String, CollectionSpecEntity>,
    keepReadable: Boolean,
    syncHlc: String,
    deletedAtIso: String?,
    historyLookup: BulkCatalogHistoryLookup?,
) {
    val nowIso = nowUtcIso()
    dao.upsertEntryPreservingMatchKey(entry.copy(updatedAt = nowIso))
    val interactionUpdatedAt = deletedAtIso?.trim()?.takeIf { it.isNotEmpty() } ?: nowIso
    dao.upsertEntryState(
        EntryStateEntity(
            entryId = entry.id,
            inboxState = INBOX_STATE_NONE,
            readAt = null,
            progress = prevState?.progress ?: 0.0,
            interactionUpdatedAt = interactionUpdatedAt,
            updatedAt = nowIso,
            isCachedOffline = keepReadable && prevState?.isCachedOffline == true,
            hlc = maxHlc(prevState?.hlc, syncHlc),
            isLocalDirty = false,
        )
    )
    if (!keepReadable) {
        dao.deleteEntryContentById(entry.id)
    }
    val detachTags = !keepReadable
    val inboxOnlyColIds = remaining.mapNotNull { mem ->
        val role = specsById[mem.collectionId]?.role
        val isInboxScoped =
            mem.collectionId == UP_NEXT_COLLECTION_ID || detachTags && role == ROLE_TAG
        mem.collectionId.takeIf { isInboxScoped && compareHlc(mem.hlc, syncHlc) <= 0 }
    }
    if (inboxOnlyColIds.isNotEmpty()) {
        for (chunk in inboxOnlyColIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
            dao.deleteCollectionEntriesForEntry(entry.id, chunk)
        }
        historyLookup?.markMembershipsMutated()
    }
}
