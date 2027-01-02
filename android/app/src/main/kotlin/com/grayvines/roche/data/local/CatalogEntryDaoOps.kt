package com.grayvines.roche.data.local

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.compareHlc
import com.grayvines.roche.core.isLocalDocumentUrl
import com.grayvines.roche.core.maxHlc
import com.grayvines.roche.core.nowUtcIso
import uniffi.roche_core_ffi.crdtTombstoneBeatsRecord

internal suspend fun RocheDao.replaceEntryIdentifier(
    entryId: String,
    scheme: String,
    value: String,
) {
    deleteEntryIdentifiersByScheme(scheme, entryId)
    if (scheme.isNotEmpty() && value.isNotEmpty()) {
        upsertEntryIdentifier(EntryIdentifierEntity(scheme, value, entryId))
    }
}

internal suspend fun RocheDao.entryHasCatalogHistory(entryId: String): Boolean =
    hasCatalogHistoryRaw(entryId, buildSqlContainsPattern("\"$entryId\"")) != 0

internal suspend fun RocheDao.deleteEntryCascade(entryId: String) {
    deleteEntryContentById(entryId)
    deleteEntryStateById(entryId)
    deleteIdentifiersForEntry(entryId)
    deleteFeedSourceById(entryId)
    deleteCollectionGenerator(entryId)
    deleteCollectionSpec(entryId)
    deleteMergedDupMemberships(entryId)
    deleteRawEntryById(entryId)
}

internal suspend fun RocheDao.deleteItemPreservingHistory(
    itemId: String,
    recordTombstones: Boolean = true,
    detachWantQueues: Boolean = true,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
    hlcOverride: String? = null,
    preloadedSpecsById: Map<String, CollectionSpecEntity>? = null,
    deletedAtIso: String? = null,
    isSyncReplay: Boolean = false,
): Boolean {
    val entry = getEntryById(itemId) ?: return false
    val cleanHlcOverride = hlcOverride?.trim()?.takeIf { it.isNotEmpty() }
    val syncHlc = if (isSyncReplay) cleanHlcOverride else null
    val prevState = getEntryStateById(itemId)
    return if (syncHlc != null && shouldSkipSyncedItemDelete(entry, prevState, syncHlc)) {
        false
    } else {
        val params =
            PreservedItemDeleteParams(
                nowIso = nowUtcIso(),
                hlc = cleanHlcOverride ?: PersistedHlcClock.tickInTx(this, nodeId),
                syncHlc = syncHlc,
                deletedAtIso = deletedAtIso,
                recordTombstones = recordTombstones,
                emitTombstones =
                    !isSyncReplay && recordTombstones && !isLocalDocumentUrl(entry.url),
                specsById =
                    preloadedSpecsById ?: getAllCollectionSpecs().associateBy { it.collectionId },
            )
        applyItemDeleteInTx(entry, prevState, detachWantQueues, params)
        true
    }
}

private suspend fun RocheDao.applyItemDeleteInTx(
    entry: EntryEntity,
    prevState: EntryStateEntity?,
    detachWantQueues: Boolean,
    params: PreservedItemDeleteParams,
) {
    val itemId = entry.id
    if (detachWantQueues) {
        detachWantMembershipsForItem(itemId, params)
    }
    val hasNewerUpNext = params.syncHlc != null && hasNewerUpNextMembership(itemId, params.syncHlc)
    val keepReadable = hasReadableListMembership(itemId, params.specsById) || hasNewerUpNext
    if (keepReadable || entryHasCatalogHistory(itemId)) {
        preserveDeletedItemHistory(entry, prevState, keepReadable, params)
    } else {
        if (params.syncHlc == null) {
            detachInboxOnlyMemberships(itemId, detachTags = true, params = params)
        }
        deleteEntryCascade(itemId)
    }
}

private data class PreservedItemDeleteParams(
    val nowIso: String,
    val hlc: String,
    val syncHlc: String?,
    val deletedAtIso: String?,
    val recordTombstones: Boolean,
    val emitTombstones: Boolean,
    val specsById: Map<String, CollectionSpecEntity>,
)

private fun shouldSkipSyncedItemDelete(
    entry: EntryEntity,
    prevState: EntryStateEntity?,
    syncHlc: String,
): Boolean =
    !crdtTombstoneBeatsRecord(syncHlc, entry.hlc) ||
        prevState != null && !crdtTombstoneBeatsRecord(syncHlc, prevState.hlc)

private suspend fun RocheDao.hasNewerUpNextMembership(itemId: String, syncHlc: String): Boolean =
    getCollectionEntriesForEntry(itemId).any { mem ->
        mem.collectionId == UP_NEXT_COLLECTION_ID && compareHlc(mem.hlc, syncHlc) > 0
    }

private suspend fun RocheDao.preserveDeletedItemHistory(
    entry: EntryEntity,
    prevState: EntryStateEntity?,
    keepReadable: Boolean,
    params: PreservedItemDeleteParams,
) {
    val itemId = entry.id
    upsertEntryPreservingMatchKey(entry.copy(updatedAt = params.nowIso))
    val interactionUpdatedAt =
        params.deletedAtIso?.trim()?.takeIf { it.isNotEmpty() } ?: params.nowIso
    val keepPrevDirty =
        params.syncHlc == null && params.recordTombstones && prevState?.isLocalDirty == true
    val stateDirty = params.emitTombstones || keepPrevDirty
    upsertEntryState(
        EntryStateEntity(
            entryId = itemId,
            inboxState = "none",
            readAt = null,
            progress = prevState?.progress ?: 0.0,
            interactionUpdatedAt = interactionUpdatedAt,
            updatedAt = params.nowIso,
            isCachedOffline = keepReadable && prevState?.isCachedOffline == true,
            hlc = maxHlc(prevState?.hlc, params.hlc),
            isLocalDirty = stateDirty,
        )
    )
    if (!keepReadable) {
        deleteEntryContentById(itemId)
    }
    detachInboxOnlyMemberships(itemId, detachTags = !keepReadable, params = params)
}

private suspend fun RocheDao.detachWantMembershipsForItem(
    itemId: String,
    params: PreservedItemDeleteParams,
) {
    for (mem in getCollectionEntriesForEntry(itemId)) {
        val isWantOrStarred =
            mem.collectionId == STARRED_COLLECTION_ID ||
                mem.collectionId == WANT_TO_READ_COLLECTION_ID ||
                params.specsById[mem.collectionId]?.role == "want"
        val beatsExisting = params.syncHlc == null || compareHlc(mem.hlc, params.syncHlc) <= 0
        if (isWantOrStarred && beatsExisting) {
            deleteMemberWithTombstoneInTx(
                collectionId = mem.collectionId,
                entryId = itemId,
                nowIso = params.nowIso,
                hlc = params.hlc,
                recordTombstone = params.emitTombstones,
            )
        }
    }
}

private suspend fun RocheDao.hasReadableListMembership(
    itemId: String,
    specsById: Map<String, CollectionSpecEntity>,
): Boolean =
    getCollectionEntriesForEntry(itemId).any { mem ->
        val role = specsById[mem.collectionId]?.role
        val isReadableRole = role == "list" || role == "want"
        val isReadableSystem =
            mem.collectionId == WANT_TO_READ_COLLECTION_ID ||
                mem.collectionId == STARRED_COLLECTION_ID
        isReadableRole || isReadableSystem
    }

private suspend fun RocheDao.detachInboxOnlyMemberships(
    itemId: String,
    detachTags: Boolean,
    params: PreservedItemDeleteParams,
) {
    for (mem in getCollectionEntriesForEntry(itemId)) {
        val role = params.specsById[mem.collectionId]?.role
        val isInboxScoped = mem.collectionId == UP_NEXT_COLLECTION_ID || detachTags && role == "tag"
        val beatsExisting = params.syncHlc == null || compareHlc(mem.hlc, params.syncHlc) <= 0
        if (isInboxScoped && beatsExisting) {
            deleteMemberWithTombstoneInTx(
                collectionId = mem.collectionId,
                entryId = itemId,
                nowIso = params.nowIso,
                hlc = params.hlc,
                recordTombstone = params.emitTombstones,
            )
        }
    }
}
