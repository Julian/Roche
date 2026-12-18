package com.grayvines.roche.data.sync

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.PROTECTED_SYSTEM_COLLECTION_IDS
import com.grayvines.roche.core.SCHEME_ARXIV
import com.grayvines.roche.core.SCHEME_DOI
import com.grayvines.roche.core.SCHEME_FEED_GUID
import com.grayvines.roche.core.SCHEME_ISBN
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
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.compareHlc
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.deterministicItemId
import com.grayvines.roche.core.deterministicTagId
import com.grayvines.roche.core.extractArxivIdentifier
import com.grayvines.roche.core.feedNaturalKey
import com.grayvines.roche.core.itemNaturalKey
import com.grayvines.roche.core.maxHlc
import com.grayvines.roche.core.normalizeIdentifierScheme
import com.grayvines.roche.core.normalizeTagName
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.core.tagNaturalKey
import com.grayvines.roche.data.catalog.CatalogSyncPort
import com.grayvines.roche.data.catalog.chooseDeterministicEntryId
import com.grayvines.roche.data.catalog.normalizeIdentifierValue
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.MergeRedirectIndex
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.local.deleteEntryCascade
import com.grayvines.roche.data.local.deleteFeedPreservingHistory
import com.grayvines.roche.data.local.deleteItemPreservingHistory
import com.grayvines.roche.data.local.ensureStarredSpecExists
import com.grayvines.roche.data.local.ensureUpNextSpecExists
import com.grayvines.roche.data.local.entryHasCatalogHistory
import com.grayvines.roche.data.local.isDynamic
import com.grayvines.roche.data.remote.PeerSyncRequestDto
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncCollectionEntryDto
import com.grayvines.roche.data.remote.SyncCollectionSpecDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncFeedSourceDto
import com.grayvines.roche.data.remote.SyncTombstoneDto
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.EntryIdentifierDto
import com.grayvines.roche.model.EntryKind
import java.util.Locale
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import uniffi.roche_core.EditMergeAuthority
import uniffi.roche_core_ffi.crdtIsPureInboxRecord
import uniffi.roche_core_ffi.crdtIsReservedSyncIdentScheme
import uniffi.roche_core_ffi.crdtTombstoneBeatsRecord
import uniffi.roche_core_ffi.hlcClampIncomingTimestampIso

internal suspend fun reconcilePeerSyncResponse(
    dao: RocheDao,
    response: PeerSyncResponseDto,
    writeLock: DbWriteLock,
    localPeerId: String = DEFAULT_LOCAL_HLC_NODE,
    sentBatch: TrackedOutgoingSyncBatch = TrackedOutgoingSyncBatch(PeerSyncRequestDto(peerId = "")),
    catalogStore: CatalogSyncPort? = null,
    onEntityStage: (SyncEntityKind) -> Unit = {},
): Map<String, String> {
    require(catalogStore == null || catalogStore.writeLock === writeLock) {
        "CatalogStore must share writeLock"
    }
    catalogStore?.ensureSystemSeeded()
    val serverNode = response.serverPeerId.ifBlank { SERVER_PEER_ID }
    val effectiveLocalPeerId = localPeerId.ifBlank { DEFAULT_LOCAL_HLC_NODE }
    val nowIso = response.syncTimestamp.ifBlank { nowUtcIso() }
    val syncNowMs = System.currentTimeMillis()
    val allRemoteHlcs = collectResponseHlcs(response)

    return writeLock.withWriteTx(dao) {
        dao.ensureStarredSpecExists()
        dao.ensureUpNextSpecExists()
        PersistedHlcClock.witnessInTx(
            dao = dao,
            nodeId = effectiveLocalPeerId,
            remoteHlcValues = allRemoteHlcs,
            nowMs = syncNowMs,
        )
        acknowledgeSentDirtyRows(dao, sentBatch)
        val txCtx =
            SyncTransactionContext(
                dao = dao,
                serverNode = serverNode,
                localPeerId = effectiveLocalPeerId,
                nowIso = nowIso,
                nowMs = syncNowMs,
            )
        reconcilePeerSyncInTx(txCtx, response, catalogStore, onEntityStage)
    }
}

private suspend fun reconcilePeerSyncInTx(
    txCtx: SyncTransactionContext,
    response: PeerSyncResponseDto,
    catalogStore: CatalogSyncPort?,
    onEntityStage: (SyncEntityKind) -> Unit,
): Map<String, String> {
    if (response.tombstones.isNotEmpty()) {
        onEntityStage(SyncEntityKind.DELETIONS)
    }
    val deferred = applyEntryTombstonesInTx(txCtx, response.tombstones)
    txCtx.flushPendingTombstones()
    val mergedEntries = mergeIncomingEntriesInTx(txCtx, response, onEntityStage)
    val remainingEntryDeletes =
        applyGraphTombstonesInTx(
            txCtx = txCtx,
            tombstones = response.tombstones,
            redirects = mergedEntries.redirects,
            deferred = deferred,
        )
    txCtx.flushPendingTombstones()
    mergeIncomingGraphEdgesInTx(
        txCtx = txCtx,
        catalogStore = catalogStore,
        response = response,
        redirects = mergedEntries.redirects,
        suppressedEntryIds = mergedEntries.suppressedEntryIds,
        onEntityStage = onEntityStage,
    )
    finalizeDeferredEntryDeletes(txCtx, remainingEntryDeletes)
    txCtx.flushPendingTombstones()
    if (response.boards.isNotEmpty() || response.boardItemStates.isNotEmpty()) {
        onEntityStage(SyncEntityKind.BOARDS)
    }
    mergeIncomingBoardsInTx(txCtx = txCtx, response = response)
    return mergedEntries.idRemap
}

private fun collectResponseHlcs(response: PeerSyncResponseDto): List<String?> = buildList {
    add(response.serverHlc)
    response.entries.forEach { rec ->
        add(rec.hlc)
        add(rec.state?.hlc)
        add(rec.feedSource?.hlc)
    }
    response.collectionEntries.forEach { add(it.hlc) }
    response.collectionGenerators.forEach { add(it.hlc) }
    response.consumptionLog.forEach { add(it.hlc) }
    response.comparisons.forEach { add(it.hlc) }
    response.tombstones.forEach { add(it.hlc) }
    response.boards.forEach { board ->
        add(board.hlc)
        add(board.snapshotHlc)
    }
    response.boardItemStates.forEach { add(it.hlc) }
}

private suspend fun acknowledgeSentDirtyRows(
    dao: RocheDao,
    sentBatch: TrackedOutgoingSyncBatch,
) {
    acknowledgeSentAndDeferredRows(dao, sentBatch)
}

private class TombstoneBatchCache(
    private val txCtx: SyncTransactionContext,
    private val incomingTombstones: List<SyncTombstoneDto>,
) {
    private val dao: RocheDao = txCtx.dao
    private var itemIndexLoaded = false
    private val feedUrlsByColId = HashMap<String, String>()
    private val membershipsByEntry = HashMap<String, MutableList<String>>()
    private val statesById = HashMap<String, EntryStateEntity>()
    private val entriesById = HashMap<String, EntryEntity>()
    private val entriesByCanonUrl = HashMap<String, MutableList<EntryEntity>>()
    private val urlIdentOwnerByCanonUrl = HashMap<String, String>()
    private var tagEntries: MutableList<Pair<CollectionSpecEntity, EntryEntity>>? = null

    suspend fun findFeed(canonKey: String, rawKey: String = canonKey): FeedSourceEntity? =
        txCtx.findFeedByKeyOrId(canonKey, rawKey)

    fun onFeedDeleted(feedId: String, canonKey: String, matchedFeedUrl: String? = null) {
        txCtx.onFeedDeleted(feedId, canonKey, matchedFeedUrl)
        itemIndexLoaded = false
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

    fun stateHlcFor(entryId: String): String? = statesById[entryId]?.hlc

    suspend fun refreshItemAfterDelete(entryId: String) {
        txCtx.invalidateKnownEntry(entryId)
        if (!itemIndexLoaded) return
        val prevEntry = entriesById.remove(entryId)
        prevEntry
            ?.url
            ?.takeIf { it.isNotBlank() }
            ?.let { rawUrl ->
                entriesByCanonUrl[canonicalizeSyncUrl(rawUrl)]?.removeAll { it.id == entryId }
            }
        val updatedEntry = dao.getEntryById(entryId)?.takeIf { it.mergedIntoId.isNullOrBlank() }
        if (updatedEntry != null) {
            entriesById[entryId] = updatedEntry
            updatedEntry.url
                ?.takeIf { it.isNotBlank() }
                ?.let { rawUrl ->
                    entriesByCanonUrl
                        .getOrPut(canonicalizeSyncUrl(rawUrl)) { ArrayList() }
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
        val updatedCols =
            dao.getCollectionEntriesForEntry(entryId).mapTo(ArrayList()) { it.collectionId }
        membershipsByEntry[entryId] = updatedCols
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
        txCtx.onSpecDeleted(entryId)
        txCtx.invalidateKnownEntry(entryId)
    }

    suspend fun onEntryDeleted(entryId: String) {
        txCtx.onSpecDeleted(entryId)
        refreshItemAfterDelete(entryId)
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
        for (src in txCtx.feedSources()) {
            feedUrlsByColId[src.collectionId] = canonicalizeSyncUrl(src.feedUrl)
        }
        val (detIds, canonItems) = collectIncomingItemTombstoneTargets(incomingTombstones)
        val lookup =
            loadTargetedInboxEntriesByUrls(
                dao = dao,
                canonUrls = canonItems,
                extraEntryIds = detIds,
                txCtx = txCtx,
            )
        urlIdentOwnerByCanonUrl.putAll(lookup.urlIdentOwnerByCanonUrl)
        for (entry in lookup.entriesById.values) {
            if (entry.mergedIntoId.isNullOrBlank()) {
                entriesById[entry.id] = entry
                val canonUrl = canonicalizeSyncUrl(entry.url.orEmpty())
                if (canonUrl.isNotEmpty()) {
                    entriesByCanonUrl.getOrPut(canonUrl) { ArrayList() }.add(entry)
                }
            }
        }
        prefetchItemStatesAndMemberships(entriesById.keys)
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
                membershipsByEntry.getOrPut(mem.entryId) { ArrayList() }.add(mem.collectionId)
            }
        }
    }

    private fun collectIncomingItemTombstoneTargets(
        tombstones: List<SyncTombstoneDto>
    ): Pair<Set<String>, Set<String>> {
        val detIds = LinkedHashSet<String>()
        val canonItems = LinkedHashSet<String>()
        for (tomb in tombstones) {
            if (!tomb.entityType.trim().equals(TOMBSTONE_ENTITY_ITEM, ignoreCase = true)) continue
            val parts = tomb.naturalKey.trim().split('\u0000')
            if (parts.size == 2) {
                val canonFeed =
                    if (parts[0] == ITEM_TOMBSTONE_MANUAL_PREFIX) {
                        null
                    } else {
                        canonicalizeSyncUrl(parts[0])
                    }
                val canonItem = canonicalizeSyncUrl(parts[1])
                detIds.add(deterministicItemId(canonFeed, canonItem))
                if (canonItem.isNotEmpty()) {
                    canonItems.add(canonItem)
                }
            }
        }
        return detIds to canonItems
    }

    private suspend fun membershipsForEntry(entryId: String): List<String> =
        membershipsByEntry[entryId]
            ?: dao.getCollectionEntriesForEntry(entryId)
                .mapTo(ArrayList()) { it.collectionId }
                .also { membershipsByEntry[entryId] = it }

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
            entry.id == urlIdentOwnerId || canonicalizeSyncUrl(entry.url.orEmpty()) == canonItem
        return if (entry.id == detId) {
            true
        } else if (!matchesUrl) {
            false
        } else {
            val entryColIds = membershipsForEntry(entry.id)
            val entryFeeds = entryColIds.mapNotNull { feedUrlsByColId[it] }
            if (canonFeed == null) {
                entryFeeds.isEmpty()
            } else {
                canonFeed in entryFeeds || deterministicFeedId(canonFeed) in entryColIds
            }
        }
    }
}

private data class DeferredEntryDelete(
    val rawKey: String,
    val deletedAt: String,
    val tombHlc: String,
)

private data class DeferredItemCleanup(
    val entryId: String,
    val deletedAt: String,
    val tombHlc: String,
    val detachWantQueues: Boolean,
)

private data class DeferredTombstoneCleanups(
    val entryDeletes: MutableList<DeferredEntryDelete> = ArrayList(),
    val itemCleanups: MutableList<DeferredItemCleanup> = ArrayList(),
)

private suspend fun applyEntryTombstonesInTx(
    txCtx: SyncTransactionContext,
    tombstones: List<SyncTombstoneDto>,
): DeferredTombstoneCleanups {
    val deferred = DeferredTombstoneCleanups()
    if (tombstones.isEmpty()) return deferred
    val cache = TombstoneBatchCache(txCtx, tombstones)
    for (tomb in tombstones) {
        val rawKey = tomb.naturalKey.trim()
        if (rawKey.isEmpty()) continue
        val deletedAt = hlcClampIncomingTimestampIso(tomb.deletedAt, txCtx.nowMs) ?: txCtx.nowIso
        val tombHlc = txCtx.resolveHlc(tomb.hlc, deletedAt)
        when (tomb.entityType.trim().lowercase(Locale.ROOT)) {
            TOMBSTONE_ENTITY_FEED ->
                applyFeedTombstone(txCtx, cache, rawKey, deletedAt, tombHlc, deferred.itemCleanups)
            TOMBSTONE_ENTITY_ITEM ->
                applyItemTombstone(txCtx, cache, rawKey, deletedAt, tombHlc, deferred.itemCleanups)
            TOMBSTONE_ENTITY_TAG -> applyTagTombstone(txCtx, cache, rawKey, deletedAt, tombHlc)
            TOMBSTONE_ENTITY_ENTRY ->
                applyEntryTombstone(txCtx, cache, rawKey, deletedAt, tombHlc, deferred.entryDeletes)
            TOMBSTONE_TYPE_BOARD -> applyBoardTombstoneInTx(txCtx, rawKey, deletedAt, tombHlc)
        }
    }
    return deferred
}

private suspend fun applyGraphTombstonesInTx(
    txCtx: SyncTransactionContext,
    tombstones: List<SyncTombstoneDto>,
    redirects: MergeRedirectIndex,
    deferred: DeferredTombstoneCleanups,
): List<DeferredEntryDelete> {
    for (tomb in tombstones) {
        val rawKey = tomb.naturalKey.trim()
        if (rawKey.isEmpty()) continue
        val deletedAt = hlcClampIncomingTimestampIso(tomb.deletedAt, txCtx.nowMs) ?: txCtx.nowIso
        val tombHlc = txCtx.resolveHlc(tomb.hlc, deletedAt)
        when (tomb.entityType.trim().lowercase(Locale.ROOT)) {
            TOMBSTONE_ENTITY_COLLECTION_ENTRY ->
                applyCollectionEntryTombstone(txCtx, redirects, rawKey, deletedAt, tombHlc)
            TOMBSTONE_ENTITY_COLLECTION_GENERATOR ->
                applyGeneratorTombstone(txCtx, redirects, rawKey, deletedAt, tombHlc)
            TOMBSTONE_ENTITY_CONSUMPTION_LOG ->
                applyConsumptionLogTombstone(txCtx, rawKey, deletedAt, tombHlc)
            TOMBSTONE_ENTITY_COMPARISON ->
                applyComparisonTombstone(txCtx, rawKey, deletedAt, tombHlc)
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
    val dao = txCtx.dao
    val parts = rawKey.split('\u0000')
    if (parts.size != 2) {
        txCtx.upsertCleanTombstone(TOMBSTONE_ENTITY_ITEM, rawKey, deletedAt, tombHlc)
        return
    }
    val canonFeed =
        if (parts[0] == ITEM_TOMBSTONE_MANUAL_PREFIX) null else canonicalizeSyncUrl(parts[0])
    val canonItem = canonicalizeSyncUrl(parts[1])
    val canonKey = itemNaturalKey(canonFeed, canonItem)
    val detId = deterministicItemId(canonFeed, canonItem)

    val candidates = cache.findItemCandidates(detId, canonFeed, canonItem)
    val blockedByNewer = candidates.any { cand ->
        val liveHlc = maxHlc(cache.stateHlcFor(cand.id), cand.hlc)
        !crdtTombstoneBeatsRecord(tombHlc, liveHlc)
    }
    if (blockedByNewer) return
    for (cand in candidates) {
        val evicted =
            dao.deleteItemPreservingHistory(
                itemId = cand.id,
                recordTombstones = false,
                hlcOverride = tombHlc,
                deletedAtIso = deletedAt,
                isSyncReplay = true,
            )
        if (evicted && dao.getEntryById(cand.id) != null) {
            deferredItems.add(
                DeferredItemCleanup(
                    entryId = cand.id,
                    deletedAt = deletedAt,
                    tombHlc = tombHlc,
                    detachWantQueues = true,
                )
            )
        }
        cache.refreshItemAfterDelete(cand.id)
    }
    txCtx.upsertCleanTombstone(TOMBSTONE_ENTITY_ITEM, canonKey, deletedAt, tombHlc)
    if (canonFeed != null) {
        recordMigratedFeedItemTombstone(txCtx, canonFeed, canonItem, deletedAt, tombHlc)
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
    if (movedFeed != null && canonicalizeSyncUrl(movedFeed.feedUrl) != canonFeed) {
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
    val colId = txCtx.resolveRedirectOrSelf(redirects, rawCol)
    val entryId = txCtx.resolveRedirectOrSelf(redirects, rawEntry)
    if (colId.isEmpty() || entryId.isEmpty()) return
    val dao = txCtx.dao
    val existing = dao.getCollectionEntry(colId, entryId)
    if (existing == null || crdtTombstoneBeatsRecord(tombHlc, existing.hlc)) {
        dao.deleteCollectionEntry(colId, entryId)
        if (rawCol != colId || rawEntry != entryId) {
            val rawExisting = dao.getCollectionEntry(rawCol, rawEntry)
            if (rawExisting == null || crdtTombstoneBeatsRecord(tombHlc, rawExisting.hlc)) {
                dao.deleteCollectionEntry(rawCol, rawEntry)
            }
        }
        val canonKey = collectionEntryNaturalKey(colId, entryId)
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
    if (colId.isEmpty()) return
    val existing = dao.getCollectionGenerator(colId)
    if (existing != null && !crdtTombstoneBeatsRecord(tombHlc, existing.hlc)) return
    dao.deleteCollectionGenerator(colId)
    if (cleanRaw != colId) {
        val rawExisting = dao.getCollectionGenerator(cleanRaw)
        if (rawExisting == null || crdtTombstoneBeatsRecord(tombHlc, rawExisting.hlc)) {
            dao.deleteCollectionGenerator(cleanRaw)
        }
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
    txCtx.upsertCleanTombstone(TOMBSTONE_ENTITY_COMPARISON, compId, deletedAt, tombHlc)
}

private suspend fun isProtectedTombstoneTarget(
    txCtx: SyncTransactionContext,
    entryId: String,
): Boolean {
    if (entryId in PROTECTED_SYSTEM_COLLECTION_IDS) return true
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
            dao.entryHasCatalogHistory(rawKey) -> {
                deferred.add(DeferredEntryDelete(rawKey, deletedAt, tombHlc))
                false
            }
            else -> {
                dao.deleteEntryCascade(rawKey)
                cache.onEntryDeleted(rawKey)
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
    val specsById = txCtx.specsById()
    val liveFeedIds = txCtx.feedSourcesById().keys
    for (item in deferredItems) {
        val entry = dao.getEntryById(item.entryId)
        val state = dao.getEntryStateById(item.entryId)
        val liveHlc = entry?.let { maxHlc(state?.hlc, it.hlc) }
        val isLive = entry != null && entry.mergedIntoId.isNullOrBlank()
        val keptInLiveFeed =
            !item.detachWantQueues &&
                dao.getCollectionEntriesForEntry(item.entryId).any {
                    it.collectionId in liveFeedIds
                }
        val beatsLive = liveHlc != null && crdtTombstoneBeatsRecord(item.tombHlc, liveHlc)
        if (isLive && !keptInLiveFeed && beatsLive) {
            dao.deleteItemPreservingHistory(
                itemId = item.entryId,
                recordTombstones = false,
                detachWantQueues = item.detachWantQueues,
                hlcOverride = item.tombHlc,
                preloadedSpecsById = specsById,
                deletedAtIso = item.deletedAt,
                isSyncReplay = true,
            )
            txCtx.invalidateKnownEntry(item.entryId)
        }
    }
}

private suspend fun finalizeDeferredEntryDeletes(
    txCtx: SyncTransactionContext,
    deferredEntryDeletes: List<DeferredEntryDelete>,
): List<DeferredEntryDelete> {
    if (deferredEntryDeletes.isEmpty()) return emptyList()
    val dao = txCtx.dao
    val stillDeferred = ArrayList<DeferredEntryDelete>()
    for (item in deferredEntryDeletes) {
        val key = item.rawKey.trim()
        val existing = key.takeIf { it.isNotEmpty() }?.let { dao.getEntryById(it) }
        val canDelete =
            key.isNotEmpty() &&
                !isProtectedTombstoneTarget(txCtx, key) &&
                existing?.mergedIntoId.isNullOrBlank()
        val hlcBeats = existing == null || crdtTombstoneBeatsRecord(item.tombHlc, existing.hlc)
        if (canDelete && hlcBeats) {
            if (!dao.entryHasCatalogHistory(key)) {
                dao.deleteEntryCascade(key)
                txCtx.onSpecDeleted(key)
                txCtx.invalidateKnownEntry(key)
                txCtx.upsertCleanTombstone(
                    TOMBSTONE_ENTITY_ENTRY,
                    key,
                    item.deletedAt,
                    item.tombHlc,
                )
            } else {
                stillDeferred.add(item)
            }
        }
    }
    return stillDeferred
}

private val PROTECTED_TOMBSTONE_ROLES = setOf("system", "feed", "tag")

private enum class ItemTombstoneAction {
    ALLOW,
    SUPPRESS_INBOX_ONLY,
    SUPPRESS_ENTRY,
}

private data class MergedIncomingEntriesResult(
    val redirects: MergeRedirectIndex,
    val suppressedEntryIds: Set<String>,
    val idRemap: Map<String, String> = emptyMap(),
)

internal data class IncomingEntriesMergeCtx(
    val txCtx: SyncTransactionContext,
    val itemDetIdToNatKey: MutableMap<String, String>,
    val existingFeedIds: Set<String>,
    val movedFeedsById: MutableMap<String, String>,
    val deferredFeedUrlIds: MutableSet<String>,
    val syncedFeedIds: MutableSet<String>,
    val parentFeedsByEntryId: Map<String, Set<String>>,
    val incomingWtrEntryIds: Set<String>,
    val incomingCatalogReferencedIds: Set<String>,
    val idRemap: MutableMap<String, String>,
    val suppressedEntryIds: MutableSet<String>,
)

private suspend fun mergeIncomingEntriesInTx(
    txCtx: SyncTransactionContext,
    response: PeerSyncResponseDto,
    onEntityStage: (SyncEntityKind) -> Unit,
): MergedIncomingEntriesResult {
    val dao = txCtx.dao
    if (response.entries.isEmpty()) {
        val needsRedirects =
            listOf(
                    response.collectionEntries,
                    response.consumptionLog,
                    response.comparisons,
                    response.collectionGenerators,
                    response.tombstones,
                )
                .any { it.isNotEmpty() }
        val mergeRedirects =
            if (needsRedirects) MergeRedirectIndex.load(dao) else MergeRedirectIndex.EMPTY
        return MergedIncomingEntriesResult(
            redirects = mergeRedirects,
            suppressedEntryIds = emptySet(),
        )
    }
    val ctx = buildIncomingEntriesMergeCtx(txCtx, response)
    val explicitMerges = ArrayList<Pair<String, String>>()
    mergeOrderedIncomingEntries(dao, response.entries, ctx, explicitMerges, onEntityStage)

    val mergeRedirects = MergeRedirectIndex.load(dao)
    val combinedRedirects = MergeRedirectIndex(ctx.idRemap).mergedWith(mergeRedirects)
    val arrivedIds = HashSet<String>(response.entries.size + ctx.idRemap.size)
    for (rec in response.entries) {
        val rawId = rec.id.trim()
        if (rawId.isNotEmpty()) {
            arrivedIds.add(rawId)
        }
    }
    arrivedIds.addAll(ctx.idRemap.values)
    foldIncomingAndDeferredMerges(
        txCtx = txCtx,
        explicitMerges = explicitMerges,
        mergeRedirects = mergeRedirects,
        combinedRedirects = combinedRedirects,
        arrivedIds = arrivedIds,
    )
    return MergedIncomingEntriesResult(
        redirects = combinedRedirects,
        suppressedEntryIds = ctx.suppressedEntryIds,
        idRemap = ctx.idRemap,
    )
}

private data class PartitionedIncomingEntries(
    val existingFeeds: List<SyncEntryRecordDto>,
    val newFeeds: List<SyncEntryRecordDto>,
    val specEntries: List<SyncEntryRecordDto>,
    val workEntries: List<SyncEntryRecordDto>,
    val pendingMerges: List<SyncEntryRecordDto>,
    val hasAnyFeed: Boolean,
    val hasAnyCollection: Boolean,
    val hasAnyItem: Boolean,
)

private fun partitionIncomingEntries(
    entries: List<SyncEntryRecordDto>,
    existingFeedIds: Set<String>,
): PartitionedIncomingEntries {
    val existingFeeds = ArrayList<SyncEntryRecordDto>()
    val newFeeds = ArrayList<SyncEntryRecordDto>()
    val specEntries = ArrayList<SyncEntryRecordDto>()
    val workEntries = ArrayList<SyncEntryRecordDto>()
    val pendingMerges = ArrayList<SyncEntryRecordDto>()
    var hasAnyFeed = false
    var hasAnyCollection = false
    var hasAnyItem = false
    for (rec in entries) {
        when {
            rec.feedSource != null -> hasAnyFeed = true
            rec.collectionSpec != null -> hasAnyCollection = true
            else -> hasAnyItem = true
        }
        when {
            !rec.mergedIntoId.isNullOrBlank() -> pendingMerges.add(rec)
            rec.feedSource != null && rec.id.trim() in existingFeedIds -> existingFeeds.add(rec)
            rec.feedSource != null -> newFeeds.add(rec)
            rec.collectionSpec != null -> specEntries.add(rec)
            else -> workEntries.add(rec)
        }
    }
    return PartitionedIncomingEntries(
        existingFeeds = existingFeeds,
        newFeeds = newFeeds,
        specEntries = specEntries,
        workEntries = workEntries,
        pendingMerges = pendingMerges,
        hasAnyFeed = hasAnyFeed,
        hasAnyCollection = hasAnyCollection,
        hasAnyItem = hasAnyItem,
    )
}

private suspend fun mergeOrderedIncomingEntries(
    dao: RocheDao,
    entries: List<SyncEntryRecordDto>,
    ctx: IncomingEntriesMergeCtx,
    explicitMerges: MutableList<Pair<String, String>>,
    onEntityStage: (SyncEntityKind) -> Unit,
) {
    val partitioned = partitionIncomingEntries(entries, ctx.existingFeedIds)
    if (partitioned.hasAnyFeed) {
        onEntityStage(SyncEntityKind.FEEDS)
    }
    mergeExistingFeedsWithRetries(dao, partitioned.existingFeeds, ctx)
    for (rec in partitioned.newFeeds) {
        mergeIncomingFeedEntry(dao, rec, ctx)
    }
    for (chunk in ctx.syncedFeedIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        dao.clearFallbackFeedTitleForFeeds(chunk)
    }
    enforceMovedFeedItemTombstones(dao, ctx)
    if (partitioned.hasAnyCollection) {
        onEntityStage(SyncEntityKind.COLLECTIONS)
    }
    for (rec in partitioned.specEntries) {
        mergeIncomingSpecEntry(dao, rec, ctx)
    }
    if (partitioned.hasAnyItem) {
        onEntityStage(SyncEntityKind.ITEMS)
    }
    mergeWorkEntriesBatchInTx(dao, partitioned.workEntries, ctx)
    for (rec in partitioned.pendingMerges) {
        mergePendingRedirectEntry(dao, rec, ctx)?.let(explicitMerges::add)
    }
}

private suspend fun mergeExistingFeedsWithRetries(
    dao: RocheDao,
    existingFeeds: List<SyncEntryRecordDto>,
    ctx: IncomingEntriesMergeCtx,
) {
    var pending = existingFeeds
    while (pending.isNotEmpty()) {
        ctx.deferredFeedUrlIds.clear()
        for (rec in pending) {
            mergeIncomingFeedEntry(dao, rec, ctx)
        }
        val nextPending = pending.filter { it.id.trim() in ctx.deferredFeedUrlIds }
        if (nextPending.isEmpty() || nextPending.size >= pending.size) break
        pending = nextPending
    }
}

private suspend fun enforceMovedFeedItemTombstones(dao: RocheDao, ctx: IncomingEntriesMergeCtx) {
    for ((feedId, newCanonUrl) in ctx.movedFeedsById) {
        if (newCanonUrl.isEmpty()) continue
        for (member in dao.getCollectionMemberships(feedId)) {
            enforceMovedMemberTombstone(dao, member.entryId, newCanonUrl, ctx)
        }
    }
}

private suspend fun enforceMovedMemberTombstone(
    dao: RocheDao,
    entryId: String,
    newCanonFeedUrl: String,
    ctx: IncomingEntriesMergeCtx,
) {
    val entry = dao.getEntryById(entryId)?.takeIf { it.mergedIntoId.isNullOrBlank() } ?: return
    val state = dao.getEntryStateById(entryId) ?: return
    val isLiveInbox =
        state.inboxState == INBOX_STATE_UNREAD || state.inboxState == INBOX_STATE_DISMISSED
    val canonItem = if (isLiveInbox) canonicalizeSyncUrl(entry.url.orEmpty()) else ""
    val tomb =
        if (canonItem.isNotEmpty()) {
            ctx.txCtx
                .tombstonesFor(TOMBSTONE_ENTITY_ITEM)[itemNaturalKey(newCanonFeedUrl, canonItem)]
        } else {
            null
        }
    if (tomb != null) {
        val liveHlc = maxHlc(state.hlc, entry.hlc)
        if (crdtTombstoneBeatsRecord(tomb.hlc, liveHlc)) {
            dao.deleteItemPreservingHistory(
                itemId = entryId,
                recordTombstones = false,
                hlcOverride = tomb.hlc,
                deletedAtIso = tomb.deletedAt,
                isSyncReplay = true,
            )
            ctx.txCtx.invalidateKnownEntry(entryId)
        } else {
            ctx.txCtx.deleteTombstone(TOMBSTONE_ENTITY_ITEM, tomb.naturalKey)
        }
    }
}

private suspend fun foldIncomingAndDeferredMerges(
    txCtx: SyncTransactionContext,
    explicitMerges: List<Pair<String, String>>,
    mergeRedirects: MergeRedirectIndex,
    combinedRedirects: MergeRedirectIndex,
    arrivedIds: Set<String>,
) {
    val pendingFolds =
        collectPendingMergeFolds(
            explicitMerges = explicitMerges,
            mergeRedirects = mergeRedirects,
            combinedRedirects = combinedRedirects,
            arrivedIds = arrivedIds,
        )
    if (pendingFolds.isEmpty()) return
    val dao = txCtx.dao
    val foldCache = DuplicateFoldBatchCache(dao)
    val membershipTombstones = txCtx.tombstonesFor(TOMBSTONE_ENTITY_COLLECTION_ENTRY)
    for ((dupId, canonId) in pendingFolds) {
        if (canFoldDuplicateEntries(dao, dupId, canonId)) {
            foldMergedDuplicateInDao(
                dao = dao,
                dupId = dupId,
                canonId = canonId,
                nowIso = txCtx.nowIso,
                cache = foldCache,
                collectionEntryTombstones = membershipTombstones,
            )
            txCtx.refreshSpecIfLoaded(dupId)
        }
    }
}

private fun collectPendingMergeFolds(
    explicitMerges: List<Pair<String, String>>,
    mergeRedirects: MergeRedirectIndex,
    combinedRedirects: MergeRedirectIndex,
    arrivedIds: Set<String>,
): Map<String, String> {
    val pending = LinkedHashMap<String, String>()
    for ((dupId, rawCanonId) in explicitMerges) {
        val canonId = combinedRedirects.resolve(rawCanonId)
        if (canonId.isNotEmpty() && canonId != dupId) {
            pending[dupId] = canonId
        }
    }
    if (arrivedIds.isNotEmpty()) {
        for ((dupId, rawCanonId) in mergeRedirects.redirects) {
            val canonId = combinedRedirects.resolve(rawCanonId)
            val touchesArrived = canonId in arrivedIds || rawCanonId in arrivedIds
            if (touchesArrived && canonId != dupId && dupId !in pending) {
                pending[dupId] = canonId
            }
        }
    }
    return pending
}

private suspend fun buildIncomingEntriesMergeCtx(
    txCtx: SyncTransactionContext,
    response: PeerSyncResponseDto,
): IncomingEntriesMergeCtx {
    val existingFeedSources = txCtx.feedSources().toList()
    val existingFeedIds =
        existingFeedSources.mapTo(HashSet(existingFeedSources.size)) { it.collectionId }
    val feedUrlsByColId = buildFeedUrlLookup(existingFeedSources, response.entries)
    val parentFeedsByEntryId =
        buildParentFeedUrlsByEntry(
            dao = txCtx.dao,
            incomingEntries = response.entries,
            incomingMemberships = response.collectionEntries,
            feedUrlsByColId = feedUrlsByColId,
        )
    val wantColIds = resolveWantCollectionIds(txCtx, response.entries)
    val incomingWtrEntryIds =
        response.collectionEntries
            .filter { it.collectionId.trim() in wantColIds }
            .mapTo(HashSet()) { it.entryId.trim() }
    val itemTombs = txCtx.tombstonesFor(TOMBSTONE_ENTITY_ITEM)
    return IncomingEntriesMergeCtx(
        txCtx = txCtx,
        itemDetIdToNatKey = buildItemTombstoneDetIdMap(itemTombs.keys),
        existingFeedIds = existingFeedIds,
        movedFeedsById = LinkedHashMap(),
        deferredFeedUrlIds = HashSet(),
        syncedFeedIds = LinkedHashSet(),
        parentFeedsByEntryId = parentFeedsByEntryId,
        incomingWtrEntryIds = incomingWtrEntryIds,
        incomingCatalogReferencedIds = collectIncomingCatalogRefIds(response),
        idRemap = HashMap(),
        suppressedEntryIds = HashSet(),
    )
}

private suspend fun resolveWantCollectionIds(
    txCtx: SyncTransactionContext,
    incomingEntries: List<SyncEntryRecordDto>,
): Set<String> = buildSet {
    add(WANT_TO_READ_COLLECTION_ID)
    for (spec in txCtx.specsById().values) {
        if (CollectionRole.fromWireValue(spec.role) == CollectionRole.WANT) {
            add(spec.collectionId)
        }
    }
    for (rec in incomingEntries) {
        val spec = rec.collectionSpec ?: continue
        if (CollectionRole.fromWireValue(spec.role) == CollectionRole.WANT) {
            val cleanId = rec.id.trim()
            if (cleanId.isNotEmpty()) add(cleanId)
        }
    }
}

private fun buildItemTombstoneDetIdMap(itemKeys: Set<String>): MutableMap<String, String> =
    HashMap<String, String>(itemKeys.size).apply {
        for (natKey in itemKeys) {
            val parts = natKey.split('\u0000')
            if (parts.size == 2) {
                val canonFeed =
                    if (parts[0] == ITEM_TOMBSTONE_MANUAL_PREFIX) {
                        null
                    } else {
                        canonicalizeSyncUrl(parts[0])
                    }
                val canonItem = canonicalizeSyncUrl(parts[1])
                put(deterministicItemId(canonFeed, canonItem), natKey)
            }
        }
    }

private fun buildFeedUrlLookup(
    existingFeedSources: List<FeedSourceEntity>,
    incomingEntries: List<SyncEntryRecordDto>,
): Map<String, String> = buildMap {
    for (src in existingFeedSources) {
        put(src.collectionId, canonicalizeSyncUrl(src.feedUrl))
    }
    for (rec in incomingEntries) {
        val fs = rec.feedSource ?: continue
        val cleanId = rec.id.trim()
        val canonUrl = canonicalizeSyncUrl(fs.feedUrl)
        if (cleanId.isNotEmpty() && canonUrl.isNotEmpty()) {
            put(cleanId, canonUrl)
        }
    }
}

private suspend fun buildParentFeedUrlsByEntry(
    dao: RocheDao,
    incomingEntries: List<SyncEntryRecordDto>,
    incomingMemberships: List<SyncCollectionEntryDto>,
    feedUrlsByColId: Map<String, String>,
): Map<String, Set<String>> {
    if (feedUrlsByColId.isEmpty()) return emptyMap()
    val result = HashMap<String, MutableSet<String>>()
    val candidateEntryIds =
        incomingEntries
            .asSequence()
            .filter { rec ->
                val isPlain = rec.feedSource == null && rec.collectionSpec == null
                isPlain && (rec.state != null || rec.content != null)
            }
            .map { it.id.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
    for (chunk in candidateEntryIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (mem in dao.getMembershipsByEntryIds(chunk)) {
            val feedUrl = feedUrlsByColId[mem.collectionId] ?: continue
            result.getOrPut(mem.entryId) { HashSet() }.add(feedUrl)
        }
    }
    for (ce in incomingMemberships) {
        val feedUrl = feedUrlsByColId[ce.collectionId.trim()] ?: continue
        val entryId = ce.entryId.trim()
        if (entryId.isNotEmpty()) {
            result.getOrPut(entryId) { HashSet() }.add(feedUrl)
        }
    }
    return result
}

private fun collectIncomingCatalogRefIds(response: PeerSyncResponseDto): Set<String> = buildSet {
    response.consumptionLog.forEach { log ->
        log.entryId.trim().takeIf { it.isNotEmpty() }?.let(::add)
    }
    response.collectionGenerators.forEach { gen ->
        gen.currentEntryId?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
    }
    response.comparisons.forEach { comp ->
        comp.scopeCollectionId?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
        comp.ordering.flatten().forEach { id -> id.trim().takeIf { it.isNotEmpty() }?.let(::add) }
    }
}

private suspend fun mergeIncomingFeedEntry(
    dao: RocheDao,
    rec: SyncEntryRecordDto,
    ctx: IncomingEntriesMergeCtx,
) {
    val fsDto = rec.feedSource ?: return
    val trimmedUrl = fsDto.feedUrl.trim()
    if (trimmedUrl.isEmpty()) return
    val entryHlc = ctx.txCtx.resolveHlc(rec.hlc, rec.updatedAt ?: rec.createdAt)
    val rawId = rec.id.trim()
    if (isSuppressedByTombstone(rec, entryHlc, ctx.txCtx)) {
        rawId.takeIf { it.isNotEmpty() }?.let(ctx.suppressedEntryIds::add)
    } else {
        val targetId = resolveAcceptableFeedTargetId(dao, rawId, trimmedUrl, ctx.txCtx)
        if (targetId != null) {
            upsertAcceptedFeedEntry(dao, rec, fsDto, rawId, targetId, entryHlc, ctx)
        }
    }
}

private suspend fun upsertAcceptedFeedEntry(
    dao: RocheDao,
    rec: SyncEntryRecordDto,
    fsDto: SyncFeedSourceDto,
    rawId: String,
    targetId: String,
    entryHlc: String,
    ctx: IncomingEntriesMergeCtx,
) {
    if (rawId.isNotEmpty() && rawId != targetId) {
        ctx.idRemap[rawId] = targetId
    }
    mergeIncomingFeedSourceInDao(dao, targetId, rec, fsDto, entryHlc, ctx)
}

private suspend fun resolveAcceptableFeedTargetId(
    dao: RocheDao,
    rawId: String,
    trimmedFeedUrl: String,
    txCtx: SyncTransactionContext,
): String? {
    val feedByCanon = txCtx.feedIdByCanonUrl()
    val targetId = resolveFeedTargetId(txCtx, rawId, trimmedFeedUrl, feedByCanon)
    if (isProtectedSystemCollectionId(targetId)) return null
    val existingFeed = txCtx.feedSourcesById()[targetId]
    val existingSpec = txCtx.specsById()[targetId]
    val specConflicts = existingSpec != null && existingSpec.role != TOMBSTONE_ENTITY_FEED
    val urlBlocked =
        existingFeed == null && !canAcceptSyncedFeedUrl(targetId, null, trimmedFeedUrl, feedByCanon)
    return if (specConflicts || urlBlocked) null else targetId
}

private suspend fun resolveFeedTargetId(
    txCtx: SyncTransactionContext,
    rawId: String,
    trimmedFeedUrl: String,
    feedByCanon: Map<String, String>,
): String {
    val dao = txCtx.dao
    if (rawId.isNotEmpty() && dao.getEntryById(rawId) != null) {
        return txCtx.followMergedId(rawId) ?: rawId
    }
    val canonUrl = canonicalizeSyncUrl(trimmedFeedUrl)
    return feedByCanon[canonUrl] ?: rawId.ifEmpty { allocateUnoccupiedFeedId(dao, canonUrl) }
}

private suspend fun mergeIncomingSpecEntry(
    dao: RocheDao,
    rec: SyncEntryRecordDto,
    ctx: IncomingEntriesMergeCtx,
) {
    val specDto = rec.collectionSpec ?: return
    val cleanTitle = rec.title.trim()
    val effectiveRole =
        if (cleanTitle.isEmpty()) null else resolveAcceptedCollectionRole(rec, specDto)
    if (effectiveRole == null) return
    val rawId = rec.id.trim()
    val entryHlc = ctx.txCtx.resolveHlc(rec.hlc, rec.updatedAt ?: rec.createdAt)
    val targetId =
        resolveCollectionSpecTargetId(ctx.txCtx, rawId, cleanTitle, specDto, effectiveRole)
    if (targetId != null) {
        val suppressed =
            isSpecEntrySuppressedByTombstone(
                rec,
                rawId,
                targetId,
                effectiveRole,
                entryHlc,
                ctx.txCtx,
            )
        if (suppressed) {
            rawId.takeIf { it.isNotEmpty() }?.let(ctx.suppressedEntryIds::add)
        } else {
            upsertAcceptedSpecEntry(
                dao,
                rec,
                specDto,
                effectiveRole,
                cleanTitle,
                rawId,
                targetId,
                entryHlc,
                ctx,
            )
        }
    }
}

private suspend fun upsertAcceptedSpecEntry(
    dao: RocheDao,
    rec: SyncEntryRecordDto,
    specDto: SyncCollectionSpecDto,
    effectiveRole: CollectionRole,
    cleanTitle: String,
    rawId: String,
    targetId: String,
    entryHlc: String,
    ctx: IncomingEntriesMergeCtx,
) {
    val existingEntry = dao.getEntryById(targetId)
    val badExistingTarget =
        existingEntry != null &&
            (EntryKind.fromWireValue(existingEntry.kind) != EntryKind.COLLECTION ||
                !existingEntry.mergedIntoId.isNullOrBlank())
    if (badExistingTarget) return
    if (rawId.isNotEmpty() && rawId != targetId) {
        ctx.idRemap[rawId] = targetId
    }
    if (isProtectedSystemCollectionId(targetId) && existingEntry != null) return
    val outcome =
        buildMergedEntryOutcome(
            rec = rec,
            targetId = targetId,
            resolvedKind = EntryKind.COLLECTION,
            cleanTitle = cleanTitle,
            entryHlc = entryHlc,
            existing = existingEntry,
            txCtx = ctx.txCtx,
        )
    upsertEntryDirect(dao, outcome.entity, existingEntry)
    ctx.txCtx.onEntryUpserted(outcome.entity.id)
    mergeIncomingSpecInDao(
        txCtx = ctx.txCtx,
        targetId = targetId,
        specDto = specDto,
        effectiveRole = effectiveRole,
        resolvedKind = EntryKind.COLLECTION,
        existingEntry = existingEntry,
        entryIncomingWins = outcome.metadataIncomingWins,
        mergedEntryTitle = outcome.entity.title,
    )
}

private suspend fun resolveCollectionSpecTargetId(
    txCtx: SyncTransactionContext,
    rawId: String,
    cleanTitle: String,
    specDto: SyncCollectionSpecDto,
    effectiveRole: CollectionRole,
): String? {
    val dao = txCtx.dao
    if (effectiveRole == CollectionRole.TAG) {
        return resolveTagTargetId(txCtx, rawId, cleanTitle)
    }
    val cleanSlug = specDto.slug?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
    val requestedId = rawId.ifEmpty {
        deriveManualCollectionId(cleanSlug, cleanTitle, effectiveRole)
    }
    val specsById = txCtx.specsById()
    val existingSpec = requestedId?.let { id ->
        specsById[id] ?: cleanSlug?.let { dao.getCollectionSpecBySlug(it) }
    }
    return when {
        requestedId == null -> null
        existingSpec == null -> requestedId
        existingSpec.isDynamic || existingSpec.role in PROTECTED_TOMBSTONE_ROLES -> null
        else -> existingSpec.collectionId
    }
}

private suspend fun resolveTagTargetId(
    txCtx: SyncTransactionContext,
    rawId: String,
    cleanTitle: String,
): String {
    val dao = txCtx.dao
    val normTag = normalizeTagName(cleanTitle)
    val detId = deterministicTagId(normTag)
    val tagSlug = "$TAG_SLUG_PREFIX$normTag"
    val existingByRaw = rawId.takeIf { it.isNotEmpty() && isLiveTagEntry(txCtx, it) }
    val existingByDet = detId.takeIf { isLiveTagEntry(txCtx, it) }
    val existingBySlug =
        dao.getCollectionSpecBySlug(tagSlug)?.collectionId?.takeIf { isLiveTagEntry(txCtx, it) }
    val existingByName = dao.getTagByName(normTag)?.id?.takeIf { isLiveTagEntry(txCtx, it) }
    return existingByRaw
        ?: existingByDet
        ?: existingBySlug
        ?: existingByName
        ?: rawId.ifEmpty { detId }
}

private suspend fun isLiveTagEntry(txCtx: SyncTransactionContext, id: String): Boolean {
    val spec = txCtx.specsById()[id] ?: return false
    if (CollectionRole.fromWireValue(spec.role) != CollectionRole.TAG) return false
    val entry = txCtx.dao.getEntryById(id)
    return entry != null && entry.mergedIntoId.isNullOrBlank()
}

private suspend fun isSpecEntrySuppressedByTombstone(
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

private class WorkEntriesBatchState(
    val specsById: Map<String, CollectionSpecEntity>,
    val originalEntriesById: Map<String, EntryEntity>,
    val workingEntriesById: MutableMap<String, EntryEntity>,
    val originalContentsById: Map<String, EntryContentEntity>,
    val workingContentsById: MutableMap<String, EntryContentEntity>,
    val originalStatesById: Map<String, EntryStateEntity>,
    val workingStatesById: MutableMap<String, EntryStateEntity>,
    val identsByEntryId: MutableMap<String, MutableList<EntryIdentifierEntity>>,
    val entryIdBySchemeValue: MutableMap<Pair<String, String>, String>,
    val prefetchedIdentOwnerIds: MutableSet<String>,
) {
    val touchedEntryIds = LinkedHashSet<String>()
    val touchedContentIds = LinkedHashSet<String>()
    val touchedStateIds = LinkedHashSet<String>()
    val clearedSchemesByOwner = LinkedHashMap<String, MutableSet<String>>()
    val pendingIdentInserts = ArrayList<EntryIdentifierEntity>()
}

private suspend fun mergeWorkEntriesBatchInTx(
    dao: RocheDao,
    workEntries: List<SyncEntryRecordDto>,
    ctx: IncomingEntriesMergeCtx,
) {
    if (workEntries.isEmpty()) return
    val batch = prefetchWorkEntriesBatch(dao, workEntries, ctx)
    for (rec in workEntries) {
        mergeWorkEntryInBatch(dao, rec, ctx, batch)
    }
    flushWorkEntriesBatch(dao, batch)
}

private suspend fun prefetchWorkEntriesBatch(
    dao: RocheDao,
    workEntries: List<SyncEntryRecordDto>,
    ctx: IncomingEntriesMergeCtx,
): WorkEntriesBatchState {
    val specsById = ctx.txCtx.specsById()
    val (candidateIds, identValuesByScheme) = collectWorkPrefetchKeys(workEntries, ctx.idRemap)
    val entryIdBySchemeValue = HashMap<Pair<String, String>, String>()
    val allLookupIds = LinkedHashSet<String>(candidateIds)
    for ((scheme, values) in identValuesByScheme) {
        for (chunk in values.chunked(SYNC_BIND_CHUNK_SIZE)) {
            for (ident in dao.getIdentifiersBySchemeValues(scheme, chunk)) {
                entryIdBySchemeValue[ident.scheme to ident.value] = ident.entryId
                allLookupIds.add(ident.entryId)
            }
        }
    }
    val workingEntriesById = prefetchWorkEntriesAndRedirects(dao, allLookupIds)
    val originalEntriesById = HashMap(workingEntriesById)
    val existingIds = workingEntriesById.keys.toList()
    val originalContentsById = HashMap<String, EntryContentEntity>()
    val originalStatesById = HashMap<String, EntryStateEntity>()
    val identsByEntryId = HashMap<String, MutableList<EntryIdentifierEntity>>()
    for (chunk in existingIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        for (content in dao.getEntryContentsByIds(chunk)) {
            originalContentsById[content.entryId] = content
        }
        for (state in dao.getEntryStatesByIds(chunk)) {
            originalStatesById[state.entryId] = state
        }
        for (ident in dao.getIdentifiersForEntries(chunk)) {
            identsByEntryId.getOrPut(ident.entryId) { ArrayList() }.add(ident)
            entryIdBySchemeValue[ident.scheme to ident.value] = ident.entryId
        }
    }
    return WorkEntriesBatchState(
        specsById = specsById,
        originalEntriesById = originalEntriesById,
        workingEntriesById = workingEntriesById,
        originalContentsById = originalContentsById,
        workingContentsById = HashMap(originalContentsById),
        originalStatesById = originalStatesById,
        workingStatesById = HashMap(originalStatesById),
        identsByEntryId = identsByEntryId,
        entryIdBySchemeValue = entryIdBySchemeValue,
        prefetchedIdentOwnerIds = HashSet(originalEntriesById.keys),
    )
}

private fun collectWorkPrefetchKeys(
    workEntries: List<SyncEntryRecordDto>,
    idRemap: Map<String, String>,
): Pair<Set<String>, Map<String, Set<String>>> {
    val candidateIds = LinkedHashSet<String>(workEntries.size)
    val valuesByScheme = HashMap<String, MutableSet<String>>()
    for (rec in workEntries) {
        val resolvedKind = EntryKind.fromWireValue(rec.kind)
        val cleanTitle = rec.title.trim().ifEmpty { rec.url?.trim().orEmpty() }
        if (resolvedKind == EntryKind.COLLECTION || cleanTitle.isEmpty()) continue
        val rawId = rec.id.trim()
        if (rawId.isNotEmpty()) {
            candidateIds.add(rawId)
        } else {
            candidateIds.add(
                chooseDeterministicEntryId(
                    explicitId = null,
                    kind = resolvedKind,
                    title = cleanTitle,
                    creators = rec.creators,
                    identifiers = rec.identifiers,
                )
            )
        }
        collectWorkIdentPrefetchValues(rec, resolvedKind, idRemap, valuesByScheme)
    }
    return candidateIds to valuesByScheme
}

private fun collectWorkIdentPrefetchValues(
    rec: SyncEntryRecordDto,
    resolvedKind: EntryKind,
    idRemap: Map<String, String>,
    valuesByScheme: MutableMap<String, MutableSet<String>>,
) {
    for (ident in rec.identifiers) {
        val scheme = normalizeIdentifierScheme(ident.scheme)
        if (scheme.isNotEmpty() && !crdtIsReservedSyncIdentScheme(scheme)) {
            val rawVal = normalizeIdentifierValue(resolvedKind, scheme, ident.value)
            val normalized =
                if (scheme == SCHEME_FEED_GUID) remapFeedGuidValue(rawVal, idRemap) else rawVal
            if (normalized.isNotEmpty()) {
                valuesByScheme.getOrPut(scheme) { HashSet() }.add(normalized)
            }
        }
    }
    val cleanUrl = rec.url?.trim()?.takeIf { it.isNotEmpty() } ?: return
    canonicalizeSyncUrl(cleanUrl)
        .takeIf { it.isNotEmpty() }
        ?.let { valuesByScheme.getOrPut(IDENT_SCHEME_URL) { HashSet() }.add(it) }
    extractArxivIdentifier(cleanUrl)?.let {
        valuesByScheme.getOrPut(SCHEME_ARXIV) { HashSet() }.add(it)
    }
}

private suspend fun prefetchWorkEntriesAndRedirects(
    dao: RocheDao,
    initialIds: Set<String>,
): MutableMap<String, EntryEntity> {
    val byId = HashMap<String, EntryEntity>(initialIds.size)
    var frontier: Collection<String> = initialIds
    var hops = 0
    while (frontier.isNotEmpty() && hops <= MAX_MERGE_REDIRECT_HOPS) {
        val fetched =
            frontier
                .filter { it !in byId }
                .chunked(SYNC_BIND_CHUNK_SIZE)
                .flatMap { dao.getEntriesByIds(it) }
        val nextTargets = LinkedHashSet<String>()
        for (entry in fetched) {
            byId[entry.id] = entry
            val target = entry.mergedIntoId?.trim().orEmpty()
            if (target.isNotEmpty() && target !in byId) {
                nextTargets.add(target)
            }
        }
        frontier = nextTargets
        hops++
    }
    return byId
}

private suspend fun mergeWorkEntryInBatch(
    dao: RocheDao,
    rec: SyncEntryRecordDto,
    ctx: IncomingEntriesMergeCtx,
    batch: WorkEntriesBatchState,
) {
    val resolvedKind = EntryKind.fromWireValue(rec.kind)
    val cleanTitle = rec.title.trim().ifEmpty { rec.url?.trim().orEmpty() }
    if (resolvedKind == EntryKind.COLLECTION || cleanTitle.isEmpty()) return

    val entryHlc = ctx.txCtx.resolveHlc(rec.hlc, rec.updatedAt ?: rec.createdAt)
    val itemAction = resolveEntrySuppression(dao, rec, entryHlc, ctx)
    val rawId = rec.id.trim()
    if (itemAction == ItemTombstoneAction.SUPPRESS_ENTRY) {
        rawId.takeIf { it.isNotEmpty() }?.let(ctx.suppressedEntryIds::add)
    } else {
        applyAcceptedWorkEntryInBatch(
            dao = dao,
            rec = rec,
            resolvedKind = resolvedKind,
            cleanTitle = cleanTitle,
            entryHlc = entryHlc,
            itemAction = itemAction,
            ctx = ctx,
            batch = batch,
        )
    }
}

private suspend fun applyAcceptedWorkEntryInBatch(
    dao: RocheDao,
    rec: SyncEntryRecordDto,
    resolvedKind: EntryKind,
    cleanTitle: String,
    entryHlc: String,
    itemAction: ItemTombstoneAction,
    ctx: IncomingEntriesMergeCtx,
    batch: WorkEntriesBatchState,
) {
    val rawId = rec.id.trim()
    val targetId = resolveTargetEntryIdInBatch(rec, resolvedKind, cleanTitle, ctx.idRemap, batch)
    val existingEntry = batch.workingEntriesById[targetId]
    val blocked =
        isProtectedSystemCollectionId(targetId) ||
            existingEntry?.kind == EntryKind.COLLECTION.wireValue ||
            targetId in batch.specsById
    if (blocked) return
    if (rawId.isNotEmpty() && rawId != targetId) {
        ctx.idRemap[rawId] = targetId
    }
    val outcome =
        buildMergedEntryOutcome(
            rec = rec,
            targetId = targetId,
            resolvedKind = resolvedKind,
            cleanTitle = cleanTitle,
            entryHlc = entryHlc,
            existing = existingEntry,
            txCtx = ctx.txCtx,
        )
    batch.workingEntriesById[targetId] = outcome.entity
    batch.touchedEntryIds.add(targetId)
    ctx.txCtx.onEntryUpserted(targetId)
    if (itemAction != ItemTombstoneAction.SUPPRESS_INBOX_ONLY) {
        applyWorkContentAndStateInBatch(ctx.txCtx, targetId, rec, outcome, batch)
    }
    mergeWorkIdentifiersInBatch(
        dao = dao,
        mergedEntry = outcome.entity,
        rec = rec,
        existingEntry = existingEntry,
        editAuthority = outcome.authority,
        idRemap = ctx.idRemap,
        batch = batch,
    )
}

private fun applyWorkContentAndStateInBatch(
    txCtx: SyncTransactionContext,
    targetId: String,
    rec: SyncEntryRecordDto,
    outcome: MergedEntryOutcome,
    batch: WorkEntriesBatchState,
) {
    val nextContent =
        buildMergedEntryContentEntity(
            targetId = targetId,
            existingContent = batch.workingContentsById[targetId],
            contentDto = rec.content,
            summary = outcome.entity.summary,
            entryIncomingWins = outcome.contentIncomingWins,
        )
    if (nextContent != null) {
        batch.workingContentsById[targetId] = nextContent
        batch.touchedContentIds.add(targetId)
    }
    val stateDto = rec.state ?: return
    val nextState =
        buildMergedEntryStateIfAccepted(
            txCtx = txCtx,
            targetId = targetId,
            existingState = batch.workingStatesById[targetId],
            rec = rec,
            stateDto = stateDto,
            mergedEntry = outcome.entity,
        )
    if (nextState != null) {
        batch.workingStatesById[targetId] = nextState
        batch.touchedStateIds.add(targetId)
    }
}

private suspend fun mergeWorkIdentifiersInBatch(
    dao: RocheDao,
    mergedEntry: EntryEntity,
    rec: SyncEntryRecordDto,
    existingEntry: EntryEntity?,
    editAuthority: EditMergeAuthority,
    idRemap: Map<String, String>,
    batch: WorkEntriesBatchState,
) {
    val identOwner = resolveWorkIdentOwner(dao, mergedEntry, batch)
    val resolvedKind = EntryKind.fromWireValue(mergedEntry.kind)
    val cleanUrl = rec.url?.trim()?.takeIf { it.isNotEmpty() }
    if (editAuthority == EditMergeAuthority.INCOMING_EDIT) {
        val existingKind = existingEntry?.let { EntryKind.fromWireValue(it.kind) } ?: resolvedKind
        clearEditedIdentsInBatch(
            owner = identOwner,
            existingKind = existingKind,
            existingUrl = existingEntry?.url,
            mergedUrl = mergedEntry.url,
            batch = batch,
        )
    }
    val rows =
        collectIncomingIdentRows(
            identOwner = identOwner,
            resolvedKind = resolvedKind,
            rec = rec,
            cleanUrl = cleanUrl,
            editAuthority = editAuthority,
            isPlainEntry = true,
            idRemap = idRemap,
        )
    for (row in rows.distinctBy { it.scheme to it.value }) {
        val key = row.scheme to row.value
        if (key !in batch.entryIdBySchemeValue) {
            batch.entryIdBySchemeValue[key] = row.entryId
            batch.identsByEntryId.getOrPut(row.entryId) { ArrayList() }.add(row)
            batch.pendingIdentInserts.add(row)
        }
    }
}

private suspend fun resolveWorkIdentOwner(
    dao: RocheDao,
    mergedEntry: EntryEntity,
    batch: WorkEntriesBatchState,
): String {
    val mergedInto = mergedEntry.mergedIntoId?.trim()?.takeIf { it.isNotEmpty() }
    return when {
        mergedInto == null -> mergedEntry.id
        mergedInto in batch.workingEntriesById -> mergedInto
        dao.getEntryById(mergedInto) != null -> loadDbOnlyOwnerIdents(dao, mergedInto, batch)
        else -> mergedEntry.id
    }
}

private suspend fun loadDbOnlyOwnerIdents(
    dao: RocheDao,
    ownerId: String,
    batch: WorkEntriesBatchState,
): String {
    if (batch.prefetchedIdentOwnerIds.add(ownerId)) {
        for (ident in dao.getIdentifiersForEntry(ownerId)) {
            batch.identsByEntryId.getOrPut(ident.entryId) { ArrayList() }.add(ident)
            batch.entryIdBySchemeValue.putIfAbsent(ident.scheme to ident.value, ident.entryId)
        }
    }
    return ownerId
}

private fun clearEditedIdentsInBatch(
    owner: String,
    existingKind: EntryKind,
    existingUrl: String?,
    mergedUrl: String?,
    batch: WorkEntriesBatchState,
) {
    val ownerIdents = batch.identsByEntryId[owner]
    for (scheme in EDITABLE_IDENT_SCHEMES) {
        removeOwnerIdentsByScheme(owner, scheme, null, ownerIdents, batch)
    }
    if (mergedUrl != existingUrl && !existingUrl.isNullOrBlank()) {
        val oldNorm = normalizeIdentifierValue(existingKind, IDENT_SCHEME_URL, existingUrl)
        if (oldNorm.isNotEmpty()) {
            removeOwnerIdentsByScheme(
                owner = owner,
                scheme = IDENT_SCHEME_URL,
                onlyValue = oldNorm,
                ownerIdents = ownerIdents,
                batch = batch,
            )
        }
    }
}

private fun removeOwnerIdentsByScheme(
    owner: String,
    scheme: String,
    onlyValue: String?,
    ownerIdents: MutableList<EntryIdentifierEntity>?,
    batch: WorkEntriesBatchState,
) {
    val matching =
        ownerIdents
            ?.filter { it.scheme == scheme && (onlyValue == null || it.value == onlyValue) }
            .orEmpty()
    if (matching.isEmpty()) return
    ownerIdents?.removeAll(matching.toSet())
    for (row in matching) {
        if (batch.entryIdBySchemeValue[row.scheme to row.value] == owner) {
            batch.entryIdBySchemeValue.remove(row.scheme to row.value)
        }
    }
    batch.clearedSchemesByOwner.getOrPut(owner) { LinkedHashSet() }.add(scheme)
}

private suspend fun flushWorkEntriesBatch(dao: RocheDao, batch: WorkEntriesBatchState) {
    val (entriesToInsert, entriesToUpdate) =
        partitionChangedRows(
            batch.touchedEntryIds,
            batch.originalEntriesById,
            batch.workingEntriesById,
        )
    flushEntriesBatch(dao, entriesToInsert, entriesToUpdate)

    val (contentsToInsert, contentsToUpdate) =
        partitionChangedRows(
            batch.touchedContentIds,
            batch.originalContentsById,
            batch.workingContentsById,
        )
    flushEntryContentsBatch(dao, contentsToInsert, contentsToUpdate)

    val (statesToInsert, statesToUpdate) =
        partitionChangedRows(
            batch.touchedStateIds,
            batch.originalStatesById,
            batch.workingStatesById,
        )
    flushEntryStatesBatch(dao, statesToInsert, statesToUpdate)
    flushWorkIdentifiersBatch(dao, batch)
}

private suspend fun flushWorkIdentifiersBatch(dao: RocheDao, batch: WorkEntriesBatchState) {
    val finalInserts = LinkedHashMap<Pair<String, String>, EntryIdentifierEntity>()
    for ((owner, schemes) in batch.clearedSchemesByOwner) {
        for (scheme in schemes) {
            dao.deleteEntryIdentifiersByScheme(scheme, owner)
        }
        for (row in batch.identsByEntryId[owner].orEmpty()) {
            if (row.scheme in schemes) {
                finalInserts[row.scheme to row.value] = row
            }
        }
    }
    for (row in batch.pendingIdentInserts) {
        val key = row.scheme to row.value
        if (batch.entryIdBySchemeValue[key] == row.entryId) {
            finalInserts.putIfAbsent(key, row)
        }
    }
    if (finalInserts.isNotEmpty()) {
        for (chunk in finalInserts.values.toList().chunked(SYNC_BIND_CHUNK_SIZE)) {
            dao.insertEntryIdentifiersIgnore(chunk)
        }
    }
}

private val EDITABLE_IDENT_SCHEMES = listOf(SCHEME_DOI, SCHEME_ISBN, SCHEME_ARXIV)

private data class ResolvedRedirectTarget(
    val effectiveTargetId: String,
    val liveTargetId: String?,
)

private suspend fun resolveRedirectTarget(
    dao: RocheDao,
    rawDupId: String,
    rawTarget: String,
    ctx: IncomingEntriesMergeCtx,
): ResolvedRedirectTarget? {
    val mappedTarget = ctx.idRemap[rawTarget] ?: rawTarget
    if (isProtectedSystemCollectionId(mappedTarget)) return null
    val rawTargetEntry = dao.getEntryById(mappedTarget)
    val liveTargetId = ctx.txCtx.followMergedId(mappedTarget)
    val brokenChain = rawTargetEntry != null && liveTargetId == null
    val effectiveTargetId = liveTargetId ?: mappedTarget
    val invalidTarget =
        brokenChain ||
            rawDupId == effectiveTargetId ||
            isProtectedSystemCollectionId(effectiveTargetId)
    return if (invalidTarget) null else ResolvedRedirectTarget(effectiveTargetId, liveTargetId)
}

private suspend fun mergePendingRedirectEntry(
    dao: RocheDao,
    rec: SyncEntryRecordDto,
    ctx: IncomingEntriesMergeCtx,
): Pair<String, String>? {
    val rawTarget = rec.mergedIntoId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val rawDupId = rec.id.trim()
    if (rawDupId.isEmpty() || isProtectedSystemCollectionId(rawDupId)) return null
    val entryHlc = ctx.txCtx.resolveHlc(rec.hlc, rec.updatedAt ?: rec.createdAt)
    return if (isSuppressedByTombstone(rec, entryHlc, ctx.txCtx)) {
        ctx.suppressedEntryIds.add(rawDupId)
        null
    } else {
        resolveRedirectTarget(dao, rawDupId, rawTarget, ctx)?.let { resolved ->
            val existingDup = dao.getEntryById(rawDupId)
            if (existingDup != null) {
                applyMergeToExistingEntry(
                    dao,
                    existingDup,
                    resolved.liveTargetId,
                    entryHlc,
                    rec,
                    ctx,
                )
            } else {
                insertNewRedirectStub(dao, rawDupId, resolved, entryHlc, rec, ctx)
            }
        }
    }
}

private suspend fun applyMergeToExistingEntry(
    dao: RocheDao,
    existingDup: EntryEntity,
    liveTargetId: String?,
    entryHlc: String,
    rec: SyncEntryRecordDto,
    ctx: IncomingEntriesMergeCtx,
): Pair<String, String>? {
    if (!existingDup.mergedIntoId.isNullOrBlank()) {
        return liveTargetId?.takeIf { existingDup.mergedIntoId == it }?.let { existingDup.id to it }
    }
    val eligibleTargetId =
        if (liveTargetId != null && compareHlc(entryHlc, existingDup.hlc) >= 0) {
            liveTargetId
        } else {
            return null
        }
    val targetEntry = dao.getEntryById(eligibleTargetId) ?: return null
    val dupIsCollection = EntryKind.fromWireValue(existingDup.kind) == EntryKind.COLLECTION
    val sameDomain =
        dupIsCollection == (EntryKind.fromWireValue(targetEntry.kind) == EntryKind.COLLECTION)
    val canMerge = sameDomain && isMergeableSpecPair(dao, existingDup.id, targetEntry.id)
    return if (!canMerge) {
        null
    } else {
        val clampedUpdatedAt =
            hlcClampIncomingTimestampIso(rec.updatedAt, ctx.txCtx.nowMs) ?: ctx.txCtx.nowIso
        val updated =
            existingDup.copy(
                mergedIntoId = targetEntry.id,
                updatedAt = clampedUpdatedAt,
                hlc = maxHlc(entryHlc, existingDup.hlc),
                isLocalDirty = false,
            )
        upsertEntryDirect(dao, updated, existingDup)
        ctx.txCtx.onEntryUpserted(updated.id)
        mergeIncomingIdentifiersInDao(
            dao = dao,
            mergedEntry = updated,
            rec = rec,
            existingEntry = existingDup,
            editAuthority = EditMergeAuthority.UNEDITED,
            idRemap = ctx.idRemap,
        )
        existingDup.id to targetEntry.id
    }
}

private suspend fun isCompatibleNewRedirectTarget(
    dao: RocheDao,
    resolvedKind: EntryKind,
    liveTargetId: String,
): Boolean {
    val targetEntry = dao.getEntryById(liveTargetId) ?: return false
    val incomingIsCollection = resolvedKind == EntryKind.COLLECTION
    val sameDomain =
        incomingIsCollection == (EntryKind.fromWireValue(targetEntry.kind) == EntryKind.COLLECTION)
    val targetSpec = if (sameDomain) dao.getCollectionSpecById(liveTargetId) else null
    val specCompatible =
        if (resolvedKind == EntryKind.COLLECTION) {
            targetSpec == null ||
                !targetSpec.isDynamic && targetSpec.role !in PROTECTED_TOMBSTONE_ROLES
        } else {
            targetSpec == null
        }
    return sameDomain && specCompatible
}

private suspend fun insertNewRedirectStub(
    dao: RocheDao,
    rawDupId: String,
    resolved: ResolvedRedirectTarget,
    entryHlc: String,
    rec: SyncEntryRecordDto,
    ctx: IncomingEntriesMergeCtx,
): Pair<String, String>? {
    val resolvedKind = EntryKind.fromWireValue(rec.kind)
    val liveTargetId = resolved.liveTargetId
    if (liveTargetId != null && !isCompatibleNewRedirectTarget(dao, resolvedKind, liveTargetId)) {
        return null
    }
    val clampedCreatedAt =
        hlcClampIncomingTimestampIso(rec.createdAt, ctx.txCtx.nowMs) ?: ctx.txCtx.nowIso
    val clampedUpdatedAt =
        hlcClampIncomingTimestampIso(rec.updatedAt, ctx.txCtx.nowMs) ?: clampedCreatedAt
    val stub =
        EntryEntity(
            id = rawDupId,
            kind = resolvedKind.wireValue,
            title = rec.title.trim().ifEmpty { rawDupId },
            mergedIntoId = resolved.effectiveTargetId,
            createdAt = clampedCreatedAt,
            updatedAt = clampedUpdatedAt,
            hlc = entryHlc,
            isLocalDirty = false,
        )
    upsertEntryDirect(dao, stub, existing = null)
    ctx.txCtx.onEntryUpserted(stub.id)
    mergeIncomingIdentifiersInDao(
        dao = dao,
        mergedEntry = stub,
        rec = rec,
        existingEntry = null,
        editAuthority = EditMergeAuthority.UNEDITED,
        idRemap = ctx.idRemap,
    )
    return liveTargetId?.let { rawDupId to it }
}

private suspend fun resolveEntrySuppression(
    dao: RocheDao,
    rec: SyncEntryRecordDto,
    entryHlc: String,
    ctx: IncomingEntriesMergeCtx,
): ItemTombstoneAction =
    if (isSuppressedByTombstone(rec, entryHlc, ctx.txCtx)) {
        ItemTombstoneAction.SUPPRESS_ENTRY
    } else {
        resolveItemTombstoneAction(dao, rec, entryHlc, ctx)
    }

private suspend fun resolveItemTombstoneAction(
    dao: RocheDao,
    rec: SyncEntryRecordDto,
    entryHlc: String,
    ctx: IncomingEntriesMergeCtx,
): ItemTombstoneAction {
    val isSpecialEntry = rec.feedSource != null || rec.collectionSpec != null
    val hasInboxData = rec.state != null || rec.content != null
    if (isSpecialEntry || !hasInboxData) return ItemTombstoneAction.ALLOW
    val rawId = rec.id.trim()
    val parentFeeds = ctx.parentFeedsByEntryId[rawId].orEmpty()
    val inboxState = rec.state?.inboxState?.trim()?.lowercase(Locale.ROOT)
    val hasActiveInbox = inboxState == INBOX_STATE_UNREAD || inboxState == INBOX_STATE_DISMISSED
    val eligibleForCheck = parentFeeds.isEmpty() || hasActiveInbox || rec.content != null
    val matchingTombs =
        if (eligibleForCheck) {
            findMatchingItemTombstones(rec, rawId, parentFeeds, ctx)
        } else {
            emptyList()
        }
    return if (matchingTombs.isEmpty()) {
        ItemTombstoneAction.ALLOW
    } else {
        applyItemTombstoneDecision(dao, rec, entryHlc, matchingTombs, ctx)
    }
}

private suspend fun findMatchingItemTombstones(
    rec: SyncEntryRecordDto,
    rawId: String,
    parentFeeds: Set<String>,
    ctx: IncomingEntriesMergeCtx,
): List<TombstoneEntity> {
    val canonUrl = rec.url?.trim()?.takeIf { it.isNotEmpty() }?.let(::canonicalizeSyncUrl)
    val keys = LinkedHashSet<String>()
    if (canonUrl != null) {
        if (parentFeeds.isEmpty()) {
            keys.add(itemNaturalKey(null, canonUrl))
        } else {
            parentFeeds.forEach { feedUrl -> keys.add(itemNaturalKey(feedUrl, canonUrl)) }
        }
    }
    ctx.itemDetIdToNatKey[rawId]?.let { keys.add(it) }
    val itemTombs = ctx.txCtx.tombstonesFor(TOMBSTONE_ENTITY_ITEM)
    return keys.mapNotNull { key -> itemTombs[key] }
}

private suspend fun applyItemTombstoneDecision(
    dao: RocheDao,
    rec: SyncEntryRecordDto,
    entryHlc: String,
    matchingTombs: List<TombstoneEntity>,
    ctx: IncomingEntriesMergeCtx,
): ItemTombstoneAction {
    val rawId = rec.id.trim()
    val stateHlc = rec.state?.let { st -> resolveIncomingStateHlc(ctx.txCtx, rec, st) }
    val maxIncHlc = maxHlc(entryHlc, stateHlc)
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
    return if (isPureInboxRecord(dao, rec, rawId, ctx.incomingCatalogReferencedIds)) {
        ItemTombstoneAction.SUPPRESS_ENTRY
    } else {
        ItemTombstoneAction.SUPPRESS_INBOX_ONLY
    }
}

private suspend fun isPureInboxRecord(
    dao: RocheDao,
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
    val hasNoHistory = rawId.isEmpty() || !dao.entryHasCatalogHistory(rawId)
    return isPureByCrdt && rawId !in incomingCatalogReferencedIds && hasNoHistory
}

private suspend fun isSuppressedByTombstone(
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

private fun resolveTargetEntryIdInBatch(
    rec: SyncEntryRecordDto,
    resolvedKind: EntryKind,
    cleanTitle: String,
    idRemap: Map<String, String>,
    batch: WorkEntriesBatchState,
): String {
    val rawId = rec.id.trim()
    val existingById =
        if (rawId.isNotEmpty()) {
            followMergedIdInBatch(rawId, batch.workingEntriesById)
                ?: rawId.takeIf { it in batch.workingEntriesById }
        } else {
            null
        }
    val incomingFeedGuids =
        extractNormalizedIncomingFeedGuids(rec.identifiers, resolvedKind, idRemap)
    return existingById
        ?: matchIdentOwnerInBatch(rec.identifiers, resolvedKind, idRemap, incomingFeedGuids, batch)
        ?: matchCanonUrlOwnerInBatch(rec.url, resolvedKind, incomingFeedGuids, batch)
        ?: rawId.ifEmpty {
            chooseDeterministicEntryId(
                explicitId = null,
                kind = resolvedKind,
                title = cleanTitle.ifEmpty { rec.url.orEmpty() },
                creators = rec.creators,
                identifiers = rec.identifiers,
            )
        }
}

private fun followMergedIdInBatch(
    entryId: String,
    entriesById: Map<String, EntryEntity>,
): String? {
    var current = entryId.trim()
    if (current.isEmpty()) return null
    val visited = HashSet<String>()
    var result: String? = null
    var hops = 0
    while (result == null && hops < MAX_MERGE_REDIRECT_HOPS && visited.add(current)) {
        val row = entriesById[current] ?: break
        val next = row.mergedIntoId?.trim()?.takeIf { it.isNotEmpty() }
        if (next == null) {
            result = row.id
        } else {
            current = next
            hops++
        }
    }
    return result
}

private suspend fun allocateUnoccupiedFeedId(dao: RocheDao, canonUrl: String): String {
    val detId = deterministicFeedId(canonUrl)
    val occupied = dao.getFeedSourceById(detId) != null || dao.getEntryById(detId) != null
    return if (occupied) UUID.randomUUID().toString() else detId
}

private fun extractNormalizedIncomingFeedGuids(
    identifiers: List<EntryIdentifierDto>,
    resolvedKind: EntryKind,
    idRemap: Map<String, String>,
): Set<String> = buildSet {
    for (ident in identifiers) {
        if (normalizeIdentifierScheme(ident.scheme) == SCHEME_FEED_GUID) {
            val rawVal = normalizeIdentifierValue(resolvedKind, SCHEME_FEED_GUID, ident.value)
            val remapped = remapFeedGuidValue(rawVal, idRemap)
            if (remapped.isNotEmpty()) add(remapped)
        }
    }
}

private fun hasConflictingFeedGuidInBatch(
    candidateId: String,
    incomingFeedGuids: Set<String>,
    batch: WorkEntriesBatchState,
): Boolean {
    if (incomingFeedGuids.isEmpty()) return false
    val existingFeedGuids =
        batch.identsByEntryId[candidateId]
            .orEmpty()
            .filter { it.scheme == SCHEME_FEED_GUID }
            .map { it.value }
    return existingFeedGuids.isNotEmpty() && existingFeedGuids.none { it in incomingFeedGuids }
}

private fun matchIdentOwnerInBatch(
    identifiers: List<EntryIdentifierDto>,
    resolvedKind: EntryKind,
    idRemap: Map<String, String>,
    incomingFeedGuids: Set<String>,
    batch: WorkEntriesBatchState,
): String? {
    // Match strong non-URL identifiers (e.g. `feed_guid`, `doi`, `isbn`) before falling back to
    // `url` so wire ordering never collapses a GUID-bearing episode into a GUID-less URL owner.
    val strongMatch =
        identifiers
            .asSequence()
            .filter { normalizeIdentifierScheme(it.scheme) != IDENT_SCHEME_URL }
            .firstNotNullOfOrNull { ident ->
                matchSingleIdentInBatch(ident, resolvedKind, idRemap, incomingFeedGuids, batch)
            }
    return strongMatch
        ?: identifiers
            .asSequence()
            .filter { normalizeIdentifierScheme(it.scheme) == IDENT_SCHEME_URL }
            .firstNotNullOfOrNull { ident ->
                matchSingleIdentInBatch(ident, resolvedKind, idRemap, incomingFeedGuids, batch)
            }
}

private fun matchSingleIdentInBatch(
    ident: EntryIdentifierDto,
    resolvedKind: EntryKind,
    idRemap: Map<String, String>,
    incomingFeedGuids: Set<String>,
    batch: WorkEntriesBatchState,
): String? {
    val s = normalizeIdentifierScheme(ident.scheme)
    if (s.isEmpty() || crdtIsReservedSyncIdentScheme(s)) return null
    val rawVal = normalizeIdentifierValue(resolvedKind, s, ident.value)
    val v = if (s == SCHEME_FEED_GUID) remapFeedGuidValue(rawVal, idRemap) else rawVal
    val owner = v.takeIf { it.isNotEmpty() }?.let { batch.entryIdBySchemeValue[s to it] }
    val resolved = owner?.let { followMergedIdInBatch(it, batch.workingEntriesById) ?: it }
    val compatible =
        resolved != null &&
            (s != IDENT_SCHEME_URL ||
                batch.workingEntriesById[resolved]?.let {
                    EntryKind.fromWireValue(it.kind) == resolvedKind
                } != false && !hasConflictingFeedGuidInBatch(resolved, incomingFeedGuids, batch))
    return resolved?.takeIf { compatible }
}

private fun matchCanonUrlOwnerInBatch(
    rawUrl: String?,
    resolvedKind: EntryKind,
    incomingFeedGuids: Set<String>,
    batch: WorkEntriesBatchState,
): String? {
    val cleanUrl = rawUrl?.trim()?.takeIf { it.isNotEmpty() }?.let(::canonicalizeSyncUrl)
    val urlOwner = cleanUrl?.let { batch.entryIdBySchemeValue[IDENT_SCHEME_URL to it] }
    val resolved = urlOwner?.let { followMergedIdInBatch(it, batch.workingEntriesById) ?: it }
    return resolved?.takeIf { id ->
        batch.workingEntriesById[id]?.let { EntryKind.fromWireValue(it.kind) == resolvedKind } ==
            true && !hasConflictingFeedGuidInBatch(id, incomingFeedGuids, batch)
    }
}
