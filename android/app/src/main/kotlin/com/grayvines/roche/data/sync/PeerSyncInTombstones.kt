package com.grayvines.roche.data.sync

import com.grayvines.roche.core.PROTECTED_SYSTEM_COLLECTION_IDS
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_GENERATOR
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COMPARISON
import com.grayvines.roche.core.TOMBSTONE_ENTITY_CONSUMPTION_LOG
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_FEED
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ITEM
import com.grayvines.roche.core.TOMBSTONE_ENTITY_TAG
import com.grayvines.roche.core.TOMBSTONE_TYPE_BOARD
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.canonicalizeLegacyWantCollectionId
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.deterministicItemId
import com.grayvines.roche.core.feedNaturalKey
import com.grayvines.roche.core.isLegacyWantCollectionId
import com.grayvines.roche.core.itemNaturalKey
import com.grayvines.roche.core.maxHlc
import com.grayvines.roche.core.tagNaturalKey
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.MergeRedirectIndex
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.local.deleteEntryCascade
import com.grayvines.roche.data.local.deleteFeedPreservingHistory
import com.grayvines.roche.data.local.isDynamic
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.model.CollectionRole
import java.util.Locale
import kotlinx.serialization.json.JsonObject
import uniffi.roche_core_ffi.crdtIsPureInboxRecord
import uniffi.roche_core_ffi.crdtTombstoneBeatsRecord

internal val PROTECTED_TOMBSTONE_ROLES = setOf("system", "feed", "tag")

internal enum class ItemTombstoneAction {
    ALLOW,
    SUPPRESS_INBOX_ONLY,
    SUPPRESS_ENTRY,
}

internal data class DeferredEntryDelete(
    val rawKey: String,
    val deletedAt: String,
    val tombHlc: String,
)

internal data class DeferredItemCleanup(
    val entryId: String,
    val deletedAt: String,
    val tombHlc: String,
    val detachWantQueues: Boolean,
)

internal data class DeferredTombstoneCleanups(
    val entryDeletes: MutableList<DeferredEntryDelete> = ArrayList(),
    val itemCleanups: MutableList<DeferredItemCleanup> = ArrayList(),
)

private class TombstoneBatchCache(
    private val txCtx: SyncTransactionContext,
    private val preprocessed: PreprocessedPeerSyncResponse,
) {
    private val dao: RocheDao = txCtx.dao
    private var itemIndexLoaded = false
    private val feedUrlsByColId = HashMap<String, String>()
    private val membershipsByEntry = HashMap<String, MutableList<CollectionEntryEntity>>()
    private val statesById = HashMap<String, EntryStateEntity>()
    private val entriesById = HashMap<String, EntryEntity>()
    private val entriesByCanonUrl = HashMap<String, MutableList<EntryEntity>>()
    private val urlIdentOwnerByCanonUrl = HashMap<String, String>()
    private var itemHistoryLookup: BulkCatalogHistoryLookup = BulkCatalogHistoryLookup.EMPTY
    private var entryHistoryLookup: BulkCatalogHistoryLookup? = null
    private var tagEntries: MutableList<Pair<CollectionSpecEntity, EntryEntity>>? = null

    suspend fun findFeed(canonKey: String, rawKey: String = canonKey): FeedSourceEntity? =
        txCtx.findFeedByKeyOrId(canonKey, rawKey)

    fun onFeedDeleted(feedId: String, canonKey: String, matchedFeedUrl: String? = null) {
        txCtx.onFeedDeleted(feedId, canonKey, matchedFeedUrl)
        itemIndexLoaded = false
        itemHistoryLookup.markMembershipsMutated()
        entryHistoryLookup?.markMembershipsMutated()
    }

    suspend fun findItemCandidates(
        detId: String,
        canonFeed: String?,
        canonItem: String,
    ): List<EntryEntity> {
        ensureItemIndexLoaded()
        val urlIdentOwnerId =
            canonItem.takeIf { it.isNotEmpty() }?.let { urlIdentOwnerByCanonUrl[it] }
        val seenIds = LinkedHashSet<String>()
        val candidates = ArrayList<EntryEntity>()
        val directCandidates = buildList {
            entriesById[detId]?.let(::add)
            urlIdentOwnerId?.let { entriesById[it] }?.let(::add)
            addAll(entriesByCanonUrl[canonItem].orEmpty())
        }
        for (entry in directCandidates) {
            val isMatch =
                seenIds.add(entry.id) &&
                    matchesItemTombstone(entry, detId, urlIdentOwnerId, canonFeed, canonItem)
            if (isMatch) {
                candidates.add(entry)
            }
        }
        return candidates
    }

    fun stateFor(entryId: String): EntryStateEntity? = statesById[entryId]

    fun stateHlcFor(entryId: String): String? = statesById[entryId]?.hlc

    suspend fun membershipsFor(entryId: String): List<CollectionEntryEntity> =
        membershipsByEntry[entryId]
            ?: dao.getCollectionEntriesForEntry(entryId).toMutableList().also {
                membershipsByEntry[entryId] = it
            }

    fun itemHistoryLookup(): BulkCatalogHistoryLookup = itemHistoryLookup

    suspend fun entryHistoryLookup(): BulkCatalogHistoryLookup {
        val existing = entryHistoryLookup
        if (existing != null) return existing
        val entryKeys =
            preprocessed.entryTombstones.mapNotNull { tomb ->
                tomb.rawKey.takeIf { tomb.entityType == TOMBSTONE_ENTITY_ENTRY }
            }
        return BulkCatalogHistoryLookup.preload(dao, entryKeys).also { entryHistoryLookup = it }
    }

    suspend fun refreshItemAfterDelete(entryId: String, preserved: Boolean? = null) {
        txCtx.invalidateKnownEntry(entryId)
        entryHistoryLookup?.markMembershipsMutated()
        if (!itemIndexLoaded) return
        val prevEntry = entriesById.remove(entryId)
        prevEntry
            ?.url
            ?.takeIf { it.isNotBlank() }
            ?.let { rawUrl ->
                entriesByCanonUrl[txCtx.canonicalizeSyncUrlCached(rawUrl)]?.removeAll {
                    it.id == entryId
                }
            }
        if (preserved == false) {
            urlIdentOwnerByCanonUrl.entries.removeAll { it.value == entryId }
            statesById.remove(entryId)
            membershipsByEntry[entryId] = ArrayList()
            return
        }
        val updatedEntry = dao.getEntryById(entryId)?.takeIf { it.mergedIntoId.isNullOrBlank() }
        if (updatedEntry != null) {
            entriesById[entryId] = updatedEntry
            updatedEntry.url
                ?.takeIf { it.isNotBlank() }
                ?.let { rawUrl ->
                    entriesByCanonUrl
                        .getOrPut(txCtx.canonicalizeSyncUrlCached(rawUrl)) { ArrayList() }
                        .add(updatedEntry)
                }
        } else {
            urlIdentOwnerByCanonUrl.entries.removeAll { it.value == entryId }
        }
        val updatedState = dao.getEntryStateById(entryId)
        if (updatedState != null) {
            statesById[entryId] = updatedState
        } else {
            statesById.remove(entryId)
        }
        membershipsByEntry[entryId] = dao.getCollectionEntriesForEntry(entryId).toMutableList()
    }

    suspend fun findTagEntries(wantSlug: String, canonKey: String): List<EntryEntity> {
        val loaded = tagEntries ?: loadTagEntriesFromDao().also { tagEntries = it }
        return loaded.mapNotNull { (spec, entry) ->
            entry.takeIf {
                spec.slug?.lowercase(Locale.ROOT) == wantSlug ||
                    entry.title.trim().lowercase(Locale.ROOT) == canonKey
            }
        }
    }

    fun onTagDeleted(entryId: String) {
        tagEntries?.removeAll { it.second.id == entryId }
        entriesById.remove(entryId)
        pruneDeletedCollectionFromCache(entryId)
        txCtx.onSpecDeleted(entryId)
        txCtx.invalidateKnownEntry(entryId)
    }

    suspend fun onEntryDeleted(entryId: String, hadSpec: Boolean = false) {
        txCtx.onSpecDeleted(entryId)
        if (hadSpec) {
            pruneDeletedCollectionFromCache(entryId)
            itemHistoryLookup.markGeneratorsMutated()
            entryHistoryLookup?.markGeneratorsMutated()
        }
        refreshItemAfterDelete(entryId, preserved = false)
    }

    private fun pruneDeletedCollectionFromCache(collectionId: String) {
        for (memberships in membershipsByEntry.values) {
            memberships.removeAll { it.collectionId == collectionId }
        }
        itemHistoryLookup.markMembershipsMutated()
        entryHistoryLookup?.markMembershipsMutated()
    }

    private suspend fun loadTagEntriesFromDao():
        MutableList<Pair<CollectionSpecEntity, EntryEntity>> {
        val specs =
            txCtx.specsById().values.filter {
                CollectionRole.fromWireValue(it.role) == CollectionRole.TAG
            }
        if (specs.isEmpty()) return ArrayList()
        val entriesMap = HashMap<String, EntryEntity>(specs.size)
        for (chunk in specs.map { it.collectionId }.chunked(SYNC_BIND_CHUNK_SIZE)) {
            for (entry in dao.getEntriesByIds(chunk)) {
                entriesMap[entry.id] = entry
            }
        }
        return specs.mapNotNullTo(ArrayList(specs.size)) { spec ->
            entriesMap[spec.collectionId]?.let { spec to it }
        }
    }

    private suspend fun ensureItemIndexLoaded() {
        if (itemIndexLoaded) return
        feedUrlsByColId.clear()
        membershipsByEntry.clear()
        statesById.clear()
        entriesById.clear()
        entriesByCanonUrl.clear()
        urlIdentOwnerByCanonUrl.clear()
        feedUrlsByColId.putAll(txCtx.feedCanonUrlById())
        val targets = preprocessed.incomingItemTombstoneTargets
        val lookup =
            loadTargetedInboxEntriesByUrls(
                dao = dao,
                canonUrls = targets.tombstonedUrls,
                extraEntryIds = targets.detIdToNaturalKey.keys,
                txCtx = txCtx,
            )
        urlIdentOwnerByCanonUrl.putAll(lookup.urlIdentOwnerByCanonUrl)
        for (entry in lookup.entriesById.values) {
            if (entry.mergedIntoId.isNullOrBlank()) {
                entriesById[entry.id] = entry
                val canonUrl = txCtx.canonicalizeSyncUrlCached(entry.url.orEmpty())
                if (canonUrl.isNotEmpty()) {
                    entriesByCanonUrl.getOrPut(canonUrl) { ArrayList() }.add(entry)
                }
            }
        }
        prefetchItemStatesAndMemberships(entriesById.keys)
        itemHistoryLookup = BulkCatalogHistoryLookup.preload(dao, entriesById.keys)
        itemIndexLoaded = true
    }

    private suspend fun prefetchItemStatesAndMemberships(entryIds: Set<String>) {
        if (entryIds.isEmpty()) return
        for (id in entryIds) {
            membershipsByEntry[id] = ArrayList()
        }
        for (chunk in entryIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
            for (state in dao.getEntryStatesByIds(chunk)) {
                statesById[state.entryId] = state
            }
            for (mem in dao.getMembershipsByEntryIds(chunk)) {
                membershipsByEntry.getOrPut(mem.entryId) { ArrayList() }.add(mem)
            }
        }
    }

    private fun hasMatchableInboxState(entryId: String, canonFeed: String?): Boolean {
        val state = statesById[entryId] ?: return false
        val isActiveInbox =
            state.inboxState == INBOX_STATE_UNREAD || state.inboxState == INBOX_STATE_DISMISSED
        return isActiveInbox || canonFeed == null && state.inboxState == INBOX_STATE_NONE
    }

    private suspend fun matchesItemTombstone(
        entry: EntryEntity,
        detId: String,
        urlIdentOwnerId: String?,
        canonFeed: String?,
        canonItem: String,
    ): Boolean {
        if (!entry.mergedIntoId.isNullOrBlank() || !hasMatchableInboxState(entry.id, canonFeed)) {
            return false
        }
        val matchesUrl =
            entry.id == urlIdentOwnerId ||
                txCtx.canonicalizeSyncUrlCached(entry.url.orEmpty()) == canonItem
        return if (entry.id == detId) {
            true
        } else if (!matchesUrl) {
            false
        } else {
            val entryColIds = membershipsFor(entry.id).map { it.collectionId }
            val entryFeeds = entryColIds.mapNotNull { feedUrlsByColId[it] }
            if (canonFeed == null) {
                entryFeeds.isEmpty()
            } else {
                canonFeed in entryFeeds || deterministicFeedId(canonFeed) in entryColIds
            }
        }
    }
}

internal suspend fun applyEntryTombstonesInTx(
    txCtx: SyncTransactionContext,
    preprocessed: PreprocessedPeerSyncResponse,
): DeferredTombstoneCleanups {
    val deferred = DeferredTombstoneCleanups()
    if (preprocessed.entryTombstones.isEmpty()) return deferred
    val cache = TombstoneBatchCache(txCtx, preprocessed)
    for (tomb in preprocessed.entryTombstones) {
        when (tomb.entityType) {
            TOMBSTONE_ENTITY_FEED ->
                applyFeedTombstone(
                    txCtx,
                    cache,
                    tomb.rawKey,
                    tomb.deletedAt,
                    tomb.tombHlc,
                    deferred.itemCleanups,
                )
            TOMBSTONE_ENTITY_ITEM ->
                applyItemTombstone(
                    txCtx,
                    cache,
                    tomb.rawKey,
                    tomb.deletedAt,
                    tomb.tombHlc,
                    deferred.itemCleanups,
                )
            TOMBSTONE_ENTITY_TAG ->
                applyTagTombstone(txCtx, cache, tomb.rawKey, tomb.deletedAt, tomb.tombHlc)
            TOMBSTONE_ENTITY_ENTRY ->
                applyEntryTombstone(
                    txCtx,
                    cache,
                    tomb.rawKey,
                    tomb.deletedAt,
                    tomb.tombHlc,
                    deferred.entryDeletes,
                )
            TOMBSTONE_TYPE_BOARD ->
                applyBoardTombstoneInTx(txCtx, tomb.rawKey, tomb.deletedAt, tomb.tombHlc)
        }
    }
    return deferred
}

internal suspend fun applyGraphTombstonesInTx(
    txCtx: SyncTransactionContext,
    graphTombstones: List<PreparedIncomingTombstone>,
    redirects: MergeRedirectIndex,
    deferred: DeferredTombstoneCleanups,
): List<DeferredEntryDelete> {
    for (tomb in graphTombstones) {
        when (tomb.entityType) {
            TOMBSTONE_ENTITY_COLLECTION_ENTRY ->
                applyCollectionEntryTombstone(
                    txCtx,
                    redirects,
                    tomb.rawKey,
                    tomb.deletedAt,
                    tomb.tombHlc,
                )
            TOMBSTONE_ENTITY_COLLECTION_GENERATOR ->
                applyGeneratorTombstone(
                    txCtx,
                    redirects,
                    tomb.rawKey,
                    tomb.deletedAt,
                    tomb.tombHlc,
                )
            TOMBSTONE_ENTITY_CONSUMPTION_LOG ->
                applyConsumptionLogTombstone(txCtx, tomb.rawKey, tomb.deletedAt, tomb.tombHlc)
            TOMBSTONE_ENTITY_COMPARISON ->
                applyComparisonTombstone(txCtx, tomb.rawKey, tomb.deletedAt, tomb.tombHlc)
        }
    }
    finalizeDeferredItemCleanups(txCtx, deferred.itemCleanups)
    return finalizeDeferredEntryDeletes(txCtx, deferred.entryDeletes)
}

private suspend fun applyFeedTombstone(
    txCtx: SyncTransactionContext,
    cache: TombstoneBatchCache,
    rawKey: String,
    deletedAt: String,
    tombHlc: String,
    deferredItems: MutableList<DeferredItemCleanup>,
) {
    val dao = txCtx.dao
    val canonKey = feedNaturalKey(rawKey)
    val match = cache.findFeed(canonKey, rawKey)
    if (match != null) {
        val entryHlc = dao.getEntryById(match.collectionId)?.hlc
        val liveHlc = maxHlc(match.hlc, entryHlc)
        if (!crdtTombstoneBeatsRecord(tombHlc, liveHlc)) return
        val evictedIds =
            dao.deleteFeedPreservingHistory(
                feedId = match.collectionId,
                recordTombstones = false,
                hlcOverride = tombHlc,
                deletedAtIso = deletedAt,
                isSyncReplay = true,
            )
        for (evictedId in evictedIds) {
            if (dao.getEntryById(evictedId) != null) {
                deferredItems.add(
                    DeferredItemCleanup(
                        entryId = evictedId,
                        deletedAt = deletedAt,
                        tombHlc = tombHlc,
                        detachWantQueues = false,
                    )
                )
            }
        }
        cache.onFeedDeleted(match.collectionId, canonKey, match.feedUrl)
        txCtx.pullAppliedChanges?.recordDeletion(TOMBSTONE_ENTITY_FEED, match.collectionId)
    }
    txCtx.upsertCleanTombstone(TOMBSTONE_ENTITY_FEED, canonKey, deletedAt, tombHlc)
}

private suspend fun applyItemTombstone(
    txCtx: SyncTransactionContext,
    cache: TombstoneBatchCache,
    rawKey: String,
    deletedAt: String,
    tombHlc: String,
    deferredItems: MutableList<DeferredItemCleanup>,
) {
    val parts = rawKey.split('\u0000')
    if (parts.size != 2) {
        txCtx.upsertCleanTombstone(TOMBSTONE_ENTITY_ITEM, rawKey, deletedAt, tombHlc)
        return
    }
    val canonFeed =
        if (parts[0] == ITEM_TOMBSTONE_MANUAL_PREFIX) {
            null
        } else {
            txCtx.canonicalizeSyncUrlCached(parts[0])
        }
    val canonItem = txCtx.canonicalizeSyncUrlCached(parts[1])
    val candidates =
        cache.findItemCandidates(deterministicItemId(canonFeed, canonItem), canonFeed, canonItem)
    val blockedByNewer = candidates.any { cand ->
        !crdtTombstoneBeatsRecord(tombHlc, maxHlc(cache.stateHlcFor(cand.id), cand.hlc))
    }
    if (blockedByNewer) return
    evictItemTombstoneCandidates(txCtx, cache, candidates, deletedAt, tombHlc, deferredItems)
    txCtx.upsertCleanTombstone(
        TOMBSTONE_ENTITY_ITEM,
        itemNaturalKey(canonFeed, canonItem),
        deletedAt,
        tombHlc,
    )
    if (canonFeed != null) {
        recordMigratedFeedItemTombstone(txCtx, canonFeed, canonItem, deletedAt, tombHlc)
    }
}

private suspend fun evictItemTombstoneCandidates(
    txCtx: SyncTransactionContext,
    cache: TombstoneBatchCache,
    candidates: List<EntryEntity>,
    deletedAt: String,
    tombHlc: String,
    deferredItems: MutableList<DeferredItemCleanup>,
) {
    val historyLookup = cache.itemHistoryLookup()
    for (cand in candidates) {
        val outcome =
            deleteSyncedItemPreservingHistoryBulk(
                txCtx = txCtx,
                entry = cand,
                prevState = cache.stateFor(cand.id),
                initialMemberships = cache.membershipsFor(cand.id),
                detachWantQueues = true,
                syncHlc = tombHlc,
                deletedAtIso = deletedAt,
                historyLookup = historyLookup,
            )
        if (outcome.evicted) {
            txCtx.pullAppliedChanges?.recordDeletion(TOMBSTONE_ENTITY_ITEM, cand.id)
        }
        if (outcome.evicted && outcome.entryPreserved) {
            deferredItems.add(
                DeferredItemCleanup(
                    entryId = cand.id,
                    deletedAt = deletedAt,
                    tombHlc = tombHlc,
                    detachWantQueues = true,
                )
            )
        }
        cache.refreshItemAfterDelete(cand.id, preserved = outcome.entryPreserved)
    }
}

private suspend fun recordMigratedFeedItemTombstone(
    txCtx: SyncTransactionContext,
    canonFeed: String,
    canonItem: String,
    deletedAt: String,
    tombHlc: String,
) {
    val movedFeed = txCtx.feedSourcesById()[deterministicFeedId(canonFeed)]
    if (movedFeed != null && txCtx.canonicalizeSyncUrlCached(movedFeed.feedUrl) != canonFeed) {
        val migratedKey = itemNaturalKey(movedFeed.feedUrl, canonItem)
        txCtx.upsertCleanTombstone(TOMBSTONE_ENTITY_ITEM, migratedKey, deletedAt, tombHlc)
    }
}

private suspend fun applyTagTombstone(
    txCtx: SyncTransactionContext,
    cache: TombstoneBatchCache,
    rawKey: String,
    deletedAt: String,
    tombHlc: String,
) {
    val canonKey = tagNaturalKey(rawKey)
    val wantSlug = "$TAG_SLUG_PREFIX$canonKey"
    val matched = cache.findTagEntries(wantSlug, canonKey)
    if (matched.any { !crdtTombstoneBeatsRecord(tombHlc, it.hlc) }) return
    for (entry in matched) {
        txCtx.dao.deleteEntryCascade(entry.id)
        cache.onTagDeleted(entry.id)
        txCtx.pullAppliedChanges?.recordDeletion(TOMBSTONE_ENTITY_TAG, entry.id)
    }
    txCtx.upsertCleanTombstone(TOMBSTONE_ENTITY_TAG, canonKey, deletedAt, tombHlc)
}

private suspend fun applyCollectionEntryTombstone(
    txCtx: SyncTransactionContext,
    redirects: MergeRedirectIndex,
    rawKey: String,
    deletedAt: String,
    tombHlc: String,
) {
    val parts = rawKey.split('\u0000')
    if (parts.size != 2) return
    val rawCol = parts[0].trim()
    val rawEntry = parts[1].trim()
    val mappedCol =
        canonicalizeLegacyWantCollectionId(txCtx.resolveRedirectOrSelf(redirects, rawCol))
    val colId = txCtx.resolveRedirectOrSelf(redirects, mappedCol)
    val entryId = txCtx.resolveRedirectOrSelf(redirects, rawEntry)
    if (colId.isEmpty() || entryId.isEmpty()) return
    val dao = txCtx.dao
    val existing = dao.getCollectionEntry(colId, entryId)
    if (existing == null || crdtTombstoneBeatsRecord(tombHlc, existing.hlc)) {
        var deletedAny = existing != null
        dao.deleteCollectionEntry(colId, entryId)
        if (rawCol != colId || rawEntry != entryId) {
            val rawExisting = dao.getCollectionEntry(rawCol, rawEntry)
            if (rawExisting == null || crdtTombstoneBeatsRecord(tombHlc, rawExisting.hlc)) {
                deletedAny = deletedAny || rawExisting != null
                dao.deleteCollectionEntry(rawCol, rawEntry)
            }
        }
        val canonKey = collectionEntryNaturalKey(colId, entryId)
        if (deletedAny) {
            txCtx.pullAppliedChanges?.recordDeletion(TOMBSTONE_ENTITY_COLLECTION_ENTRY, canonKey)
        }
        txCtx.upsertCleanTombstone(TOMBSTONE_ENTITY_COLLECTION_ENTRY, canonKey, deletedAt, tombHlc)
    }
}

private suspend fun applyGeneratorTombstone(
    txCtx: SyncTransactionContext,
    redirects: MergeRedirectIndex,
    rawKey: String,
    deletedAt: String,
    tombHlc: String,
) {
    val dao = txCtx.dao
    val cleanRaw = rawKey.trim()
    val colId = txCtx.resolveRedirectOrSelf(redirects, cleanRaw)
    val isProtectedWant =
        colId == WANT_TO_READ_COLLECTION_ID ||
            isLegacyWantCollectionId(colId) ||
            isLegacyWantCollectionId(cleanRaw)
    if (colId.isEmpty() || isProtectedWant) return
    val existing = dao.getCollectionGenerator(colId)
    if (existing != null && !crdtTombstoneBeatsRecord(tombHlc, existing.hlc)) return
    var deletedAny = existing != null
    dao.deleteCollectionGenerator(colId)
    if (cleanRaw != colId) {
        val rawExisting = dao.getCollectionGenerator(cleanRaw)
        if (rawExisting == null || crdtTombstoneBeatsRecord(tombHlc, rawExisting.hlc)) {
            deletedAny = deletedAny || rawExisting != null
            dao.deleteCollectionGenerator(cleanRaw)
        }
    }
    if (deletedAny) {
        txCtx.pullAppliedChanges?.recordDeletion(TOMBSTONE_ENTITY_COLLECTION_GENERATOR, colId)
    }
    txCtx.upsertCleanTombstone(TOMBSTONE_ENTITY_COLLECTION_GENERATOR, colId, deletedAt, tombHlc)
}

private suspend fun applyConsumptionLogTombstone(
    txCtx: SyncTransactionContext,
    rawKey: String,
    deletedAt: String,
    tombHlc: String,
) {
    val logId = rawKey.trim()
    if (logId.isEmpty()) return
    val existing = txCtx.dao.getConsumptionLogById(logId)
    if (existing != null && !crdtTombstoneBeatsRecord(tombHlc, existing.hlc)) return
    txCtx.dao.deleteConsumptionLogById(logId)
    if (existing != null) {
        txCtx.pullAppliedChanges?.recordDeletion(TOMBSTONE_ENTITY_CONSUMPTION_LOG, logId)
    }
    txCtx.upsertCleanTombstone(TOMBSTONE_ENTITY_CONSUMPTION_LOG, logId, deletedAt, tombHlc)
}

private suspend fun applyComparisonTombstone(
    txCtx: SyncTransactionContext,
    rawKey: String,
    deletedAt: String,
    tombHlc: String,
) {
    val compId = rawKey.trim()
    if (compId.isEmpty()) return
    val existing = txCtx.dao.getComparisonById(compId)
    if (existing != null && !crdtTombstoneBeatsRecord(tombHlc, existing.hlc)) return
    txCtx.dao.deleteComparisonById(compId)
    if (existing != null) {
        txCtx.pullAppliedChanges?.recordDeletion(TOMBSTONE_ENTITY_COMPARISON, compId)
        txCtx.invalidateComparisonOrderingRefIndex()
    }
    txCtx.upsertCleanTombstone(TOMBSTONE_ENTITY_COMPARISON, compId, deletedAt, tombHlc)
}

private suspend fun isProtectedTombstoneTarget(
    txCtx: SyncTransactionContext,
    entryId: String,
): Boolean {
    if (entryId in PROTECTED_SYSTEM_COLLECTION_IDS || isLegacyWantCollectionId(entryId)) return true
    val spec = txCtx.specsById()[entryId]
    return spec != null && (spec.isDynamic || spec.role in PROTECTED_TOMBSTONE_ROLES)
}

private suspend fun applyEntryTombstone(
    txCtx: SyncTransactionContext,
    cache: TombstoneBatchCache,
    rawKey: String,
    deletedAt: String,
    tombHlc: String,
    deferred: MutableList<DeferredEntryDelete>,
) {
    val dao = txCtx.dao
    if (isProtectedTombstoneTarget(txCtx, rawKey)) return
    val existing = dao.getEntryById(rawKey)
    val shouldRecordTombstone =
        when {
            existing == null -> {
                true
            }
            !existing.mergedIntoId.isNullOrBlank() -> {
                false
            }
            !crdtTombstoneBeatsRecord(tombHlc, existing.hlc) -> {
                false
            }
            hasCatalogHistoryInTx(txCtx, rawKey, cache.entryHistoryLookup()) -> {
                deferred.add(DeferredEntryDelete(rawKey, deletedAt, tombHlc))
                false
            }
            else -> {
                val hadSpec = rawKey in txCtx.specsById()
                dao.deleteEntryCascade(rawKey)
                cache.onEntryDeleted(rawKey, hadSpec = hadSpec)
                txCtx.pullAppliedChanges?.recordDeletion(TOMBSTONE_ENTITY_ENTRY, rawKey)
                true
            }
        }
    if (shouldRecordTombstone) {
        txCtx.upsertCleanTombstone(TOMBSTONE_ENTITY_ENTRY, rawKey, deletedAt, tombHlc)
    }
}

private suspend fun finalizeDeferredItemCleanups(
    txCtx: SyncTransactionContext,
    deferredItems: List<DeferredItemCleanup>,
) {
    if (deferredItems.isEmpty()) return
    val dao = txCtx.dao
    val liveFeedIds = txCtx.feedSourcesById().keys
    val historyLookup = BulkCatalogHistoryLookup.preload(dao, deferredItems.map { it.entryId })
    for (item in deferredItems) {
        val entry = dao.getEntryById(item.entryId)
        val state = dao.getEntryStateById(item.entryId)
        val liveHlc = entry?.let { maxHlc(state?.hlc, it.hlc) }
        val isLive = entry != null && entry.mergedIntoId.isNullOrBlank()
        val memberships =
            if (isLive) dao.getCollectionEntriesForEntry(item.entryId) else emptyList()
        val keptInLiveFeed =
            !item.detachWantQueues && memberships.any { it.collectionId in liveFeedIds }
        val beatsLive = liveHlc != null && crdtTombstoneBeatsRecord(item.tombHlc, liveHlc)
        if (isLive && !keptInLiveFeed && beatsLive) {
            val outcome =
                deleteSyncedItemPreservingHistoryBulk(
                    txCtx = txCtx,
                    entry = entry,
                    prevState = state,
                    initialMemberships = memberships,
                    detachWantQueues = item.detachWantQueues,
                    syncHlc = item.tombHlc,
                    deletedAtIso = item.deletedAt,
                    historyLookup = historyLookup,
                )
            if (outcome.evicted) {
                txCtx.pullAppliedChanges?.recordDeletion(TOMBSTONE_ENTITY_ITEM, item.entryId)
            }
            txCtx.invalidateKnownEntry(item.entryId)
        }
    }
}

internal suspend fun finalizeDeferredEntryDeletes(
    txCtx: SyncTransactionContext,
    deferredEntryDeletes: List<DeferredEntryDelete>,
): List<DeferredEntryDelete> {
    if (deferredEntryDeletes.isEmpty()) return emptyList()
    val dao = txCtx.dao
    val historyLookup =
        BulkCatalogHistoryLookup.preload(
            dao,
            deferredEntryDeletes.mapNotNull { it.rawKey.trim().takeIf(String::isNotEmpty) },
        )
    val stillDeferred = ArrayList<DeferredEntryDelete>()
    for (item in deferredEntryDeletes) {
        val key = item.rawKey.trim()
        val existing = key.takeIf { it.isNotEmpty() }?.let { dao.getEntryById(it) }
        val canDelete =
            key.isNotEmpty() &&
                !isProtectedTombstoneTarget(txCtx, key) &&
                existing?.mergedIntoId.isNullOrBlank()
        val hlcBeats = existing == null || crdtTombstoneBeatsRecord(item.tombHlc, existing.hlc)
        if (!canDelete || !hlcBeats) continue
        if (!hasCatalogHistoryInTx(txCtx, key, historyLookup)) {
            applyDeferredEntryDeleteInTx(txCtx, key, existing != null, item, historyLookup)
        } else {
            stillDeferred.add(item)
        }
    }
    return stillDeferred
}

private suspend fun applyDeferredEntryDeleteInTx(
    txCtx: SyncTransactionContext,
    key: String,
    existedLocally: Boolean,
    item: DeferredEntryDelete,
    historyLookup: BulkCatalogHistoryLookup,
) {
    if (key in txCtx.specsById()) {
        historyLookup.markGeneratorsMutated()
    }
    txCtx.dao.deleteEntryCascade(key)
    if (existedLocally) {
        txCtx.pullAppliedChanges?.recordDeletion(TOMBSTONE_ENTITY_ENTRY, key)
    }
    historyLookup.markMembershipsMutated()
    txCtx.onSpecDeleted(key)
    txCtx.invalidateKnownEntry(key)
    txCtx.upsertCleanTombstone(
        TOMBSTONE_ENTITY_ENTRY,
        key,
        item.deletedAt,
        item.tombHlc,
    )
}

internal suspend fun resolveEntrySuppression(
    dao: RocheDao,
    pre: PreprocessedWorkEntry,
    ctx: IncomingEntriesMergeCtx,
    sharedPodcastUrls: Set<String>,
): ItemTombstoneAction =
    if (isSuppressedByTombstone(pre.rec, pre.entryHlc, ctx.txCtx)) {
        ItemTombstoneAction.SUPPRESS_ENTRY
    } else {
        resolveItemTombstoneAction(dao, pre, ctx, sharedPodcastUrls)
    }

private suspend fun resolveItemTombstoneAction(
    dao: RocheDao,
    pre: PreprocessedWorkEntry,
    ctx: IncomingEntriesMergeCtx,
    sharedPodcastUrls: Set<String>,
): ItemTombstoneAction {
    val rec = pre.rec
    val omitSharedUrl =
        omitsSharedUrlIdentityForPreprocessed(pre.resolvedKind, pre.normalizedIdents)
    val skipForSharedUrl = omitSharedUrl && pre.canonUrl in sharedPodcastUrls
    val isSpecialEntry = rec.feedSource != null || rec.collectionSpec != null
    val hasNoInboxData = rec.state == null && rec.content == null
    if (isSpecialEntry || hasNoInboxData || skipForSharedUrl) return ItemTombstoneAction.ALLOW

    val parentFeeds = ctx.parentFeedsByEntryId[pre.rawId].orEmpty()
    val matchingTombs =
        if (isEligibleForItemTombstoneCheck(rec, parentFeeds)) {
            findMatchingItemTombstones(pre, parentFeeds, ctx)
        } else {
            emptyList()
        }
    if (matchingTombs.isEmpty()) return ItemTombstoneAction.ALLOW
    val action = applyItemTombstoneDecision(pre, matchingTombs, ctx)
    return if (isSharedWithOtherLiveEntry(dao, pre, omitSharedUrl, action)) {
        ItemTombstoneAction.ALLOW
    } else {
        action
    }
}

private fun isEligibleForItemTombstoneCheck(
    rec: SyncEntryRecordDto,
    parentFeeds: Set<String>,
): Boolean {
    val inboxState = rec.state?.inboxState?.trim()?.lowercase(Locale.ROOT)
    val hasActiveInbox = inboxState == INBOX_STATE_UNREAD || inboxState == INBOX_STATE_DISMISSED
    return parentFeeds.isEmpty() || hasActiveInbox || rec.content != null
}

private suspend fun isSharedWithOtherLiveEntry(
    dao: RocheDao,
    pre: PreprocessedWorkEntry,
    omitSharedUrl: Boolean,
    action: ItemTombstoneAction,
): Boolean {
    if (action == ItemTombstoneAction.ALLOW || !omitSharedUrl) return false
    val cleanUrl = pre.cleanUrl ?: return false
    val canonUrl = pre.canonUrl ?: return false
    return dao.existsOtherLiveEntryWithUrl(pre.rawId, cleanUrl, canonUrl)
}

private suspend fun findMatchingItemTombstones(
    pre: PreprocessedWorkEntry,
    parentFeeds: Set<String>,
    ctx: IncomingEntriesMergeCtx,
): List<TombstoneEntity> {
    val canonUrl = pre.canonUrl
    val keys = LinkedHashSet<String>()
    if (canonUrl != null) {
        if (parentFeeds.isEmpty()) {
            keys.add(itemNaturalKey(null, canonUrl))
        } else {
            parentFeeds.forEach { feedUrl -> keys.add(itemNaturalKey(feedUrl, canonUrl)) }
        }
    }
    ctx.itemDetIdToNatKey[pre.rawId]?.let { keys.add(it) }
    val itemTombs = ctx.txCtx.tombstonesFor(TOMBSTONE_ENTITY_ITEM)
    return keys.mapNotNull { key -> itemTombs[key] }
}

private suspend fun applyItemTombstoneDecision(
    pre: PreprocessedWorkEntry,
    matchingTombs: List<TombstoneEntity>,
    ctx: IncomingEntriesMergeCtx,
): ItemTombstoneAction {
    val rec = pre.rec
    val rawId = pre.rawId
    val stateHlc = rec.state?.let { st -> resolveIncomingStateHlc(ctx.txCtx, rec, st) }
    val maxIncHlc = maxHlc(pre.entryHlc, stateHlc)
    val inboxState = rec.state?.inboxState?.trim()?.lowercase(Locale.ROOT)
    val hasInboxState = inboxState == INBOX_STATE_UNREAD || inboxState == INBOX_STATE_DISMISSED
    val carriesLiveInbox = hasInboxState || rec.content != null || rawId in ctx.incomingWtrEntryIds
    var suppressed = false
    val staleKeys = ArrayList<String>(matchingTombs.size)
    for (tomb in matchingTombs) {
        if (crdtTombstoneBeatsRecord(tomb.hlc, maxIncHlc)) {
            suppressed = true
        } else if (carriesLiveInbox) {
            staleKeys.add(tomb.naturalKey)
        }
    }
    if (!suppressed) {
        for (staleKey in staleKeys) {
            ctx.txCtx.deleteTombstone(TOMBSTONE_ENTITY_ITEM, staleKey)
        }
        return ItemTombstoneAction.ALLOW
    }
    return if (isPureInboxRecord(ctx.txCtx, rec, rawId, ctx.incomingCatalogReferencedIds)) {
        ItemTombstoneAction.SUPPRESS_ENTRY
    } else {
        ItemTombstoneAction.SUPPRESS_INBOX_ONLY
    }
}

private suspend fun isPureInboxRecord(
    txCtx: SyncTransactionContext,
    rec: SyncEntryRecordDto,
    rawId: String,
    incomingCatalogReferencedIds: Set<String>,
): Boolean {
    val metadataKeys =
        when (val meta = rec.metadata) {
            null -> emptyList()
            is JsonObject -> meta.keys.toList()
            else -> return false
        }
    val identSchemes = rec.identifiers.map { it.scheme }
    val isPureByCrdt =
        crdtIsPureInboxRecord(
            kind = rec.kind,
            releaseYear = rec.releaseYear,
            metadataKeys = metadataKeys,
            identSchemes = identSchemes,
        )
    val hasNoHistory = rawId.isEmpty() || !hasCatalogHistoryInTx(txCtx, rawId)
    return isPureByCrdt && rawId !in incomingCatalogReferencedIds && hasNoHistory
}

internal suspend fun isSuppressedByTombstone(
    rec: SyncEntryRecordDto,
    entryHlc: String,
    txCtx: SyncTransactionContext,
): Boolean {
    val rawId = rec.id.trim()
    val suppressedById =
        rawId.isNotEmpty() && txCtx.isSuppressedByTombstone(TOMBSTONE_ENTITY_ENTRY, rawId, entryHlc)
    return suppressedById ||
        isSuppressedByFeedTombstone(rec, entryHlc, txCtx) ||
        isSuppressedByTagTombstone(rec, entryHlc, txCtx)
}

private suspend fun isSuppressedByFeedTombstone(
    rec: SyncEntryRecordDto,
    entryHlc: String,
    txCtx: SyncTransactionContext,
): Boolean {
    val fs = rec.feedSource ?: return false
    val fsHlc =
        if (fs.hlc.isBlank()) {
            entryHlc
        } else {
            txCtx.resolveHlc(fs.hlc, rec.updatedAt ?: rec.createdAt)
        }
    val liveHlc = maxHlc(entryHlc, fsHlc)
    val candidateKeys =
        listOfNotNull(
                feedNaturalKey(fs.feedUrl).takeIf { it.isNotEmpty() },
                rec.id.trim().takeIf { it.isNotEmpty() },
            )
            .distinct()
    return txCtx.isSuppressedByAnyTombstone(TOMBSTONE_ENTITY_FEED, candidateKeys, liveHlc)
}

private suspend fun isSuppressedByTagTombstone(
    rec: SyncEntryRecordDto,
    entryHlc: String,
    txCtx: SyncTransactionContext,
): Boolean {
    val spec = rec.collectionSpec
    if (spec == null || CollectionRole.fromWireValue(spec.role) != CollectionRole.TAG) {
        return false
    }
    return txCtx.isSuppressedByTombstone(TOMBSTONE_ENTITY_TAG, tagNaturalKey(rec.title), entryHlc)
}

internal suspend fun isSpecEntrySuppressedByTombstone(
    rec: SyncEntryRecordDto,
    rawId: String,
    targetId: String,
    effectiveRole: CollectionRole,
    entryHlc: String,
    txCtx: SyncTransactionContext,
): Boolean {
    val entryKeys = listOf(rawId, targetId).filter { it.isNotEmpty() }.distinct()
    return when {
        effectiveRole == CollectionRole.TAG -> {
            val tagBlocked =
                txCtx.isSuppressedByTombstone(
                    TOMBSTONE_ENTITY_TAG,
                    tagNaturalKey(rec.title),
                    entryHlc,
                )
            tagBlocked ||
                txCtx.isSuppressedByAnyTombstone(TOMBSTONE_ENTITY_ENTRY, entryKeys, entryHlc)
        }
        isProtectedSystemCollectionId(targetId) -> {
            false
        }
        else -> {
            txCtx.isSuppressedByAnyTombstone(TOMBSTONE_ENTITY_ENTRY, entryKeys, entryHlc)
        }
    }
}
