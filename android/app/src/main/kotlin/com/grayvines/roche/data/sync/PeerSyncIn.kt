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
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.compareHlc
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.deterministicItemId
import com.grayvines.roche.core.deterministicTagId
import com.grayvines.roche.core.feedNaturalKey
import com.grayvines.roche.core.itemNaturalKey
import com.grayvines.roche.core.maxHlc
import com.grayvines.roche.core.normalizeTagName
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.core.tagNaturalKey
import com.grayvines.roche.data.catalog.CatalogSyncPort
import com.grayvines.roche.data.catalog.normalizeIdentifierValue
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.LocalSyncFlagEntity
import com.grayvines.roche.data.local.MergeRedirectIndex
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.local.deleteEntryCascade
import com.grayvines.roche.data.local.deleteFeedPreservingHistory
import com.grayvines.roche.data.local.ensureStarredSpecExists
import com.grayvines.roche.data.local.ensureUpNextSpecExists
import com.grayvines.roche.data.local.hasOmittedUrlIdentityIdentifiers
import com.grayvines.roche.data.local.isDynamic
import com.grayvines.roche.data.remote.PeerSyncRequestDto
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncCollectionEntryDto
import com.grayvines.roche.data.remote.SyncCollectionSpecDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncFeedSourceDto
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.EntryKind
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import uniffi.roche_core.EditMergeAuthority
import uniffi.roche_core_ffi.crdtIsPureInboxRecord
import uniffi.roche_core_ffi.crdtTombstoneBeatsRecord
import uniffi.roche_core_ffi.hlcClampIncomingTimestampIso

private data class ReconcileWriteTxArgs(
    val response: PeerSyncResponseDto,
    val preprocessed: PreprocessedPeerSyncResponse,
    val serverNode: String,
    val localPeerId: String,
    val nowIso: String,
    val nowMs: Long,
    val sentBatch: TrackedOutgoingSyncBatch,
    val catalogStore: CatalogSyncPort?,
    val onEntityStage: (SyncEntityKind) -> Unit,
    val sessionCache: PeerSyncInSessionCache?,
    val persistCursorInTx: String?,
    val onWriteTxEntered: (() -> Unit)?,
    val onCursorCommittedInTx: (() -> Unit)?,
)

internal suspend fun reconcilePeerSyncResponse(
    dao: RocheDao,
    response: PeerSyncResponseDto,
    writeLock: DbWriteLock,
    localPeerId: String = DEFAULT_LOCAL_HLC_NODE,
    sentBatch: TrackedOutgoingSyncBatch = TrackedOutgoingSyncBatch(PeerSyncRequestDto(peerId = "")),
    catalogStore: CatalogSyncPort? = null,
    onEntityStage: (SyncEntityKind) -> Unit = {},
    sessionCache: PeerSyncInSessionCache? = null,
    persistCursorInTx: String? = null,
    onWriteTxEntered: (() -> Unit)? = null,
    onCursorCommittedInTx: (() -> Unit)? = null,
): Map<String, String> {
    require(catalogStore == null || catalogStore.writeLock === writeLock) {
        "CatalogStore must share writeLock"
    }
    catalogStore?.ensureSystemSeeded()
    val serverNode = response.serverPeerId.ifBlank { SERVER_PEER_ID }
    val effectiveLocalPeerId = localPeerId.ifBlank { DEFAULT_LOCAL_HLC_NODE }
    val nowIso = response.syncTimestamp.ifBlank { nowUtcIso() }
    val syncNowMs = System.currentTimeMillis()
    val preprocessed = preprocessPeerSyncResponse(response, serverNode, nowIso, syncNowMs)
    currentCoroutineContext().ensureActive()
    val args =
        ReconcileWriteTxArgs(
            response = response,
            preprocessed = preprocessed,
            serverNode = serverNode,
            localPeerId = effectiveLocalPeerId,
            nowIso = nowIso,
            nowMs = syncNowMs,
            sentBatch = sentBatch,
            catalogStore = catalogStore,
            onEntityStage = onEntityStage,
            sessionCache = sessionCache,
            persistCursorInTx = persistCursorInTx,
            onWriteTxEntered = onWriteTxEntered,
            onCursorCommittedInTx = onCursorCommittedInTx,
        )
    return writeLock.withBackgroundLock {
        withContext(NonCancellable) {
            val idRemap = dao.executeInTransaction { executeReconcileInWriteTx(dao, args) }
            args.onCursorCommittedInTx?.invoke()
            idRemap
        }
    }
}

private suspend fun executeReconcileInWriteTx(
    dao: RocheDao,
    args: ReconcileWriteTxArgs,
): Map<String, String> {
    dao.ensureStarredSpecExists()
    dao.ensureUpNextSpecExists()
    PersistedHlcClock.witnessInTx(
        dao = dao,
        nodeId = args.localPeerId,
        remoteHlcValues = args.preprocessed.remoteHlcs,
        nowMs = args.nowMs,
    )
    args.onWriteTxEntered?.invoke()
    acknowledgeSentDirtyRows(dao, args.sentBatch)
    val txCtx =
        SyncTransactionContext(
            dao = dao,
            serverNode = args.serverNode,
            localPeerId = args.localPeerId,
            nowIso = args.nowIso,
            nowMs = args.nowMs,
            sessionCache = args.sessionCache,
            precomputedUrlMatchKeys = args.preprocessed.urlMatchKeysByRawUrl,
            precomputedCanonSyncUrls = args.preprocessed.canonSyncUrlsByRawUrl,
            bufferTombstoneDeletes = true,
        )
    val idRemap =
        reconcilePeerSyncInTx(
            txCtx = txCtx,
            response = args.response,
            preprocessed = args.preprocessed,
            catalogStore = args.catalogStore,
            onEntityStage = args.onEntityStage,
        )
    if (args.persistCursorInTx != null) {
        dao.upsertLocalSyncFlag(
            LocalSyncFlagEntity(FLAG_LAST_PEER_SYNC_CURSOR, args.persistCursorInTx)
        )
    }
    return idRemap
}

private suspend fun reconcilePeerSyncInTx(
    txCtx: SyncTransactionContext,
    response: PeerSyncResponseDto,
    preprocessed: PreprocessedPeerSyncResponse,
    catalogStore: CatalogSyncPort?,
    onEntityStage: (SyncEntityKind) -> Unit,
): Map<String, String> {
    if (response.tombstones.isNotEmpty()) {
        onEntityStage(SyncEntityKind.DELETIONS)
    }
    val deferred = applyEntryTombstonesInTx(txCtx, preprocessed)
    txCtx.flushPendingTombstones()
    val mergedEntries = mergeIncomingEntriesInTx(txCtx, response, preprocessed, onEntityStage)
    val remainingEntryDeletes =
        applyGraphTombstonesInTx(
            txCtx = txCtx,
            graphTombstones = preprocessed.graphTombstones,
            redirects = mergedEntries.redirects,
            deferred = deferred,
        )
    txCtx.flushPendingTombstones()
    mergeIncomingSimulcastLinksInTx(
        txCtx = txCtx,
        feedLinks = response.feedLinks,
        entryLinks = response.entryLinks,
        redirects = mergedEntries.redirects,
    )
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
    mergeIncomingBoardsInTx(
        txCtx = txCtx,
        response = response,
        validatedBoards = preprocessed.validatedBoards,
    )
    txCtx.flushPendingTombstones()
    return mergedEntries.idRemap
}

private suspend fun acknowledgeSentDirtyRows(
    dao: RocheDao,
    sentBatch: TrackedOutgoingSyncBatch,
) {
    acknowledgeSentAndDeferredRows(dao, sentBatch)
}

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

private suspend fun applyGraphTombstonesInTx(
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
    if (existing != null) {
        txCtx.invalidateComparisonOrderingRefIndex()
    }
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
            hasCatalogHistoryInTx(txCtx, rawKey, cache.entryHistoryLookup()) -> {
                deferred.add(DeferredEntryDelete(rawKey, deletedAt, tombHlc))
                false
            }
            else -> {
                val hadSpec = rawKey in txCtx.specsById()
                dao.deleteEntryCascade(rawKey)
                cache.onEntryDeleted(rawKey, hadSpec = hadSpec)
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
            if (key in txCtx.specsById()) {
                historyLookup.markGeneratorsMutated()
            }
            dao.deleteEntryCascade(key)
            historyLookup.markMembershipsMutated()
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
    preprocessed: PreprocessedPeerSyncResponse,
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
                    response.feedLinks,
                    response.entryLinks,
                )
                .any { it.isNotEmpty() }
        val mergeRedirects =
            if (needsRedirects) MergeRedirectIndex.load(dao) else MergeRedirectIndex.EMPTY
        return MergedIncomingEntriesResult(
            redirects = mergeRedirects,
            suppressedEntryIds = emptySet(),
        )
    }
    val ctx = buildIncomingEntriesMergeCtx(txCtx, response, preprocessed)
    val explicitMerges = ArrayList<Pair<String, String>>()
    mergeOrderedIncomingEntries(dao, preprocessed, ctx, explicitMerges, onEntityStage)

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

private suspend fun mergeOrderedIncomingEntries(
    dao: RocheDao,
    preprocessed: PreprocessedPeerSyncResponse,
    ctx: IncomingEntriesMergeCtx,
    explicitMerges: MutableList<Pair<String, String>>,
    onEntityStage: (SyncEntityKind) -> Unit,
) {
    if (preprocessed.hasAnyFeed) {
        onEntityStage(SyncEntityKind.FEEDS)
    }
    val (existingFeeds, newFeeds) =
        preprocessed.feedEntries.partition { it.id.trim() in ctx.existingFeedIds }
    mergeExistingFeedsWithRetries(dao, existingFeeds, ctx)
    for (rec in newFeeds) {
        mergeIncomingFeedEntry(dao, rec, ctx)
    }
    for (chunk in ctx.syncedFeedIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
        dao.clearFallbackFeedTitleForFeeds(chunk)
    }
    enforceMovedFeedItemTombstones(dao, ctx)
    if (preprocessed.hasAnyCollection) {
        onEntityStage(SyncEntityKind.COLLECTIONS)
    }
    for (rec in preprocessed.specEntries) {
        mergeIncomingSpecEntry(dao, rec, ctx)
    }
    if (preprocessed.hasAnyItem) {
        onEntityStage(SyncEntityKind.ITEMS)
    }
    mergeWorkEntriesBatchInTx(dao, preprocessed.workEntries, ctx)
    for (rec in preprocessed.pendingMerges) {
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
    if (entry.urlMatchKey == null && dao.hasOmittedUrlIdentityIdentifiers(entryId)) return
    val state = dao.getEntryStateById(entryId) ?: return
    val isLiveInbox =
        state.inboxState == INBOX_STATE_UNREAD || state.inboxState == INBOX_STATE_DISMISSED
    val canonItem =
        if (isLiveInbox) ctx.txCtx.canonicalizeSyncUrlCached(entry.url.orEmpty()) else ""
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
            deleteSyncedItemPreservingHistoryBulk(
                txCtx = ctx.txCtx,
                entry = entry,
                prevState = state,
                initialMemberships = null,
                detachWantQueues = true,
                syncHlc = tomb.hlc,
                deletedAtIso = tomb.deletedAt,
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
    var foldedAny = false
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
            foldedAny = true
        }
    }
    if (foldedAny) {
        txCtx.invalidateComparisonOrderingRefIndex()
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
    preprocessed: PreprocessedPeerSyncResponse,
): IncomingEntriesMergeCtx {
    val existingFeedCanonById = txCtx.feedCanonUrlById()
    val existingFeedIds = HashSet(existingFeedCanonById.keys)
    val feedUrlsByColId = buildFeedUrlLookup(txCtx, existingFeedCanonById, preprocessed.feedEntries)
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
    val itemDetIdMap = HashMap(txCtx.itemTombstoneIndex().detIdToNaturalKey)
    return IncomingEntriesMergeCtx(
        txCtx = txCtx,
        itemDetIdToNatKey = itemDetIdMap,
        existingFeedIds = existingFeedIds,
        movedFeedsById = LinkedHashMap(),
        deferredFeedUrlIds = HashSet(),
        syncedFeedIds = LinkedHashSet(),
        parentFeedsByEntryId = parentFeedsByEntryId,
        incomingWtrEntryIds = incomingWtrEntryIds,
        incomingCatalogReferencedIds = preprocessed.incomingCatalogReferencedIds,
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

private fun buildFeedUrlLookup(
    txCtx: SyncTransactionContext,
    existingFeedCanonById: Map<String, String>,
    incomingFeedEntries: List<SyncEntryRecordDto>,
): Map<String, String> =
    buildMap(existingFeedCanonById.size + incomingFeedEntries.size) {
        putAll(existingFeedCanonById)
        for (rec in incomingFeedEntries) {
            val fs = rec.feedSource ?: continue
            val cleanId = rec.id.trim()
            val canonUrl = txCtx.canonicalizeSyncUrlCached(fs.feedUrl)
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
        val targetId = resolveAcceptableFeedTargetId(rawId, trimmedUrl, ctx.txCtx)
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
    val canonUrl = txCtx.canonicalizeSyncUrlCached(trimmedFeedUrl)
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
    upsertEntryDirect(dao, outcome.entity, existingEntry, ctx.txCtx)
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
    if (effectiveRole == CollectionRole.TAG) {
        val mergedSpec = ctx.txCtx.specsById()[targetId]
        val isLiveTagSpec =
            mergedSpec != null &&
                !mergedSpec.isDynamic &&
                CollectionRole.fromWireValue(mergedSpec.role) == CollectionRole.TAG
        if (isLiveTagSpec) {
            ctx.txCtx.onTagUpserted(
                entryId = outcome.entity.id,
                title = outcome.entity.title,
                slug = mergedSpec.slug,
            )
        }
    }
}

private suspend fun resolveCollectionSpecTargetId(
    txCtx: SyncTransactionContext,
    rawId: String,
    cleanTitle: String,
    specDto: SyncCollectionSpecDto,
    effectiveRole: CollectionRole,
): String? {
    if (effectiveRole == CollectionRole.TAG) {
        return resolveTagTargetId(txCtx, rawId, cleanTitle)
    }
    val cleanSlug = specDto.slug?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
    val requestedId = rawId.ifEmpty {
        deriveManualCollectionId(cleanSlug, cleanTitle, effectiveRole)
    }
    val specsById = txCtx.specsById()
    val existingSpec = requestedId?.let { id ->
        specsById[id] ?: cleanSlug?.let { txCtx.findSpecBySlug(it) }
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
    val normTag = normalizeTagName(cleanTitle)
    val detId = deterministicTagId(normTag)
    val tagSlug = "$TAG_SLUG_PREFIX$normTag"
    return rawId.takeIf { it.isNotEmpty() && txCtx.isLiveTag(it) }
        ?: detId.takeIf { txCtx.isLiveTag(it) }
        ?: txCtx.findLiveTagIdBySlug(tagSlug)
        ?: txCtx.findLiveTagIdByTitle(normTag)
        ?: rawId.ifEmpty { detId }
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
    val sharedPodcastUrls: Set<String>,
) {
    val touchedEntryIds = LinkedHashSet<String>()
    val touchedContentIds = LinkedHashSet<String>()
    val touchedStateIds = LinkedHashSet<String>()
    val clearedSchemesByOwner = LinkedHashMap<String, MutableSet<String>>()
    val pendingIdentInserts = ArrayList<EntryIdentifierEntity>()
    val skipUrlMatchKeyIds = HashSet<String>()
}

private suspend fun mergeWorkEntriesBatchInTx(
    dao: RocheDao,
    workEntries: List<PreprocessedWorkEntry>,
    ctx: IncomingEntriesMergeCtx,
) {
    if (workEntries.isEmpty()) return
    val batch = prefetchWorkEntriesBatch(dao, workEntries, ctx)
    for (pre in workEntries) {
        mergeWorkEntryInBatch(dao, pre, ctx, batch)
    }
    flushWorkEntriesBatch(dao, batch, ctx.txCtx)
}

private suspend fun prefetchWorkEntriesBatch(
    dao: RocheDao,
    workEntries: List<PreprocessedWorkEntry>,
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
    val sharedPodcastUrls = collectSharedPodcastUrlsForWorkBatch(workEntries, ctx.txCtx)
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
        sharedPodcastUrls = sharedPodcastUrls,
    )
}

private suspend fun collectSharedPodcastUrlsForWorkBatch(
    workEntries: List<PreprocessedWorkEntry>,
    txCtx: SyncTransactionContext,
): Set<String> {
    val omittedEntries = workEntries.filter {
        omitsSharedUrlIdentityForPreprocessed(it.resolvedKind, it.normalizedIdents)
    }
    if (omittedEntries.isEmpty()) return emptySet()
    val shared = HashSet<String>()
    for (feed in txCtx.feedSources()) {
        if (!feed.sourceType.equals("podcast", ignoreCase = true)) continue
        txCtx.canonicalizeSyncUrlCached(feed.feedUrl).takeIf { it.isNotEmpty() }?.let(shared::add)
        feed.siteUrl
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let(txCtx::canonicalizeSyncUrlCached)
            ?.takeIf { it.isNotEmpty() }
            ?.let(shared::add)
    }
    val batchCounts = HashMap<String, Int>()
    for (pre in omittedEntries) {
        val url = pre.canonUrl ?: continue
        val next = (batchCounts[url] ?: 0) + 1
        batchCounts[url] = next
        if (next > 1) shared.add(url)
    }
    return shared
}

private fun collectWorkPrefetchKeys(
    workEntries: List<PreprocessedWorkEntry>,
    idRemap: Map<String, String>,
): Pair<Set<String>, Map<String, Set<String>>> {
    val candidateIds = LinkedHashSet<String>(workEntries.size)
    val valuesByScheme = HashMap<String, MutableSet<String>>()
    for (pre in workEntries) {
        val lookupId = pre.rawId.ifEmpty { pre.deterministicFallbackId.orEmpty() }
        if (lookupId.isNotEmpty()) {
            candidateIds.add(lookupId)
        }
        collectWorkIdentPrefetchValues(pre, idRemap, valuesByScheme)
    }
    return candidateIds to valuesByScheme
}

private fun collectWorkIdentPrefetchValues(
    pre: PreprocessedWorkEntry,
    idRemap: Map<String, String>,
    valuesByScheme: MutableMap<String, MutableSet<String>>,
) {
    for (ident in pre.normalizedIdents) {
        val normalized =
            if (ident.scheme == SCHEME_FEED_GUID) {
                remapFeedGuidValue(ident.rawNormalizedValue, idRemap)
            } else {
                ident.rawNormalizedValue
            }
        if (normalized.isNotEmpty()) {
            valuesByScheme.getOrPut(ident.scheme) { HashSet() }.add(normalized)
        }
    }
    if (!omitsSharedUrlIdentityForPreprocessed(pre.resolvedKind, pre.normalizedIdents)) {
        pre.canonUrl?.let { valuesByScheme.getOrPut(IDENT_SCHEME_URL) { HashSet() }.add(it) }
    }
    pre.arxivIdFromUrl?.let { valuesByScheme.getOrPut(SCHEME_ARXIV) { HashSet() }.add(it) }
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
    pre: PreprocessedWorkEntry,
    ctx: IncomingEntriesMergeCtx,
    batch: WorkEntriesBatchState,
) {
    val itemAction = resolveEntrySuppression(dao, pre, ctx, batch.sharedPodcastUrls)
    if (itemAction == ItemTombstoneAction.SUPPRESS_ENTRY) {
        pre.rawId.takeIf { it.isNotEmpty() }?.let(ctx.suppressedEntryIds::add)
    } else {
        applyAcceptedWorkEntryInBatch(
            dao = dao,
            pre = pre,
            itemAction = itemAction,
            ctx = ctx,
            batch = batch,
        )
    }
}

private suspend fun applyAcceptedWorkEntryInBatch(
    dao: RocheDao,
    pre: PreprocessedWorkEntry,
    itemAction: ItemTombstoneAction,
    ctx: IncomingEntriesMergeCtx,
    batch: WorkEntriesBatchState,
) {
    val rawId = pre.rawId
    val targetId = resolveTargetEntryIdInBatch(pre, ctx.idRemap, batch)
    val existingEntry = batch.workingEntriesById[targetId]
    val blocked =
        isProtectedSystemCollectionId(targetId) ||
            existingEntry?.kind == EntryKind.COLLECTION.wireValue ||
            targetId in batch.specsById
    if (blocked) return
    if (rawId.isNotEmpty() && rawId != targetId) {
        ctx.idRemap[rawId] = targetId
    }
    val existingOmitsUrl =
        existingEntry != null &&
            shouldPreserveOmittedUrlIdentity(
                EntryKind.fromWireValue(existingEntry.kind),
                batch.identsByEntryId[targetId].orEmpty(),
            )
    val existingHasHtml = !batch.workingContentsById[targetId]?.contentHtml.isNullOrBlank()
    val outcome =
        buildMergedEntryOutcome(
            rec = pre.rec,
            targetId = targetId,
            resolvedKind = pre.resolvedKind,
            cleanTitle = pre.cleanTitle,
            entryHlc = pre.entryHlc,
            existing = existingEntry,
            txCtx = ctx.txCtx,
            existingOmitsUrlIdentity = existingOmitsUrl,
            existingHasHtml = existingHasHtml,
        )
    batch.workingEntriesById[targetId] = outcome.entity
    batch.touchedEntryIds.add(targetId)
    if (outcome.omitUrlMatchKey) {
        batch.skipUrlMatchKeyIds.add(targetId)
    } else {
        batch.skipUrlMatchKeyIds.remove(targetId)
    }
    ctx.txCtx.onEntryUpserted(targetId)
    if (itemAction != ItemTombstoneAction.SUPPRESS_INBOX_ONLY) {
        applyWorkContentAndStateInBatch(ctx.txCtx, targetId, pre.rec, outcome, batch)
    }
    mergeWorkIdentifiersInBatch(
        dao = dao,
        outcome = outcome,
        pre = pre,
        existingEntry = existingEntry,
        existingOmitsUrl = existingOmitsUrl,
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
    outcome: MergedEntryOutcome,
    pre: PreprocessedWorkEntry,
    existingEntry: EntryEntity?,
    existingOmitsUrl: Boolean,
    idRemap: Map<String, String>,
    batch: WorkEntriesBatchState,
) {
    val mergedEntry = outcome.entity
    val editAuthority = outcome.authority
    val identOwner = resolveWorkIdentOwner(dao, mergedEntry, batch)
    val resolvedKind = EntryKind.fromWireValue(mergedEntry.kind)
    val existingKind = existingEntry?.let { EntryKind.fromWireValue(it.kind) } ?: resolvedKind
    reconcileWorkIdentRemovalsInBatch(
        owner = identOwner,
        outcome = outcome,
        resolvedKind = resolvedKind,
        existingKind = existingKind,
        existingUrl = existingEntry?.url,
        pre = pre,
        idRemap = idRemap,
        batch = batch,
    )
    val rows =
        if (resolvedKind == pre.resolvedKind) {
            collectPreprocessedWorkIdentRows(
                identOwner = identOwner,
                pre = pre,
                editAuthority = editAuthority,
                idRemap = idRemap,
            )
        } else {
            collectIncomingIdentRows(
                identOwner = identOwner,
                resolvedKind = resolvedKind,
                rec = pre.rec,
                cleanUrl = pre.cleanUrl,
                editAuthority = editAuthority,
                isPlainEntry = true,
                idRemap = idRemap,
            )
        }
    val blockStalePodcastIdents = !outcome.contentIncomingWins && existingOmitsUrl
    applyWorkIdentInsertsInBatch(identOwner, rows, blockStalePodcastIdents, batch)
}

private fun reconcileWorkIdentRemovalsInBatch(
    owner: String,
    outcome: MergedEntryOutcome,
    resolvedKind: EntryKind,
    existingKind: EntryKind,
    existingUrl: String?,
    pre: PreprocessedWorkEntry,
    idRemap: Map<String, String>,
    batch: WorkEntriesBatchState,
) {
    val ownerIdents = batch.identsByEntryId[owner]
    if (outcome.authority == EditMergeAuthority.INCOMING_EDIT) {
        for (scheme in EDITABLE_IDENT_SCHEMES) {
            removeOwnerIdentsByScheme(owner, scheme, null, ownerIdents, batch)
        }
    }
    val dropOldUrl =
        (outcome.authority == EditMergeAuthority.INCOMING_EDIT || outcome.contentIncomingWins) &&
            outcome.entity.url != existingUrl &&
            !existingUrl.isNullOrBlank()
    if (dropOldUrl) {
        val oldNorm = normalizeIdentifierValue(existingKind, IDENT_SCHEME_URL, existingUrl)
        if (oldNorm.isNotEmpty()) {
            removeOwnerIdentsByScheme(owner, IDENT_SCHEME_URL, oldNorm, ownerIdents, batch)
        }
    }
    val incomingOmitsUrl =
        if (resolvedKind == pre.resolvedKind) {
            omitsSharedUrlIdentityForPreprocessed(resolvedKind, pre.normalizedIdents)
        } else {
            omitsSharedUrlIdentityForDto(resolvedKind, pre.rec.identifiers)
        }
    if (outcome.contentIncomingWins && incomingOmitsUrl) {
        pruneRepairedPodcastIdentsInBatch(owner, pre, idRemap, ownerIdents, batch)
    }
}

private fun pruneRepairedPodcastIdentsInBatch(
    owner: String,
    pre: PreprocessedWorkEntry,
    idRemap: Map<String, String>,
    ownerIdents: MutableList<EntryIdentifierEntity>?,
    batch: WorkEntriesBatchState,
) {
    val existingHadUrl = ownerIdents?.any { it.scheme == IDENT_SCHEME_URL } == true
    if (existingHadUrl) {
        removeOwnerIdentsByScheme(owner, IDENT_SCHEME_URL, null, ownerIdents, batch)
    }
    val incomingGuids = extractNormalizedIncomingFeedGuids(pre.normalizedIdents, idRemap)
    val incomingPrefixes = incomingGuids.mapNotNull { g ->
        g.indexOf(':').takeIf { it > 0 }?.let { g.substring(0, it + 1) }
    }
    val staleGuids =
        ownerIdents
            ?.filter { ident ->
                ident.scheme == SCHEME_FEED_GUID &&
                    ident.value !in incomingGuids &&
                    (existingHadUrl || incomingPrefixes.any { ident.value.startsWith(it) })
            }
            ?.map { it.value }
            .orEmpty()
    for (stale in staleGuids) {
        removeOwnerIdentsByScheme(owner, SCHEME_FEED_GUID, stale, ownerIdents, batch)
    }
}

private fun applyWorkIdentInsertsInBatch(
    owner: String,
    rows: List<EntryIdentifierEntity>,
    blockStalePodcastIdents: Boolean,
    batch: WorkEntriesBatchState,
) {
    for (row in rows.distinctBy { it.scheme to it.value }) {
        val key = row.scheme to row.value
        val existingOwner = batch.entryIdBySchemeValue[key]
        val skipStale =
            blockStalePodcastIdents &&
                (row.scheme == IDENT_SCHEME_URL ||
                    row.scheme == SCHEME_FEED_GUID && existingOwner != owner)
        if (!skipStale && existingOwner == null) {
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

private suspend fun flushWorkEntriesBatch(
    dao: RocheDao,
    batch: WorkEntriesBatchState,
    txCtx: SyncTransactionContext,
) {
    val (entriesToInsert, entriesToUpdate) =
        partitionChangedRows(
            batch.touchedEntryIds,
            batch.originalEntriesById,
            batch.workingEntriesById,
        )
    flushEntriesBatch(dao, entriesToInsert, entriesToUpdate, txCtx, batch.skipUrlMatchKeyIds)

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
        upsertEntryDirect(
            dao = dao,
            entity = updated,
            existing = existingDup,
            txCtx = ctx.txCtx,
            preserveNullUrlMatchKey = existingDup.urlMatchKey == null,
        )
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
    upsertEntryDirect(dao, stub, existing = null, txCtx = ctx.txCtx)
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
    pre: PreprocessedWorkEntry,
    idRemap: Map<String, String>,
    batch: WorkEntriesBatchState,
): String {
    val rawId = pre.rawId
    val existingById =
        if (rawId.isNotEmpty()) {
            followMergedIdInBatch(rawId, batch.workingEntriesById)
                ?: rawId.takeIf { it in batch.workingEntriesById }
        } else {
            null
        }
    val incomingFeedGuids = extractNormalizedIncomingFeedGuids(pre.normalizedIdents, idRemap)
    val omitSharedUrl =
        omitsSharedUrlIdentityForPreprocessed(pre.resolvedKind, pre.normalizedIdents)
    return existingById
        ?: matchIdentOwnerInBatch(
            normalizedIdents = pre.normalizedIdents,
            resolvedKind = pre.resolvedKind,
            idRemap = idRemap,
            incomingFeedGuids = incomingFeedGuids,
            batch = batch,
        )
        ?: if (omitSharedUrl) {
            null
        } else {
            matchCanonUrlOwnerInBatch(pre.canonUrl, pre.resolvedKind, incomingFeedGuids, batch)
        }
        ?: rawId.ifEmpty { checkNotNull(pre.deterministicFallbackId) }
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
    normalizedIdents: List<PreNormalizedIdent>,
    idRemap: Map<String, String>,
): Set<String> = buildSet {
    for (ident in normalizedIdents) {
        if (ident.scheme == SCHEME_FEED_GUID) {
            val remapped = remapFeedGuidValue(ident.rawNormalizedValue, idRemap)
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
    normalizedIdents: List<PreNormalizedIdent>,
    resolvedKind: EntryKind,
    idRemap: Map<String, String>,
    incomingFeedGuids: Set<String>,
    batch: WorkEntriesBatchState,
): String? {
    // Match strong non-URL identifiers (e.g. `feed_guid`, `doi`, `isbn`) before falling back to
    // `url` so wire ordering never collapses a GUID-bearing episode into a GUID-less URL owner.
    val strongMatch =
        normalizedIdents
            .asSequence()
            .filter { it.scheme != IDENT_SCHEME_URL }
            .firstNotNullOfOrNull { ident ->
                matchSingleIdentInBatch(ident, resolvedKind, idRemap, incomingFeedGuids, batch)
            }
    return strongMatch
        ?: normalizedIdents
            .asSequence()
            .filter { it.scheme == IDENT_SCHEME_URL }
            .firstNotNullOfOrNull { ident ->
                matchSingleIdentInBatch(ident, resolvedKind, idRemap, incomingFeedGuids, batch)
            }
}

private fun matchSingleIdentInBatch(
    ident: PreNormalizedIdent,
    resolvedKind: EntryKind,
    idRemap: Map<String, String>,
    incomingFeedGuids: Set<String>,
    batch: WorkEntriesBatchState,
): String? {
    val s = ident.scheme
    val v =
        if (s == SCHEME_FEED_GUID) {
            remapFeedGuidValue(ident.rawNormalizedValue, idRemap)
        } else {
            ident.rawNormalizedValue
        }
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
    canonUrl: String?,
    resolvedKind: EntryKind,
    incomingFeedGuids: Set<String>,
    batch: WorkEntriesBatchState,
): String? {
    val urlOwner = canonUrl?.let { batch.entryIdBySchemeValue[IDENT_SCHEME_URL to it] }
    val resolved = urlOwner?.let { followMergedIdInBatch(it, batch.workingEntriesById) ?: it }
    return resolved?.takeIf { id ->
        batch.workingEntriesById[id]?.let { EntryKind.fromWireValue(it.kind) == resolvedKind } ==
            true && !hasConflictingFeedGuidInBatch(id, incomingFeedGuids, batch)
    }
}
