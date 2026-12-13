@file:Suppress("TooManyFunctions")

package com.grayvines.roche.data.sync

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.PROTECTED_SYSTEM_COLLECTION_IDS
import com.grayvines.roche.core.SCHEME_ARXIV
import com.grayvines.roche.core.SCHEME_DOI
import com.grayvines.roche.core.SCHEME_FEED_GUID
import com.grayvines.roche.core.SCHEME_ISBN
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.STARRED_SLUG
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_GENERATOR
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COMPARISON
import com.grayvines.roche.core.TOMBSTONE_ENTITY_CONSUMPTION_LOG
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_FEED
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ITEM
import com.grayvines.roche.core.TOMBSTONE_ENTITY_TAG
import com.grayvines.roche.core.TOMBSTONE_TYPE_BOARD
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_SLUG
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.compareHlc
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.deterministicItemId
import com.grayvines.roche.core.deterministicTagId
import com.grayvines.roche.core.encodeCreatorsJson
import com.grayvines.roche.core.extractArxivIdentifier
import com.grayvines.roche.core.extractEntryEditedHlc
import com.grayvines.roche.core.extractYearPrefix
import com.grayvines.roche.core.feedNaturalKey
import com.grayvines.roche.core.formatDurationSecondsLabel
import com.grayvines.roche.core.isPlaceholderEntryTitle
import com.grayvines.roche.core.isPlaceholderFeedTitle
import com.grayvines.roche.core.isSyncPlaceholderFeedTitle
import com.grayvines.roche.core.isUrlPlaceholderFeedTitle
import com.grayvines.roche.core.itemNaturalKey
import com.grayvines.roche.core.maxHlc
import com.grayvines.roche.core.mergeEntryMetadataJson
import com.grayvines.roche.core.newerIsoTimestamp
import com.grayvines.roche.core.normalizeIdentifierScheme
import com.grayvines.roche.core.normalizeTagName
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.core.parseDurationToSecondsLong
import com.grayvines.roche.core.resolveArticleDuration
import com.grayvines.roche.core.sanitizeHttpUrl
import com.grayvines.roche.core.sanitizePublicHttpUrl
import com.grayvines.roche.core.tagNaturalKey
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.chooseDeterministicEntryId
import com.grayvines.roche.data.catalog.normalizeIdentifierValue
import com.grayvines.roche.data.feeds.pickRicherString
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.LIST_PREVIEW_HTML_CHARS
import com.grayvines.roche.data.local.LIST_PREVIEW_SUMMARY_CHARS
import com.grayvines.roche.data.local.LIST_PREVIEW_TEXT_CHARS
import com.grayvines.roche.data.local.MAX_SQLITE_HTML_CHARS
import com.grayvines.roche.data.local.MAX_SQLITE_SUMMARY_CHARS
import com.grayvines.roche.data.local.MergeRedirectIndex
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.SQLITE_DELETE_CHUNK_SIZE
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.local.copyItemTombstonesForFeedUrl
import com.grayvines.roche.data.local.deleteEntryCascade
import com.grayvines.roche.data.local.deleteFeedPreservingHistory
import com.grayvines.roche.data.local.deleteItemPreservingHistory
import com.grayvines.roche.data.local.ensureStarredSpecExists
import com.grayvines.roche.data.local.ensureUpNextSpecExists
import com.grayvines.roche.data.local.entryHasCatalogHistory
import com.grayvines.roche.data.local.entryKindForFeedTypeWire
import com.grayvines.roche.data.local.followMergedIdInDao
import com.grayvines.roche.data.local.isDynamic
import com.grayvines.roche.data.local.replaceEntryIdentifier
import com.grayvines.roche.data.remote.PeerSyncRequestDto
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncCollectionEntryDto
import com.grayvines.roche.data.remote.SyncCollectionSpecDto
import com.grayvines.roche.data.remote.SyncEntryContentDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncEntryStateDto
import com.grayvines.roche.data.remote.SyncFeedSourceDto
import com.grayvines.roche.data.remote.SyncTombstoneDto
import com.grayvines.roche.data.remote.hasPodcastSettings
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryIdentifierDto
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.NewEpisodesAction
import com.grayvines.roche.model.PodcastFeedSettings
import com.grayvines.roche.model.sanitizePodcastFilter
import com.grayvines.roche.model.sanitizePodcastMinDuration
import com.grayvines.roche.model.sanitizePodcastPlaybackSpeed
import com.grayvines.roche.model.sanitizePodcastSkipSeconds
import com.grayvines.roche.playback.PODCAST_META_KEY_CHAPTERS
import com.grayvines.roche.playback.PODCAST_META_KEY_CHAPTER_URL
import com.grayvines.roche.playback.PODCAST_META_KEY_ENCLOSURE_FILE_SIZE
import com.grayvines.roche.playback.PODCAST_META_KEY_ENCLOSURE_MIME_TYPE
import com.grayvines.roche.playback.PODCAST_META_KEY_PLAYED_DURATION_MS
import com.grayvines.roche.playback.PODCAST_META_KEY_TRANSCRIPT_TYPE
import com.grayvines.roche.playback.PODCAST_META_KEY_TRANSCRIPT_URL
import com.grayvines.roche.playback.PODCAST_META_KEY_VIDEO_URL
import com.grayvines.roche.playback.sanitizePodcastMetadataObject
import java.util.Locale
import java.util.UUID
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

private val INBOX_ONLY_METADATA_KEYS =
    setOf(
        PODCAST_META_KEY_CHAPTERS,
        PODCAST_META_KEY_CHAPTER_URL,
        PODCAST_META_KEY_TRANSCRIPT_URL,
        PODCAST_META_KEY_TRANSCRIPT_TYPE,
        PODCAST_META_KEY_ENCLOSURE_MIME_TYPE,
        PODCAST_META_KEY_ENCLOSURE_FILE_SIZE,
        PODCAST_META_KEY_VIDEO_URL,
        PODCAST_META_KEY_PLAYED_DURATION_MS,
        "discussions",
    )

@Suppress("LongParameterList")
internal suspend fun reconcilePeerSyncResponse(
    dao: RocheDao,
    response: PeerSyncResponseDto,
    writeLock: DbWriteLock,
    localPeerId: String = DEFAULT_LOCAL_HLC_NODE,
    sentBatch: TrackedOutgoingSyncBatch = TrackedOutgoingSyncBatch(PeerSyncRequestDto(peerId = "")),
    catalogStore: CatalogStore? = null,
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
        val deferred = applyEntryTombstonesInTx(txCtx, response.tombstones)
        val mergedEntries = mergeIncomingEntriesInTx(txCtx, response)
        val remainingEntryDeletes =
            applyGraphTombstonesInTx(
                txCtx = txCtx,
                tombstones = response.tombstones,
                redirects = mergedEntries.redirects,
                deferred = deferred,
            )
        mergeIncomingGraphEdgesInTx(
            txCtx = txCtx,
            catalogStore = catalogStore,
            response = response,
            redirects = mergedEntries.redirects,
            suppressedEntryIds = mergedEntries.suppressedEntryIds,
        )
        finalizeDeferredEntryDeletes(txCtx, remainingEntryDeletes)
        mergeIncomingBoardsInTx(txCtx = txCtx, response = response)
        mergedEntries.idRemap
    }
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
    for ((id, hlc) in sentBatch.sentEntryHlcById) {
        dao.clearEntryDirtyIfSameHlc(id, hlc)
    }
    for ((id, hlc) in sentBatch.sentStateHlcById) {
        dao.clearEntryStateDirtyIfSameHlc(id, hlc)
    }
    for ((id, hlc) in sentBatch.sentFeedSourceHlcById) {
        dao.clearFeedSourceDirtyIfSameHlc(id, hlc)
    }
    for ((key, hlc) in sentBatch.sentMembershipHlcByKey) {
        dao.clearMemberDirtyIfSameHlc(key.first, key.second, hlc)
    }
    for ((colId, hlc) in sentBatch.sentGeneratorHlcById) {
        dao.clearGeneratorDirtyIfSameHlc(colId, hlc)
    }
    for ((id, hlc) in sentBatch.sentLogHlcById) {
        dao.clearLogDirtyIfSameHlc(id, hlc)
    }
    for ((id, hlc) in sentBatch.sentComparisonHlcById) {
        dao.clearComparisonDirtyIfSameHlc(id, hlc)
    }
    for ((key, hlc) in sentBatch.sentTombstoneHlcByKey) {
        dao.clearTombstoneDirtyIfSameHlc(key.first, key.second, hlc)
    }
    for ((boardId, version) in sentBatch.sentBoardVersionById) {
        dao.clearBoardDirtyIfSameHlc(
            id = boardId,
            expectedHlc = version.hlc,
            expectedSnapshotHlc = version.snapshotHlc,
            expectedLastPolledAt = version.lastPolledAt,
        )
    }
    for ((boardId, snapshotHlc) in sentBatch.sentBoardSnapshotHlcById) {
        dao.clearBoardSnapshotDirtyIfSameHlc(boardId, snapshotHlc)
    }
    for ((key, hlc) in sentBatch.sentBoardItemStateHlcByKey) {
        dao.clearBoardItemStateDirtyIfSameHlc(key.first, key.second, hlc)
    }
    if (sentBatch.countOverflowEntryIds.isNotEmpty()) {
        sentBatch.countOverflowEntryIds.chunked(SQLITE_DELETE_CHUNK_SIZE).forEach {
            dao.markEntriesDirty(it)
            dao.markMembershipsDirtyForEntries(it)
        }
    }
}

private const val INBOX_STATE_UNREAD = "unread"
private const val INBOX_STATE_DISMISSED = "dismissed"
private const val INBOX_STATE_NONE = "none"
private const val IDENT_SCHEME_FEED_URL = "feed_url"
private const val ITEM_TOMBSTONE_MANUAL_PREFIX = "manual"
private val RESERVED_SYNC_IDENT_SCHEMES = setOf("slug", "tag", IDENT_SCHEME_FEED_URL)

private class TombstoneBatchCache(private val txCtx: SyncTransactionContext) {
    private val dao: RocheDao = txCtx.dao
    private var itemIndexLoaded = false
    private val feedUrlsByColId = HashMap<String, String>()
    private val membershipsByEntry = HashMap<String, MutableList<String>>()
    private val statesById = HashMap<String, EntryStateEntity>()
    private val entriesById = HashMap<String, EntryEntity>()
    private val entriesByCanonUrl = HashMap<String, MutableList<EntryEntity>>()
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
        val seenIds = LinkedHashSet<String>()
        val candidates = ArrayList<EntryEntity>()
        entriesById[detId]?.let { entry ->
            if (seenIds.add(entry.id) && matchesItemTombstone(entry, detId, canonFeed, canonItem)) {
                candidates.add(entry)
            }
        }
        for (entry in entriesByCanonUrl[canonItem].orEmpty()) {
            if (seenIds.add(entry.id) && matchesItemTombstone(entry, detId, canonFeed, canonItem)) {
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
        val updatedEntry = dao.getEntryById(entryId)
        if (updatedEntry != null) {
            entriesById[entryId] = updatedEntry
            updatedEntry.url
                ?.takeIf { it.isNotBlank() }
                ?.let { rawUrl ->
                    entriesByCanonUrl
                        .getOrPut(canonicalizeSyncUrl(rawUrl)) { ArrayList() }
                        .add(updatedEntry)
                }
        }
        val updatedState = dao.getEntryStateById(entryId)
        if (updatedState != null) {
            statesById[entryId] = updatedState
        } else {
            statesById.remove(entryId)
        }
        val updatedCols =
            dao.getCollectionEntriesForEntry(entryId).mapTo(ArrayList()) { it.collectionId }
        if (updatedCols.isEmpty()) {
            membershipsByEntry.remove(entryId)
        } else {
            membershipsByEntry[entryId] = updatedCols
        }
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
        for (chunk in specs.map { it.collectionId }.chunked(SQLITE_DELETE_CHUNK_SIZE)) {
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
        for (src in txCtx.feedSources()) {
            feedUrlsByColId[src.collectionId] = canonicalizeSyncUrl(src.feedUrl)
        }
        for (state in dao.getAllEntryStates()) {
            statesById[state.entryId] = state
        }
        for (entry in dao.getEntriesWithInboxState()) {
            entriesById[entry.id] = entry
            val canonUrl = canonicalizeSyncUrl(entry.url.orEmpty())
            if (canonUrl.isNotEmpty()) {
                entriesByCanonUrl.getOrPut(canonUrl) { ArrayList() }.add(entry)
            }
        }
        itemIndexLoaded = true
    }

    private suspend fun membershipsForEntry(entryId: String): List<String> =
        membershipsByEntry[entryId]
            ?: dao.getCollectionEntriesForEntry(entryId)
                .mapTo(ArrayList()) { it.collectionId }
                .also { membershipsByEntry[entryId] = it }

    private suspend fun matchesItemTombstone(
        entry: EntryEntity,
        detId: String,
        canonFeed: String?,
        canonItem: String,
    ): Boolean {
        val state = statesById[entry.id]
        val validInboxState =
            state != null &&
                (state.inboxState == INBOX_STATE_UNREAD ||
                    state.inboxState == INBOX_STATE_DISMISSED ||
                    canonFeed == null && state.inboxState == INBOX_STATE_NONE)
        if (!validInboxState) return false
        val entryColIds = membershipsForEntry(entry.id)
        val entryFeeds = entryColIds.mapNotNull { feedUrlsByColId[it] }
        if (entry.id == detId) {
            return if (canonFeed == null) entryFeeds.isEmpty() else true
        }
        if (canonicalizeSyncUrl(entry.url.orEmpty()) != canonItem) return false
        return if (canonFeed == null) {
            entryFeeds.isEmpty()
        } else {
            canonFeed in entryFeeds || deterministicFeedId(canonFeed) in entryColIds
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
    val tombHlc: String,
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
    val cache = TombstoneBatchCache(txCtx)
    for (tomb in tombstones) {
        val rawKey = tomb.naturalKey.trim()
        if (rawKey.isEmpty()) continue
        val tombHlc = txCtx.resolveHlc(tomb.hlc, tomb.deletedAt)
        val deletedAt = tomb.deletedAt.ifBlank { txCtx.nowIso }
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
        val tombHlc = txCtx.resolveHlc(tomb.hlc, tomb.deletedAt)
        val deletedAt = tomb.deletedAt.ifBlank { txCtx.nowIso }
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

@Suppress("LongParameterList")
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
        if (compareHlc(liveHlc, tombHlc) > 0) return
        val memberIds = dao.getCollectionMemberships(match.collectionId).map { it.entryId }
        dao.deleteFeedPreservingHistory(
            feedId = match.collectionId,
            recordTombstones = false,
            hlcOverride = tombHlc,
        )
        for (memberId in memberIds) {
            if (dao.getEntryById(memberId) != null) {
                deferredItems.add(DeferredItemCleanup(memberId, tombHlc))
            }
        }
        cache.onFeedDeleted(match.collectionId, canonKey, match.feedUrl)
    }
    txCtx.upsertCleanTombstone(TOMBSTONE_ENTITY_FEED, canonKey, deletedAt, tombHlc)
}

@Suppress("LongParameterList")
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
    if (candidates.any { compareHlc(cache.stateHlcFor(it.id), tombHlc) > 0 }) return
    for (cand in candidates) {
        dao.deleteItemPreservingHistory(
            itemId = cand.id,
            recordTombstones = false,
            hlcOverride = tombHlc,
        )
        if (dao.getEntryById(cand.id) != null) {
            deferredItems.add(DeferredItemCleanup(cand.id, tombHlc))
        }
        cache.refreshItemAfterDelete(cand.id)
    }
    txCtx.upsertCleanTombstone(TOMBSTONE_ENTITY_ITEM, canonKey, deletedAt, tombHlc)
    if (canonFeed != null) {
        val movedFeed = txCtx.feedSourcesById()[deterministicFeedId(canonFeed)]
        if (movedFeed != null && canonicalizeSyncUrl(movedFeed.feedUrl) != canonFeed) {
            val migratedKey = itemNaturalKey(movedFeed.feedUrl, canonItem)
            txCtx.upsertCleanTombstone(TOMBSTONE_ENTITY_ITEM, migratedKey, deletedAt, tombHlc)
        }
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
    val wantSlug = "tag:$canonKey"
    val matched = cache.findTagEntries(wantSlug, canonKey)
    if (matched.any { compareHlc(it.hlc, tombHlc) > 0 }) return
    for (entry in matched) {
        txCtx.dao.deleteEntryCascade(entry.id)
        cache.onTagDeleted(entry.id)
    }
    txCtx.upsertCleanTombstone(TOMBSTONE_ENTITY_TAG, canonKey, deletedAt, tombHlc)
}

private suspend fun resolveTombstoneTargetId(
    dao: RocheDao,
    redirects: MergeRedirectIndex,
    rawId: String,
): String {
    val clean = rawId.trim()
    if (clean.isEmpty()) return ""
    val remapped = redirects.resolve(clean).ifBlank { clean }
    return followMergedIdInDao(dao, remapped) ?: remapped
}

private suspend fun applyCollectionEntryTombstone(
    txCtx: SyncTransactionContext,
    redirects: MergeRedirectIndex,
    rawKey: String,
    deletedAt: String,
    tombHlc: String,
) {
    val dao = txCtx.dao
    val parts = rawKey.split('\u0000')
    if (parts.size != 2) return
    val rawCol = parts[0].trim()
    val rawEntry = parts[1].trim()
    val colId = resolveTombstoneTargetId(dao, redirects, rawCol)
    val entryId = resolveTombstoneTargetId(dao, redirects, rawEntry)
    if (colId.isEmpty() || entryId.isEmpty()) return
    val canonKey = collectionEntryNaturalKey(colId, entryId)
    val existing = dao.getCollectionEntry(colId, entryId)
    if (existing != null && compareHlc(existing.hlc, tombHlc) > 0) return
    dao.deleteCollectionEntry(colId, entryId)
    if (rawCol != colId || rawEntry != entryId) {
        val rawExisting = dao.getCollectionEntry(rawCol, rawEntry)
        if (rawExisting == null || compareHlc(rawExisting.hlc, tombHlc) <= 0) {
            dao.deleteCollectionEntry(rawCol, rawEntry)
        }
    }
    txCtx.upsertCleanTombstone(TOMBSTONE_ENTITY_COLLECTION_ENTRY, canonKey, deletedAt, tombHlc)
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
    val colId = resolveTombstoneTargetId(dao, redirects, cleanRaw)
    if (colId.isEmpty()) return
    val existing = dao.getCollectionGenerator(colId)
    if (existing != null && compareHlc(existing.hlc, tombHlc) > 0) return
    dao.deleteCollectionGenerator(colId)
    if (cleanRaw != colId) {
        val rawExisting = dao.getCollectionGenerator(cleanRaw)
        if (rawExisting == null || compareHlc(rawExisting.hlc, tombHlc) <= 0) {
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
    if (existing != null && compareHlc(existing.hlc, tombHlc) > 0) return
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
    if (existing != null && compareHlc(existing.hlc, tombHlc) > 0) return
    txCtx.dao.deleteComparisonById(compId)
    txCtx.upsertCleanTombstone(TOMBSTONE_ENTITY_COMPARISON, compId, deletedAt, tombHlc)
}

private suspend fun isProtectedTombstoneTarget(dao: RocheDao, entryId: String): Boolean {
    if (entryId in PROTECTED_SYSTEM_COLLECTION_IDS) return true
    val spec = dao.getCollectionSpecById(entryId)
    return spec != null && (spec.isDynamic || spec.role in PROTECTED_TOMBSTONE_ROLES)
}

@Suppress("LongParameterList")
private suspend fun applyEntryTombstone(
    txCtx: SyncTransactionContext,
    cache: TombstoneBatchCache,
    rawKey: String,
    deletedAt: String,
    tombHlc: String,
    deferred: MutableList<DeferredEntryDelete>,
) {
    val dao = txCtx.dao
    if (isProtectedTombstoneTarget(dao, rawKey)) return
    val existing = dao.getEntryById(rawKey)
    val shouldRecordTombstone =
        if (existing == null) {
            true
        } else if (compareHlc(existing.hlc, tombHlc) > 0) {
            false
        } else if (dao.entryHasCatalogHistory(rawKey)) {
            dao.getEntryStateById(rawKey)?.let { st ->
                dao.upsertEntryState(
                    st.copy(inboxState = "none", readAt = null, hlc = tombHlc, isLocalDirty = false)
                )
            }
            dao.deleteEntryContentById(rawKey)
            cache.refreshItemAfterDelete(rawKey)
            deferred.add(DeferredEntryDelete(rawKey, deletedAt, tombHlc))
            false
        } else {
            dao.deleteEntryCascade(rawKey)
            cache.onEntryDeleted(rawKey)
            true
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
    for (item in deferredItems) {
        val entry = dao.getEntryById(item.entryId)
        val state = dao.getEntryStateById(item.entryId)
        val isEligible =
            entry != null &&
                entry.mergedIntoId.isNullOrBlank() &&
                (state == null || compareHlc(state.hlc, item.tombHlc) <= 0)
        if (isEligible) {
            dao.deleteItemPreservingHistory(
                itemId = item.entryId,
                recordTombstones = false,
                hlcOverride = item.tombHlc,
                preloadedSpecsById = specsById,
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
        val isEligible =
            key.isNotEmpty() &&
                !isProtectedTombstoneTarget(dao, key) &&
                existing?.mergedIntoId.isNullOrBlank() &&
                (existing == null || compareHlc(existing.hlc, item.tombHlc) <= 0)
        if (isEligible) {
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

@Suppress("LongParameterList")
private data class IncomingEntriesMergeCtx(
    val txCtx: SyncTransactionContext,
    val itemDetIdToNatKey: MutableMap<String, String>,
    val existingFeedIds: Set<String>,
    val movedFeedsById: MutableMap<String, String>,
    val deferredFeedUrlIds: MutableSet<String>,
    val parentFeedsByEntryId: Map<String, Set<String>>,
    val incomingWtrEntryIds: Set<String>,
    val incomingCatalogReferencedIds: Set<String>,
    val idRemap: MutableMap<String, String>,
    val suppressedEntryIds: MutableSet<String>,
)

private suspend fun mergeIncomingEntriesInTx(
    txCtx: SyncTransactionContext,
    response: PeerSyncResponseDto,
): MergedIncomingEntriesResult {
    val dao = txCtx.dao
    if (response.entries.isEmpty()) {
        val needsRedirects =
            response.collectionEntries.isNotEmpty() ||
                response.consumptionLog.isNotEmpty() ||
                response.comparisons.isNotEmpty() ||
                response.collectionGenerators.isNotEmpty() ||
                response.tombstones.isNotEmpty()
        val mergeRedirects =
            if (needsRedirects) MergeRedirectIndex.load(dao) else MergeRedirectIndex.EMPTY
        return MergedIncomingEntriesResult(
            redirects = mergeRedirects,
            suppressedEntryIds = emptySet(),
        )
    }
    val ctx = buildIncomingEntriesMergeCtx(txCtx, response)
    val explicitMerges = ArrayList<Pair<String, String>>()
    mergeOrderedIncomingEntries(dao, response.entries, ctx, explicitMerges)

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
    entries: List<SyncEntryRecordDto>,
    ctx: IncomingEntriesMergeCtx,
    explicitMerges: MutableList<Pair<String, String>>,
) {
    val existingFeeds = ArrayList<SyncEntryRecordDto>()
    val newFeeds = ArrayList<SyncEntryRecordDto>()
    val otherEntries = ArrayList<SyncEntryRecordDto>()
    for (rec in entries) {
        when {
            rec.feedSource == null -> otherEntries.add(rec)
            rec.id.trim() in ctx.existingFeedIds -> existingFeeds.add(rec)
            else -> newFeeds.add(rec)
        }
    }
    mergeExistingFeedsWithRetries(dao, existingFeeds, ctx, explicitMerges)
    for (rec in newFeeds) {
        mergeSingleIncomingEntry(dao, rec, ctx)?.let(explicitMerges::add)
    }
    enforceMovedFeedItemTombstones(dao, ctx)
    for (rec in otherEntries) {
        mergeSingleIncomingEntry(dao, rec, ctx)?.let(explicitMerges::add)
    }
}

private suspend fun mergeExistingFeedsWithRetries(
    dao: RocheDao,
    existingFeeds: List<SyncEntryRecordDto>,
    ctx: IncomingEntriesMergeCtx,
    explicitMerges: MutableList<Pair<String, String>>,
) {
    var pending = existingFeeds
    while (pending.isNotEmpty()) {
        ctx.deferredFeedUrlIds.clear()
        for (rec in pending) {
            mergeSingleIncomingEntry(dao, rec, ctx)?.let(explicitMerges::add)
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
    val state = dao.getEntryStateById(entryId) ?: return
    val isLiveInbox =
        state.inboxState == INBOX_STATE_UNREAD || state.inboxState == INBOX_STATE_DISMISSED
    if (!isLiveInbox) return
    val canonItem = canonicalizeSyncUrl(dao.getEntryById(entryId)?.url.orEmpty())
    if (canonItem.isEmpty()) return
    val tombKey = itemNaturalKey(newCanonFeedUrl, canonItem)
    val tomb = ctx.txCtx.tombstonesFor(TOMBSTONE_ENTITY_ITEM)[tombKey] ?: return
    if (compareHlc(state.hlc, tomb.hlc) <= 0) {
        dao.deleteItemPreservingHistory(
            itemId = entryId,
            recordTombstones = false,
            hlcOverride = tomb.hlc,
        )
        ctx.txCtx.invalidateKnownEntry(entryId)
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
        if (dao.getEntryById(canonId) != null) {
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
            .filter {
                it.feedSource == null &&
                    it.collectionSpec == null &&
                    (it.state != null || it.content != null)
            }
            .map { it.id.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
    for (chunk in candidateEntryIds.chunked(SQLITE_DELETE_CHUNK_SIZE)) {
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

private suspend fun mergeSingleIncomingEntry(
    dao: RocheDao,
    rec: SyncEntryRecordDto,
    ctx: IncomingEntriesMergeCtx,
): Pair<String, String>? {
    val cleanTitle = rec.title.trim()
    val resolvedKind = EntryKind.fromWireValue(rec.kind)
    if (cleanTitle.isEmpty() && rec.feedSource == null) return null

    val entryHlc = ctx.txCtx.resolveHlc(rec.hlc, rec.updatedAt ?: rec.createdAt)
    val itemAction = resolveEntrySuppression(dao, rec, entryHlc, ctx)
    if (itemAction == ItemTombstoneAction.SUPPRESS_ENTRY) {
        rec.id.trim().takeIf { it.isNotEmpty() }?.let { ctx.suppressedEntryIds.add(it) }
        return null
    }
    val targetId =
        resolveIncomingTargetEntryId(
            dao = dao,
            rec = rec,
            resolvedKind = resolvedKind,
            cleanTitle = cleanTitle,
            feedSourceIdByCanonUrl = ctx.txCtx.feedIdByCanonUrl(),
            idRemap = ctx.idRemap,
        )
    val rawId = rec.id.trim()
    if (rawId.isNotEmpty() && rawId != targetId) {
        ctx.idRemap[rawId] = targetId
    }
    val mergedInto = rec.mergedIntoId?.trim()?.takeIf { it.isNotEmpty() && it != targetId }

    val existingEntry = dao.getEntryById(targetId)
    val editAuthority = resolveEditMergeAuthority(existingEntry, rec.metadata as? JsonObject)
    val entryIncomingWins = resolveEntryIncomingWins(editAuthority, entryHlc, existingEntry)
    val updatedEntry =
        buildMergedEntryEntity(
            rec,
            targetId,
            resolvedKind,
            cleanTitle,
            mergedInto,
            entryHlc,
            existingEntry,
            editAuthority,
            ctx.txCtx.nowIso,
        )
    dao.upsertEntry(updatedEntry)
    ctx.txCtx.onEntryUpserted(updatedEntry.id)
    mergeIncomingEntrySubtables(
        dao,
        targetId,
        mergedInto,
        EntryKind.fromWireValue(updatedEntry.kind),
        rec,
        existingEntry,
        updatedEntry,
        entryHlc,
        entryIncomingWins,
        editAuthority,
        itemAction,
        ctx,
    )
    return mergedInto?.let { targetId to it }
}

private fun resolveEntryIncomingWins(
    editAuthority: EditMergeAuthority,
    entryHlc: String,
    existingEntry: EntryEntity?,
): Boolean =
    editAuthority == EditMergeAuthority.INCOMING_EDIT ||
        editAuthority != EditMergeAuthority.EXISTING_EDIT &&
            shouldIncomingWinHlc(entryHlc, existingEntry?.hlc, existingEntry?.isLocalDirty == true)

@Suppress("LongParameterList")
private suspend fun mergeIncomingEntrySubtables(
    dao: RocheDao,
    targetId: String,
    mergedInto: String?,
    resolvedKind: EntryKind,
    rec: SyncEntryRecordDto,
    existingEntry: EntryEntity?,
    updatedEntry: EntryEntity,
    entryHlc: String,
    entryIncomingWins: Boolean,
    editAuthority: EditMergeAuthority,
    itemAction: ItemTombstoneAction,
    ctx: IncomingEntriesMergeCtx,
) {
    rec.collectionSpec?.let { specDto ->
        mergeIncomingSpecInDao(ctx.txCtx, targetId, specDto, resolvedKind)
    }
    rec.feedSource?.let { fsDto ->
        mergeIncomingFeedSourceInDao(
            dao = dao,
            targetId = targetId,
            fsDto = fsDto,
            entryTitle = rec.title.trim(),
            entryHlc = entryHlc,
            ctx = ctx,
        )
    }
    if (itemAction != ItemTombstoneAction.SUPPRESS_INBOX_ONLY) {
        mergeContentAndStateInDao(
            txCtx = ctx.txCtx,
            targetId = targetId,
            rec = rec,
            mergedEntry = updatedEntry,
            entryHlc = entryHlc,
            entryIncomingWins = entryIncomingWins,
        )
    }
    mergeIncomingIdentifiersInDao(
        dao = dao,
        targetId = targetId,
        mergedInto = mergedInto,
        resolvedKind = resolvedKind,
        rec = rec,
        existingUrl = existingEntry?.url,
        editAuthority = editAuthority,
        idRemap = ctx.idRemap,
    )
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
    if (rec.feedSource != null || rec.collectionSpec != null) return ItemTombstoneAction.ALLOW
    if (rec.state == null && rec.content == null) return ItemTombstoneAction.ALLOW
    val rawId = rec.id.trim()
    val parentFeeds = ctx.parentFeedsByEntryId[rawId].orEmpty()
    val inboxState = rec.state?.inboxState?.trim()?.lowercase(Locale.ROOT)
    val eligibleForCheck =
        parentFeeds.isEmpty() ||
            inboxState == INBOX_STATE_UNREAD ||
            inboxState == INBOX_STATE_DISMISSED ||
            rec.content != null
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
    val stateHlc =
        rec.state?.let { st ->
            ctx.txCtx.resolveHlc(
                st.hlc.ifBlank { entryHlc },
                st.interactionUpdatedAt ?: rec.updatedAt,
            )
        }
    val maxIncHlc = maxHlc(entryHlc, stateHlc)
    val inboxState = rec.state?.inboxState?.trim()?.lowercase(Locale.ROOT)
    val carriesLiveInbox =
        inboxState == INBOX_STATE_UNREAD ||
            inboxState == INBOX_STATE_DISMISSED ||
            rec.content != null ||
            rawId in ctx.incomingWtrEntryIds
    var suppressed = false
    for (tomb in matchingTombs) {
        if (compareHlc(maxIncHlc, tomb.hlc) <= 0) {
            suppressed = true
        } else if (carriesLiveInbox) {
            ctx.txCtx.deleteTombstone(TOMBSTONE_ENTITY_ITEM, tomb.naturalKey)
        }
    }
    return when {
        !suppressed -> ItemTombstoneAction.ALLOW
        isPureInboxRecord(dao, rec, rawId, ctx.incomingCatalogReferencedIds) ->
            ItemTombstoneAction.SUPPRESS_ENTRY
        else -> ItemTombstoneAction.SUPPRESS_INBOX_ONLY
    }
}

private suspend fun isPureInboxRecord(
    dao: RocheDao,
    rec: SyncEntryRecordDto,
    rawId: String,
    incomingCatalogReferencedIds: Set<String>,
): Boolean =
    rec.releaseYear == null &&
        hasOnlyInboxMetadata(rec.metadata) &&
        rec.identifiers.all {
            val scheme = normalizeIdentifierScheme(it.scheme)
            scheme == "url" || scheme == "arxiv" || scheme == SCHEME_FEED_GUID
        } &&
        rawId !in incomingCatalogReferencedIds &&
        (rawId.isEmpty() || !dao.entryHasCatalogHistory(rawId))

private fun hasOnlyInboxMetadata(metadata: JsonElement?): Boolean =
    metadata == null ||
        metadata is JsonObject && metadata.keys.all { it in INBOX_ONLY_METADATA_KEYS }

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
    val fsHlc = txCtx.resolveHlc(fs.hlc, rec.updatedAt)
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

@Suppress("LongParameterList")
private suspend fun resolveIncomingTargetEntryId(
    dao: RocheDao,
    rec: SyncEntryRecordDto,
    resolvedKind: EntryKind,
    cleanTitle: String,
    feedSourceIdByCanonUrl: Map<String, String>,
    idRemap: Map<String, String> = emptyMap(),
): String {
    val rawId = rec.id.trim()
    val existingById = rawId.takeIf { it.isNotEmpty() && dao.getEntryById(it) != null }
    return existingById
        ?: matchFeedOrSpecOwnerId(dao, rec, rawId, cleanTitle, feedSourceIdByCanonUrl)
        ?: matchIdentifierOwnerId(dao, rec.identifiers, resolvedKind, idRemap)
        ?: matchCanonicalUrlOwnerId(dao, rec.url, resolvedKind)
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

private suspend fun matchFeedOrSpecOwnerId(
    dao: RocheDao,
    rec: SyncEntryRecordDto,
    rawId: String,
    cleanTitle: String,
    feedSourceIdByCanonUrl: Map<String, String>,
): String? {
    val fs = rec.feedSource
    if (fs != null) {
        val canonUrl = canonicalizeSyncUrl(fs.feedUrl)
        val existingId = feedSourceIdByCanonUrl[canonUrl]
        return existingId ?: rawId.ifEmpty { allocateUnoccupiedFeedId(dao, canonUrl) }
    }
    val spec = rec.collectionSpec ?: return null
    return if (CollectionRole.fromWireValue(spec.role) == CollectionRole.TAG) {
        val normTag = normalizeTagName(cleanTitle)
        dao.getTagByName(normTag)?.id ?: rawId.ifEmpty { deterministicTagId(normTag) }
    } else {
        val slug = spec.slug?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        slug?.let { dao.getCollectionSpecBySlug(it) }?.takeIf { !isProtectedSpec(it) }?.collectionId
    }
}

private suspend fun allocateUnoccupiedFeedId(dao: RocheDao, canonUrl: String): String {
    val detId = deterministicFeedId(canonUrl)
    val occupied = dao.getFeedSourceById(detId) != null || dao.getEntryById(detId) != null
    return if (occupied) UUID.randomUUID().toString() else detId
}

private suspend fun matchIdentifierOwnerId(
    dao: RocheDao,
    identifiers: List<EntryIdentifierDto>,
    resolvedKind: EntryKind,
    idRemap: Map<String, String>,
): String? {
    for (ident in identifiers) {
        val matched = matchSingleIdentifierOwner(dao, ident, resolvedKind, idRemap)
        if (matched != null) return matched
    }
    return null
}

private suspend fun matchSingleIdentifierOwner(
    dao: RocheDao,
    ident: EntryIdentifierDto,
    resolvedKind: EntryKind,
    idRemap: Map<String, String>,
): String? {
    val s = normalizeIdentifierScheme(ident.scheme)
    val rawVal = normalizeIdentifierValue(resolvedKind, s, ident.value)
    val v = if (s == SCHEME_FEED_GUID) remapFeedGuidValue(rawVal, idRemap) else rawVal
    if (s.isEmpty() || v.isEmpty()) return null
    val owner = dao.getEntryIdByIdentifier(s, v)
    val resolved = owner?.let { followMergedIdInDao(dao, it) ?: it }
    val compatible =
        resolved != null &&
            (s != "url" && s != IDENT_SCHEME_FEED_URL ||
                dao.getEntryById(resolved)?.let {
                    EntryKind.fromWireValue(it.kind) == resolvedKind
                } != false)
    return resolved.takeIf { compatible }
}

internal fun remapFeedGuidValue(rawValue: String, idRemap: Map<String, String>): String {
    val sepIdx = if (idRemap.isEmpty()) -1 else rawValue.indexOf(':')
    val remapped = if (sepIdx > 0) idRemap[rawValue.substring(0, sepIdx)] else null
    return if (remapped != null) "$remapped${rawValue.substring(sepIdx)}" else rawValue
}

private suspend fun matchCanonicalUrlOwnerId(
    dao: RocheDao,
    rawUrl: String?,
    resolvedKind: EntryKind,
): String? {
    val cleanUrl = rawUrl?.trim()?.takeIf { it.isNotEmpty() }?.let(::canonicalizeSyncUrl)
    val urlOwner = cleanUrl?.let { dao.getEntryIdByIdentifier("url", it) }
    val resolved = urlOwner?.let { followMergedIdInDao(dao, it) ?: it }
    return resolved?.takeIf { dao.getEntryById(it)?.kind == resolvedKind.wireValue }
}

private enum class EditMergeAuthority {
    INCOMING_EDIT,
    EXISTING_EDIT,
    EQUAL_EDIT,
    UNEDITED,
}

private fun resolveEditMergeAuthority(
    existing: EntryEntity?,
    incomingMeta: JsonObject?,
): EditMergeAuthority {
    val exEdit = extractEntryEditedHlc(existing?.metadataJson)
    val incEdit = extractEntryEditedHlc(incomingMeta)
    return when {
        incEdit != null && (exEdit == null || compareHlc(incEdit, exEdit) > 0) ->
            EditMergeAuthority.INCOMING_EDIT
        exEdit != null && (incEdit == null || compareHlc(exEdit, incEdit) > 0) ->
            EditMergeAuthority.EXISTING_EDIT
        exEdit != null && incEdit != null -> EditMergeAuthority.EQUAL_EDIT
        else -> EditMergeAuthority.UNEDITED
    }
}

@Suppress("LongParameterList")
private fun buildMergedEntryEntity(
    rec: SyncEntryRecordDto,
    targetId: String,
    resolvedKind: EntryKind,
    cleanTitle: String,
    mergedInto: String?,
    entryHlc: String,
    existing: EntryEntity?,
    editAuthority: EditMergeAuthority,
    nowIso: String,
): EntryEntity {
    val incomingWins = resolveEntryIncomingWins(editAuthority, entryHlc, existing)
    val richerSummary =
        pickRicherString(existing?.summary, rec.summary)?.take(MAX_SQLITE_SUMMARY_CHARS)
    val sanitizedIncomingMeta = sanitizePodcastMetadataObject(rec.metadata as? JsonObject)
    val mergedMetadataJson =
        mergeEntryMetadataJson(
            existingJson = existing?.metadataJson ?: "{}",
            incomingMeta = sanitizedIncomingMeta,
            incomingWins = incomingWins,
        )
    return when {
        editAuthority == EditMergeAuthority.INCOMING_EDIT ->
            buildIncomingEditedEntryEntity(
                rec = rec,
                targetId = targetId,
                resolvedKind = resolvedKind,
                cleanTitle = cleanTitle,
                mergedInto = mergedInto,
                entryHlc = entryHlc,
                existing = existing,
                metadataJson = mergedMetadataJson,
                nowIso = nowIso,
            )
        (editAuthority == EditMergeAuthority.EXISTING_EDIT ||
            editAuthority == EditMergeAuthority.EQUAL_EDIT) && existing != null ->
            existing.copy(
                metadataJson = mergedMetadataJson,
                mergedIntoId = mergedInto ?: existing.mergedIntoId,
                hlc = maxHlc(entryHlc, existing.hlc),
            )
        existing != null && !incomingWins ->
            mergePassiveEntryFields(
                existing,
                rec,
                cleanTitle,
                richerSummary,
                mergedMetadataJson,
                mergedInto,
            )
        else ->
            buildWinningEntryEntity(
                rec = rec,
                targetId = targetId,
                resolvedKind = resolvedKind,
                cleanTitle = cleanTitle,
                mergedInto = mergedInto,
                entryHlc = entryHlc,
                existing = existing,
                richerSummary = richerSummary,
                metadataJson = mergedMetadataJson,
                incomingWins = incomingWins,
                nowIso = nowIso,
            )
    }
}

@Suppress("LongParameterList")
private fun buildIncomingEditedEntryEntity(
    rec: SyncEntryRecordDto,
    targetId: String,
    resolvedKind: EntryKind,
    cleanTitle: String,
    mergedInto: String?,
    entryHlc: String,
    existing: EntryEntity?,
    metadataJson: String,
    nowIso: String,
): EntryEntity {
    val canChangeKind =
        existing == null ||
            EntryKind.fromWireValue(existing.kind) != EntryKind.COLLECTION &&
                resolvedKind != EntryKind.COLLECTION &&
                rec.collectionSpec == null &&
                rec.feedSource == null
    val effectiveKind = if (canChangeKind) resolvedKind.wireValue else existing.kind
    val effectiveTitle = cleanTitle.ifEmpty {
        existing?.title ?: rec.feedSource?.feedUrl ?: targetId
    }
    val cleanUrl = rec.url?.trim()?.takeIf { it.isNotEmpty() }
    val cleanPub = rec.publishedAt?.trim()?.takeIf { it.isNotEmpty() }
    val cleanSummary =
        rec.summary?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_SQLITE_SUMMARY_CHARS)
    return EntryEntity(
        id = targetId,
        kind = effectiveKind,
        title = effectiveTitle,
        creatorsJson = encodeCreatorsJson(rec.creators),
        url = cleanUrl,
        publishedAt = cleanPub,
        releaseYear = rec.releaseYear ?: extractYearPrefix(cleanPub),
        summary = cleanSummary,
        thumbnailUrl = sanitizeHttpUrl(rec.thumbnailUrl) ?: existing?.thumbnailUrl,
        metadataJson = metadataJson,
        mergedIntoId = mergedInto ?: existing?.mergedIntoId,
        createdAt = nonBlankOrFallback(rec.createdAt, existing?.createdAt) ?: nowIso,
        updatedAt = nonBlankOrFallback(rec.updatedAt, existing?.updatedAt) ?: nowIso,
        hlc = maxHlc(entryHlc, existing?.hlc),
        isLocalDirty = false,
    )
}

@Suppress("LongParameterList")
private fun mergePassiveEntryFields(
    existing: EntryEntity,
    rec: SyncEntryRecordDto,
    cleanTitle: String,
    richerSummary: String?,
    metadataJson: String,
    mergedInto: String?,
): EntryEntity {
    val nextTitle =
        resolveUneditedMergedTitle(
            existingTitle = existing.title,
            existingUrl = existing.url,
            incomingTitle = cleanTitle,
            incomingUrl = rec.url,
            feedUrl = rec.feedSource?.feedUrl,
        )
    val creatorsJson =
        when {
            existing.creatorsJson != "[]" -> existing.creatorsJson
            rec.creators.isNotEmpty() -> encodeCreatorsJson(rec.creators)
            else -> "[]"
        }
    val cleanUrl = rec.url?.trim()?.takeIf { it.isNotEmpty() }
    val cleanPub = rec.publishedAt?.trim()?.takeIf { it.isNotEmpty() }
    return existing.copy(
        title = nextTitle,
        creatorsJson = creatorsJson,
        url = existing.url ?: cleanUrl,
        publishedAt = existing.publishedAt ?: cleanPub,
        releaseYear = existing.releaseYear ?: rec.releaseYear,
        summary = richerSummary,
        thumbnailUrl = existing.thumbnailUrl ?: sanitizeHttpUrl(rec.thumbnailUrl),
        metadataJson = metadataJson,
        mergedIntoId = mergedInto ?: existing.mergedIntoId,
    )
}

private fun isPlaceholderSyncedTitle(title: String, entryUrl: String?, feedUrl: String?): Boolean =
    if (feedUrl != null) {
        isSyncPlaceholderFeedTitle(title, feedUrl)
    } else {
        isPlaceholderEntryTitle(title, entryUrl)
    }

private fun resolveUneditedMergedTitle(
    existingTitle: String,
    existingUrl: String?,
    incomingTitle: String,
    incomingUrl: String?,
    feedUrl: String? = null,
): String {
    if (incomingTitle.isEmpty()) return existingTitle
    val existingIsPlaceholder = isPlaceholderSyncedTitle(existingTitle, existingUrl, feedUrl)
    val incomingIsPlaceholder =
        isPlaceholderSyncedTitle(incomingTitle, incomingUrl ?: existingUrl, feedUrl)
    return if (existingIsPlaceholder && !incomingIsPlaceholder) incomingTitle else existingTitle
}

@Suppress("LongParameterList")
private fun buildWinningEntryEntity(
    rec: SyncEntryRecordDto,
    targetId: String,
    resolvedKind: EntryKind,
    cleanTitle: String,
    mergedInto: String?,
    entryHlc: String,
    existing: EntryEntity?,
    richerSummary: String?,
    metadataJson: String,
    incomingWins: Boolean,
    nowIso: String,
): EntryEntity {
    val effectiveTitle = resolveWinningEntryTitle(existing, cleanTitle, rec, targetId)
    val creatorsJson =
        if (rec.creators.isNotEmpty()) {
            encodeCreatorsJson(rec.creators)
        } else {
            existing?.creatorsJson ?: "[]"
        }
    return EntryEntity(
        id = targetId,
        kind = resolvedKind.wireValue,
        title = effectiveTitle,
        creatorsJson = creatorsJson,
        url = nonBlankOrFallback(rec.url, existing?.url),
        publishedAt = nonBlankOrFallback(rec.publishedAt, existing?.publishedAt),
        releaseYear = rec.releaseYear ?: existing?.releaseYear,
        summary = richerSummary,
        thumbnailUrl = sanitizeHttpUrl(rec.thumbnailUrl) ?: existing?.thumbnailUrl,
        metadataJson = metadataJson,
        mergedIntoId = mergedInto ?: existing?.mergedIntoId,
        createdAt = nonBlankOrFallback(rec.createdAt, existing?.createdAt) ?: nowIso,
        updatedAt = nonBlankOrFallback(rec.updatedAt, existing?.updatedAt) ?: nowIso,
        hlc = maxHlc(entryHlc, existing?.hlc),
        isLocalDirty = existing?.isLocalDirty == true && !incomingWins,
    )
}

private fun resolveWinningEntryTitle(
    existing: EntryEntity?,
    cleanTitle: String,
    rec: SyncEntryRecordDto,
    targetId: String,
): String {
    val feedUrl = rec.feedSource?.feedUrl
    val keepExistingNonPlaceholder =
        existing != null &&
            cleanTitle.isNotEmpty() &&
            isPlaceholderSyncedTitle(cleanTitle, rec.url ?: existing.url, feedUrl) &&
            !isPlaceholderSyncedTitle(existing.title, existing.url, feedUrl)
    return if (keepExistingNonPlaceholder) {
        existing.title
    } else {
        cleanTitle.ifEmpty { existing?.title ?: feedUrl ?: targetId }
    }
}

private fun nonBlankOrFallback(primary: String?, fallback: String?): String? =
    primary?.trim()?.takeIf { it.isNotEmpty() } ?: fallback

private suspend fun mergeIncomingSpecInDao(
    txCtx: SyncTransactionContext,
    targetId: String,
    specDto: SyncCollectionSpecDto,
    resolvedKind: EntryKind,
) {
    val dao = txCtx.dao
    val existing = dao.getCollectionSpecById(targetId)
    val cleanColor = specDto.color?.trim()?.takeIf { it.isNotEmpty() } ?: existing?.color
    if (mergeProtectedSystemSpecInDao(txCtx, targetId, cleanColor)) return
    if (existing != null && isProtectedSpec(existing)) return
    val role = CollectionRole.fromWireValue(specDto.role)
    if (role == CollectionRole.SYSTEM && targetId != UP_NEXT_COLLECTION_ID) return
    val cleanSlug =
        if (role == CollectionRole.TAG) {
            val entryTitle = dao.getEntryById(targetId)?.title.orEmpty()
            "tag:${normalizeTagName(entryTitle)}"
        } else {
            specDto.slug?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
                ?: existing?.slug
        }
    val cleanRule = specDto.ruleJson?.trim()?.takeIf { it.isNotEmpty() } ?: existing?.ruleJson
    val updatedSpec =
        CollectionSpecEntity(
            collectionId = targetId,
            slug = cleanSlug,
            role = role.wireValue,
            ruleJson = cleanRule,
            color = cleanColor,
        )
    dao.upsertCollectionSpec(updatedSpec)
    val persistedSpec = dao.getCollectionSpecById(targetId)
    if (persistedSpec != null) {
        txCtx.onSpecUpserted(persistedSpec)
    }
    insertIncomingSpecIdentifier(
        dao = dao,
        targetId = targetId,
        role = role,
        resolvedKind = resolvedKind,
        cleanSlug = cleanSlug,
        persistedSlug = persistedSpec?.slug,
    )
}

@Suppress("LongParameterList")
private suspend fun insertIncomingSpecIdentifier(
    dao: RocheDao,
    targetId: String,
    role: CollectionRole,
    resolvedKind: EntryKind,
    cleanSlug: String?,
    persistedSlug: String?,
) {
    if (cleanSlug.isNullOrEmpty()) return
    if (persistedSlug != cleanSlug) return
    if (role == CollectionRole.TAG) {
        val tagVal = cleanSlug.removePrefix("tag:")
        if (tagVal.isNotEmpty()) {
            dao.insertEntryIdentifierIgnore(EntryIdentifierEntity("tag", tagVal, targetId))
        }
    } else if (resolvedKind == EntryKind.COLLECTION) {
        dao.insertEntryIdentifierIgnore(EntryIdentifierEntity("slug", cleanSlug, targetId))
    }
}

private suspend fun mergeProtectedSystemSpecInDao(
    txCtx: SyncTransactionContext,
    targetId: String,
    cleanColor: String?,
): Boolean {
    if (targetId != STARRED_COLLECTION_ID && targetId != WANT_TO_READ_COLLECTION_ID) return false
    val isStarred = targetId == STARRED_COLLECTION_ID
    val slug = if (isStarred) STARRED_SLUG else WANT_TO_READ_SLUG
    val spec =
        CollectionSpecEntity(
            collectionId = targetId,
            slug = slug,
            role = if (isStarred) CollectionRole.LIST.wireValue else CollectionRole.WANT.wireValue,
            ruleJson = null,
            color = cleanColor,
        )
    txCtx.dao.upsertCollectionSpec(spec)
    txCtx.onSpecUpserted(spec)
    txCtx.dao.insertEntryIdentifierIgnore(EntryIdentifierEntity("slug", slug, targetId))
    return true
}

private data class FeedSourceMergeResult(
    val entity: FeedSourceEntity,
    val deferredUrlCollision: Boolean,
    val configWins: Boolean,
)

@Suppress("LongParameterList")
private suspend fun mergeIncomingFeedSourceInDao(
    dao: RocheDao,
    targetId: String,
    fsDto: SyncFeedSourceDto,
    entryTitle: String,
    entryHlc: String,
    ctx: IncomingEntriesMergeCtx,
) {
    val existing = dao.getFeedSourceById(targetId)
    val fsHlc = ctx.txCtx.resolveHlc(fsDto.hlc.ifBlank { entryHlc }, fsDto.lastPolledAt)
    val allowIncomingFeedUrl =
        canAcceptSyncedFeedUrl(targetId, existing, fsDto.feedUrl, ctx.txCtx.feedIdByCanonUrl())
    if (existing == null && !allowIncomingFeedUrl) return
    val mergeResult =
        buildMergedFeedSourceEntity(
            targetId = targetId,
            fsDto = fsDto,
            entryTitle = entryTitle,
            existing = existing,
            fsHlc = fsHlc,
            allowIncomingFeedUrl = allowIncomingFeedUrl,
        )
    if (mergeResult.deferredUrlCollision) {
        ctx.deferredFeedUrlIds.add(targetId)
    }
    val merged = mergeResult.entity
    ensureFeedCollectionSpec(ctx.txCtx, targetId)
    val urlChanged = existing != null && merged.feedUrl != existing.feedUrl
    dao.upsertFeedSource(merged)
    syncFeedEntryAfterSourceMerge(
        dao = dao,
        targetId = targetId,
        existing = existing,
        merged = merged,
        urlChanged = urlChanged,
        configWins = mergeResult.configWins,
    )
    updateFeedUrlIndexesAfterMerge(dao, targetId, existing, merged, urlChanged, ctx)
    dao.clearFallbackFeedTitleForFeed(targetId)
}

private suspend fun ensureFeedCollectionSpec(txCtx: SyncTransactionContext, targetId: String) {
    if (txCtx.dao.getCollectionSpecById(targetId) != null) return
    val spec =
        CollectionSpecEntity(
            collectionId = targetId,
            slug = null,
            role = TOMBSTONE_ENTITY_FEED,
        )
    txCtx.dao.upsertCollectionSpec(spec)
    txCtx.onSpecUpserted(spec)
}

@Suppress("LongParameterList")
private suspend fun updateFeedUrlIndexesAfterMerge(
    dao: RocheDao,
    targetId: String,
    existing: FeedSourceEntity?,
    merged: FeedSourceEntity,
    urlChanged: Boolean,
    ctx: IncomingEntriesMergeCtx,
) {
    val canonFeedUrl = canonicalizeSyncUrl(merged.feedUrl)
    if (urlChanged && existing != null) {
        dao.replaceEntryIdentifier(targetId, IDENT_SCHEME_FEED_URL, canonFeedUrl)
        val migrated =
            dao.copyItemTombstonesForFeedUrl(existing.feedUrl, merged.feedUrl, markDirty = false)
        registerMigratedItemTombstones(migrated, ctx)
        ctx.movedFeedsById[targetId] = canonFeedUrl
    } else if (canonFeedUrl.isNotEmpty()) {
        dao.insertEntryIdentifierIgnore(
            EntryIdentifierEntity(IDENT_SCHEME_FEED_URL, canonFeedUrl, targetId)
        )
    }
    ctx.txCtx.onFeedUpserted(merged, previousFeedUrl = existing?.feedUrl)
}

private fun registerMigratedItemTombstones(
    migrated: List<TombstoneEntity>,
    ctx: IncomingEntriesMergeCtx,
) {
    ctx.txCtx.registerTombstones(migrated)
    for (tomb in migrated) {
        val parts = tomb.naturalKey.split('\u0000')
        if (parts.size == 2) {
            val canonFeed =
                if (parts[0] == ITEM_TOMBSTONE_MANUAL_PREFIX) {
                    null
                } else {
                    canonicalizeSyncUrl(parts[0])
                }
            val canonItem = canonicalizeSyncUrl(parts[1])
            ctx.itemDetIdToNatKey[deterministicItemId(canonFeed, canonItem)] = tomb.naturalKey
        }
    }
}

private fun canAcceptSyncedFeedUrl(
    targetId: String,
    existing: FeedSourceEntity?,
    incomingUrl: String,
    feedSourceIdByCanonUrl: Map<String, String>,
): Boolean {
    val trimmed = incomingUrl.trim()
    if (trimmed.isEmpty()) return false
    if (existing != null && trimmed == existing.feedUrl) return true
    val canon = canonicalizeSyncUrl(trimmed)
    val indexedOwner = feedSourceIdByCanonUrl[canon]
    return indexedOwner == null || indexedOwner == targetId
}

@Suppress("LongParameterList")
private suspend fun syncFeedEntryAfterSourceMerge(
    dao: RocheDao,
    targetId: String,
    existing: FeedSourceEntity?,
    merged: FeedSourceEntity,
    urlChanged: Boolean,
    configWins: Boolean,
) {
    val expectedFeedKind = entryKindForFeedTypeWire(merged.sourceType)
    val currentEntry = dao.getEntryById(targetId) ?: return
    val nextTitle =
        resolveMergedFeedEntryTitle(currentEntry, existing, merged, urlChanged, configWins)
    val nextUrl = resolveMergedFeedEntryUrl(currentEntry, existing, merged, urlChanged)
    val entryChanged =
        currentEntry.kind != expectedFeedKind ||
            nextTitle != currentEntry.title ||
            nextUrl != currentEntry.url
    if (entryChanged) {
        dao.upsertEntry(
            currentEntry.copy(
                kind = expectedFeedKind,
                title = nextTitle,
                url = nextUrl,
                hlc = maxHlc(currentEntry.hlc, merged.hlc),
                isLocalDirty = currentEntry.isLocalDirty || merged.isLocalDirty,
            )
        )
    }
}

private fun resolveMergedFeedEntryTitle(
    currentEntry: EntryEntity,
    existing: FeedSourceEntity?,
    merged: FeedSourceEntity,
    urlChanged: Boolean,
    configWins: Boolean,
): String {
    val mergedFeedTitle = merged.feedTitle?.trim()?.takeIf { it.isNotEmpty() }
    val hasRealMergedFeedTitle =
        mergedFeedTitle != null && !isSyncPlaceholderFeedTitle(mergedFeedTitle, merged.feedUrl)
    val currentEntryIsPlaceholder =
        isSyncPlaceholderFeedTitle(currentEntry.title, merged.feedUrl) ||
            existing != null && isSyncPlaceholderFeedTitle(currentEntry.title, existing.feedUrl)
    val feedConfigSupersedesEntry = configWins && compareHlc(merged.hlc, currentEntry.hlc) >= 0
    if (hasRealMergedFeedTitle && (currentEntryIsPlaceholder || feedConfigSupersedesEntry)) {
        return mergedFeedTitle
    }
    if (!urlChanged || existing == null || mergedFeedTitle != null) {
        return currentEntry.title
    }
    val wasFallbackTitle =
        currentEntry.title.isBlank() || isPlaceholderFeedTitle(currentEntry.title, existing.feedUrl)
    return if (wasFallbackTitle) merged.feedUrl else currentEntry.title
}

private fun resolveMergedFeedEntryUrl(
    currentEntry: EntryEntity,
    existing: FeedSourceEntity?,
    merged: FeedSourceEntity,
    urlChanged: Boolean,
): String? {
    if (!urlChanged || existing == null) return currentEntry.url
    val curUrl = currentEntry.url
    val wasOldFeedOrSite =
        curUrl == null || curUrl == existing.feedUrl || curUrl == existing.siteUrl
    return if (wasOldFeedOrSite) merged.feedUrl else curUrl
}

private fun feedIncomingTelemetry(fsDto: SyncFeedSourceDto): PollTelemetrySnapshot =
    normalizePollTelemetry(
        lastPolledAt = fsDto.lastPolledAt,
        lastPolledBy = fsDto.lastPolledBy,
        lastError = fsDto.lastError,
        lastErrorBy = fsDto.lastErrorBy,
        consecutiveFailures = fsDto.consecutiveFailures,
    )

private fun feedExistingTelemetry(existing: FeedSourceEntity): PollTelemetrySnapshot =
    PollTelemetrySnapshot(
        lastPolledAt = existing.lastPolledAt,
        lastPolledBy = existing.lastPolledBy,
        lastError = existing.lastError,
        lastErrorBy = existing.lastErrorBy,
        consecutiveFailures = existing.consecutiveFailures,
    )

private fun resolveMergedFeedPollTelemetry(
    existing: FeedSourceEntity,
    fsDto: SyncFeedSourceDto,
    resolvedFeedUrl: String,
    configWins: Boolean,
    urlChanged: Boolean,
): PollTelemetrySnapshot {
    val incomingMatchesUrl =
        canonicalizeSyncUrl(fsDto.feedUrl) == canonicalizeSyncUrl(resolvedFeedUrl)
    return when {
        urlChanged ->
            if (!incomingMatchesUrl || fsDto.lastPolledAt.isNullOrBlank()) {
                PollTelemetrySnapshot(null, null, null, null, 0)
            } else {
                feedIncomingTelemetry(fsDto)
            }
        !incomingMatchesUrl -> feedExistingTelemetry(existing).normalized()
        else ->
            mergeSameSourcePollTelemetry(
                existing = feedExistingTelemetry(existing),
                incoming = feedIncomingTelemetry(fsDto),
                configWins = configWins,
                existingIsActive = existing.isActive,
                incomingIsActive = fsDto.isActive,
            )
    }
}

private fun buildNewFeedSourceEntity(
    targetId: String,
    fsDto: SyncFeedSourceDto,
    entryTitle: String,
    fsHlc: String,
): FeedSourceEntity {
    val telemetry = feedIncomingTelemetry(fsDto)
    val trimmedUrl = fsDto.feedUrl.trim()
    val cleanFsTitle =
        fsDto.feedTitle?.trim()?.takeIf {
            it.isNotEmpty() && !isUrlPlaceholderFeedTitle(it, trimmedUrl)
        }
    val cleanEntryTitle =
        entryTitle.trim().takeIf { it.isNotEmpty() && !isUrlPlaceholderFeedTitle(it, trimmedUrl) }
    return FeedSourceEntity(
        collectionId = targetId,
        feedUrl = trimmedUrl,
        siteUrl = null,
        sourceType = fsDto.sourceType.ifBlank { "rss" },
        feedTitle = cleanFsTitle ?: cleanEntryTitle,
        language = fsDto.language?.takeIf { it.isNotBlank() },
        pollInterval = fsDto.pollInterval,
        isActive = fsDto.isActive,
        lastPolledAt = telemetry.lastPolledAt,
        lastPolledBy = telemetry.lastPolledBy,
        lastError = telemetry.lastError,
        lastErrorBy = telemetry.lastErrorBy,
        consecutiveFailures = telemetry.consecutiveFailures,
        autoDownloadEpisodes = fsDto.autoDownloadEpisodes ?: false,
        customPlaybackSpeed = sanitizePodcastPlaybackSpeed(fsDto.customPlaybackSpeed),
        skipIntroSecs = sanitizePodcastSkipSeconds(fsDto.skipIntroSecs ?: 0),
        skipEndingSecs = sanitizePodcastSkipSeconds(fsDto.skipEndingSecs ?: 0),
        skipSilence = fsDto.skipSilence,
        newEpisodesAction = NewEpisodesAction.fromWireValue(fsDto.newEpisodesAction).wireValue,
        includeFilter = sanitizePodcastFilter(fsDto.includeFilter),
        excludeFilter = sanitizePodcastFilter(fsDto.excludeFilter),
        minDurationSecs = sanitizePodcastMinDuration(fsDto.minDurationSecs),
        hlc = fsHlc,
        isLocalDirty = false,
        includeShorts = fsDto.includeShorts,
        fetchFullContent = fsDto.fetchFullContent,
    )
}

@Suppress("LongParameterList")
private fun buildMergedFeedSourceEntity(
    targetId: String,
    fsDto: SyncFeedSourceDto,
    entryTitle: String,
    existing: FeedSourceEntity?,
    fsHlc: String,
    allowIncomingFeedUrl: Boolean = true,
): FeedSourceMergeResult {
    if (existing == null) {
        return FeedSourceMergeResult(
            entity = buildNewFeedSourceEntity(targetId, fsDto, entryTitle, fsHlc),
            deferredUrlCollision = false,
            configWins = true,
        )
    }
    val configWins = shouldIncomingWinHlc(fsHlc, existing.hlc, existing.isLocalDirty)
    val trimmedUrl = fsDto.feedUrl.trim()
    val wantsUrlChange = configWins && trimmedUrl.isNotEmpty() && trimmedUrl != existing.feedUrl
    val deferredUrlCollision = wantsUrlChange && !allowIncomingFeedUrl
    val resolvedFeedUrl =
        if (wantsUrlChange && allowIncomingFeedUrl) trimmedUrl else existing.feedUrl
    val urlChanged = resolvedFeedUrl != existing.feedUrl
    val telemetry =
        resolveMergedFeedPollTelemetry(existing, fsDto, resolvedFeedUrl, configWins, urlChanged)
    val merged =
        assembleMergedFeedSource(
            targetId = targetId,
            existing = existing,
            fsDto = fsDto,
            entryTitle = entryTitle,
            fsHlc = fsHlc,
            resolvedFeedUrl = resolvedFeedUrl,
            urlChanged = urlChanged,
            configWins = configWins,
            deferredUrlCollision = deferredUrlCollision,
            telemetry = telemetry,
        )
    return FeedSourceMergeResult(merged, deferredUrlCollision, configWins)
}

@Suppress("LongParameterList")
private fun assembleMergedFeedSource(
    targetId: String,
    existing: FeedSourceEntity,
    fsDto: SyncFeedSourceDto,
    entryTitle: String,
    fsHlc: String,
    resolvedFeedUrl: String,
    urlChanged: Boolean,
    configWins: Boolean,
    deferredUrlCollision: Boolean,
    telemetry: PollTelemetrySnapshot,
): FeedSourceEntity {
    val existingTitle = cleanNonUrlFeedTitle(existing.feedTitle, existing.feedUrl, resolvedFeedUrl)
    val incomingTitle =
        cleanNonUrlFeedTitle(fsDto.feedTitle, resolvedFeedUrl, fsDto.feedUrl)
            ?: cleanNonUrlFeedTitle(entryTitle, resolvedFeedUrl, fsDto.feedUrl)
    val resolvedTitle =
        resolveMergedFeedSourceTitle(
            existingTitle = existingTitle,
            incomingTitle = incomingTitle,
            existingFeedUrl = existing.feedUrl,
            resolvedFeedUrl = resolvedFeedUrl,
            urlChanged = urlChanged,
            configWins = configWins,
        )
    val podcastSettings = resolveMergedPodcastSettings(existing, fsDto, configWins)
    return FeedSourceEntity(
        collectionId = targetId,
        feedUrl = resolvedFeedUrl,
        siteUrl = if (urlChanged) null else existing.siteUrl,
        sourceType = resolveMergedFeedSourceType(existing, fsDto, configWins),
        feedTitle = resolvedTitle,
        language = fsDto.language?.takeIf { it.isNotBlank() } ?: existing.language,
        pollInterval = if (configWins) fsDto.pollInterval else existing.pollInterval,
        isActive = if (configWins) fsDto.isActive else existing.isActive,
        lastPolledAt = telemetry.lastPolledAt,
        lastPolledBy = telemetry.lastPolledBy,
        lastError = telemetry.lastError,
        lastErrorBy = telemetry.lastErrorBy,
        consecutiveFailures = telemetry.consecutiveFailures,
        autoDownloadEpisodes = podcastSettings.autoDownloadEpisodes,
        customPlaybackSpeed = podcastSettings.customPlaybackSpeed,
        skipIntroSecs = podcastSettings.skipIntroSecs,
        skipEndingSecs = podcastSettings.skipEndingSecs,
        skipSilence = podcastSettings.skipSilence,
        newEpisodesAction = podcastSettings.newEpisodesAction.wireValue,
        includeFilter = podcastSettings.includeFilter,
        excludeFilter = podcastSettings.excludeFilter,
        minDurationSecs = podcastSettings.minDurationSecs,
        hlc = if (deferredUrlCollision) existing.hlc else maxHlc(fsHlc, existing.hlc),
        isLocalDirty =
            if (deferredUrlCollision) {
                existing.isLocalDirty
            } else {
                existing.isLocalDirty && !configWins
            },
        includeShorts = if (configWins) fsDto.includeShorts else existing.includeShorts,
        fetchFullContent = if (configWins) fsDto.fetchFullContent else existing.fetchFullContent,
    )
}

private fun resolveMergedPodcastSettings(
    existing: FeedSourceEntity,
    fsDto: SyncFeedSourceDto,
    configWins: Boolean,
): PodcastFeedSettings =
    if (configWins && fsDto.hasPodcastSettings()) {
        PodcastFeedSettings(
            autoDownloadEpisodes = fsDto.autoDownloadEpisodes ?: false,
            customPlaybackSpeed = sanitizePodcastPlaybackSpeed(fsDto.customPlaybackSpeed),
            skipIntroSecs = sanitizePodcastSkipSeconds(fsDto.skipIntroSecs ?: 0),
            skipEndingSecs = sanitizePodcastSkipSeconds(fsDto.skipEndingSecs ?: 0),
            skipSilence = fsDto.skipSilence,
            newEpisodesAction = NewEpisodesAction.fromWireValue(fsDto.newEpisodesAction),
            includeFilter = sanitizePodcastFilter(fsDto.includeFilter),
            excludeFilter = sanitizePodcastFilter(fsDto.excludeFilter),
            minDurationSecs = sanitizePodcastMinDuration(fsDto.minDurationSecs),
        )
    } else {
        PodcastFeedSettings(
            autoDownloadEpisodes = existing.autoDownloadEpisodes,
            customPlaybackSpeed = existing.customPlaybackSpeed,
            skipIntroSecs = existing.skipIntroSecs,
            skipEndingSecs = existing.skipEndingSecs,
            skipSilence = existing.skipSilence,
            newEpisodesAction = NewEpisodesAction.fromWireValue(existing.newEpisodesAction),
            includeFilter = existing.includeFilter,
            excludeFilter = existing.excludeFilter,
            minDurationSecs = existing.minDurationSecs,
        )
    }

private fun cleanNonUrlFeedTitle(
    rawTitle: String?,
    primaryUrl: String,
    secondaryUrl: String,
): String? =
    rawTitle?.trim()?.takeIf {
        it.isNotEmpty() &&
            !isUrlPlaceholderFeedTitle(it, primaryUrl) &&
            !isUrlPlaceholderFeedTitle(it, secondaryUrl)
    }

@Suppress("LongParameterList")
private fun resolveMergedFeedSourceTitle(
    existingTitle: String?,
    incomingTitle: String?,
    existingFeedUrl: String,
    resolvedFeedUrl: String,
    urlChanged: Boolean,
    configWins: Boolean,
): String? {
    if (urlChanged && configWins && isPlaceholderFeedTitle(existingTitle, existingFeedUrl)) {
        return incomingTitle
    }
    if (existingTitle == null || incomingTitle == null) {
        val clearExistingSyncPlaceholder =
            incomingTitle == null &&
                configWins &&
                isSyncPlaceholderFeedTitle(existingTitle, resolvedFeedUrl)
        return if (clearExistingSyncPlaceholder) null else existingTitle ?: incomingTitle
    }
    return pickWinningFeedSourceTitle(
        existingTitle = existingTitle,
        incomingTitle = incomingTitle,
        existingFeedUrl = existingFeedUrl,
        resolvedFeedUrl = resolvedFeedUrl,
        configWins = configWins,
    )
}

private fun pickWinningFeedSourceTitle(
    existingTitle: String,
    incomingTitle: String,
    existingFeedUrl: String,
    resolvedFeedUrl: String,
    configWins: Boolean,
): String {
    val existingIsPlaceholder =
        isSyncPlaceholderFeedTitle(existingTitle, existingFeedUrl) ||
            isSyncPlaceholderFeedTitle(existingTitle, resolvedFeedUrl)
    val incomingIsPlaceholder = isSyncPlaceholderFeedTitle(incomingTitle, resolvedFeedUrl)
    return when {
        existingIsPlaceholder && !incomingIsPlaceholder -> incomingTitle
        !existingIsPlaceholder && incomingIsPlaceholder -> existingTitle
        configWins -> incomingTitle
        else -> existingTitle
    }
}

private fun resolveMergedFeedSourceType(
    existing: FeedSourceEntity?,
    fsDto: SyncFeedSourceDto,
    configWins: Boolean,
): String =
    if (existing == null || configWins) {
        fsDto.sourceType.ifBlank { "rss" }
    } else {
        existing.sourceType
    }

@Suppress("LongParameterList")
private suspend fun mergeContentAndStateInDao(
    txCtx: SyncTransactionContext,
    targetId: String,
    rec: SyncEntryRecordDto,
    mergedEntry: EntryEntity,
    entryHlc: String,
    entryIncomingWins: Boolean,
) {
    mergeEntryContentRowInDao(
        txCtx.dao,
        targetId,
        rec.content,
        mergedEntry.summary,
        entryIncomingWins,
    )
    rec.state?.let { stateDto ->
        mergeEntryStateRowInDao(
            txCtx = txCtx,
            targetId = targetId,
            rec = rec,
            stateDto = stateDto,
            mergedEntry = mergedEntry,
            entryHlc = entryHlc,
        )
    }
}

private suspend fun mergeEntryContentRowInDao(
    dao: RocheDao,
    targetId: String,
    contentDto: SyncEntryContentDto?,
    summary: String?,
    entryIncomingWins: Boolean,
) {
    val existingContent = dao.getEntryContentById(targetId)
    if (contentDto == null && existingContent == null) return
    val richerHtml =
        pickRicherString(existingContent?.contentHtml, contentDto?.contentHtml)
            ?.take(MAX_SQLITE_HTML_CHARS)
    val rawType = resolveMergedContentType(existingContent, contentDto, entryIncomingWins)
    val mergedAudio = resolveMergedAudioUrl(existingContent, contentDto, entryIncomingWins)
    val mergedVideo = resolveMergedVideoUrl(existingContent, contentDto, rawType, entryIncomingWins)
    val mergedDuration =
        resolveMergedMediaDuration(
            existingContent = existingContent,
            contentDto = contentDto,
            rawType = rawType,
            mergedAudio = mergedAudio,
            mergedVideo = mergedVideo,
            summary = summary,
            richerHtml = richerHtml,
            entryIncomingWins = entryIncomingWins,
        )
    dao.upsertEntryContent(
        EntryContentEntity(
            entryId = targetId,
            contentType = rawType,
            contentText = existingContent?.contentText,
            contentHtml = richerHtml,
            audioUrl = mergedAudio,
            videoUrl = mergedVideo,
            duration = mergedDuration,
            thumbnailMediaId = existingContent?.thumbnailMediaId,
            fallbackFeedTitle = existingContent?.fallbackFeedTitle,
        )
    )
}

@Suppress("LongParameterList")
private fun resolveMergedMediaDuration(
    existingContent: EntryContentEntity?,
    contentDto: SyncEntryContentDto?,
    rawType: String,
    mergedAudio: String?,
    mergedVideo: String?,
    summary: String?,
    richerHtml: String?,
    entryIncomingWins: Boolean,
): String? {
    val hasMedia =
        !mergedAudio.isNullOrBlank() ||
            isAudioContentWire(rawType) ||
            !mergedVideo.isNullOrBlank() ||
            rawType.equals(ContentType.VIDEO.wireValue, ignoreCase = true)
    val hadExistingAudio =
        isAudioContentWire(existingContent?.contentType) ||
            !existingContent?.audioUrl.isNullOrBlank()
    val lostAudio = entryIncomingWins && contentDto != null && hadExistingAudio && !hasMedia
    val canUseIncoming =
        existingContent == null ||
            entryIncomingWins ||
            parseDurationToSecondsLong(existingContent.duration) == null
    val effectiveWireDuration =
        contentDto
            ?.duration
            ?.takeIf { canUseIncoming && hasMedia }
            ?.let(::formatDurationSecondsLabel)
    return resolveSyncedContentDuration(
        contentType = rawType,
        wireDuration = effectiveWireDuration,
        existingDuration = if (lostAudio) null else existingContent?.duration,
        summary = summary,
        contentText = existingContent?.contentText,
        contentHtml = richerHtml,
    )
}

private fun resolveMergedVideoUrl(
    existingContent: EntryContentEntity?,
    contentDto: SyncEntryContentDto?,
    mergedContentType: String,
    entryIncomingWins: Boolean,
): String? {
    if (contentDto == null) return existingContent?.videoUrl
    val incomingVideo = sanitizePublicHttpUrl(contentDto.videoUrl)
    val existingVideo = existingContent?.videoUrl?.trim()?.takeIf { it.isNotEmpty() }
    val preserveLegacyVideo =
        contentDto.videoUrl == null &&
            mergedContentType.equals(ContentType.VIDEO.wireValue, ignoreCase = true) &&
            existingVideo != null
    return when {
        preserveLegacyVideo -> existingVideo
        existingContent == null || entryIncomingWins -> incomingVideo
        existingVideo != null -> existingVideo
        else -> incomingVideo
    }
}

private fun isAudioContentWire(raw: String?): Boolean =
    raw.equals(ContentType.AUDIO.wireValue, ignoreCase = true) ||
        raw.equals(EntryKind.PODCAST.wireValue, ignoreCase = true)

private fun resolveMergedAudioUrl(
    existingContent: EntryContentEntity?,
    contentDto: SyncEntryContentDto?,
    entryIncomingWins: Boolean,
): String? {
    if (contentDto == null) return existingContent?.audioUrl
    val incomingAudio = contentDto.audioUrl?.trim()?.takeIf { it.isNotEmpty() }
    val existingAudio = existingContent?.audioUrl
    val isExistingAudioType = isAudioContentWire(existingContent?.contentType)
    return when {
        existingContent == null || entryIncomingWins -> incomingAudio
        !existingAudio.isNullOrBlank() -> existingAudio
        isExistingAudioType -> incomingAudio
        else -> null
    }
}

private fun resolveMergedContentType(
    existingContent: EntryContentEntity?,
    contentDto: SyncEntryContentDto?,
    entryIncomingWins: Boolean,
): String {
    val incomingType = contentDto?.contentType?.takeIf { it.isNotBlank() }
    val existingType = existingContent?.contentType?.takeIf { it.isNotBlank() }
    return if (existingContent == null || entryIncomingWins) {
        incomingType ?: existingType ?: "article"
    } else {
        existingType ?: incomingType ?: "article"
    }
}

@Suppress("LongParameterList")
private suspend fun mergeEntryStateRowInDao(
    txCtx: SyncTransactionContext,
    targetId: String,
    rec: SyncEntryRecordDto,
    stateDto: SyncEntryStateDto,
    mergedEntry: EntryEntity,
    entryHlc: String,
) {
    val dao = txCtx.dao
    val existingState = dao.getEntryStateById(targetId)
    val stateHlc =
        txCtx.resolveHlc(
            stateDto.hlc.ifBlank { entryHlc },
            stateDto.interactionUpdatedAt ?: rec.updatedAt,
        )
    val incProgress = clampFiniteProgress(stateDto.progress)
    val incomingInbox = normalizeInboxState(stateDto.inboxState, fallback = INBOX_STATE_UNREAD)
    val hlcCmp =
        if (existingState == null || existingState.hlc.isBlank()) {
            1
        } else {
            compareHlc(stateHlc, existingState.hlc)
        }
    if (existingState != null && hlcCmp < 0) return

    val fallbackCreatedAt = mergedEntry.createdAt.ifBlank { txCtx.nowIso }
    val nextState =
        if (existingState != null && hlcCmp == 0) {
            mergeEqualHlcEntryState(
                targetId = targetId,
                existingState = existingState,
                stateDto = stateDto,
                incomingInbox = incomingInbox,
                incProgress = incProgress,
                mergedUpdatedAt =
                    stateDto.interactionUpdatedAt ?: mergedEntry.updatedAt.ifBlank { txCtx.nowIso },
                fallbackCreatedAt = fallbackCreatedAt,
            )
        } else {
            buildIncomingEntryState(
                targetId = targetId,
                existingState = existingState,
                stateDto = stateDto,
                incomingInbox = incomingInbox,
                incProgress = incProgress,
                stateHlc = stateHlc,
                mergedUpdatedAt =
                    stateDto.interactionUpdatedAt ?: mergedEntry.updatedAt.ifBlank { txCtx.nowIso },
                fallbackCreatedAt = fallbackCreatedAt,
            )
        }
    dao.upsertEntryState(nextState)
}

@Suppress("LongParameterList")
private fun buildIncomingEntryState(
    targetId: String,
    existingState: EntryStateEntity?,
    stateDto: SyncEntryStateDto,
    incomingInbox: String,
    incProgress: Double,
    stateHlc: String,
    mergedUpdatedAt: String,
    fallbackCreatedAt: String,
): EntryStateEntity {
    val mergedInteraction =
        newerIsoTimestamp(stateDto.interactionUpdatedAt, existingState?.interactionUpdatedAt)
    val resolvedReadAt =
        resolveStateReadAt(
            inboxState = incomingInbox,
            primaryReadAt = stateDto.readAt?.takeIf { it.isNotBlank() },
            existingReadAt = existingState?.readAt,
            incomingReadAt = stateDto.readAt,
            interactionUpdatedAt = mergedInteraction,
            fallbackCreatedAt = fallbackCreatedAt,
        )
    return EntryStateEntity(
        entryId = targetId,
        inboxState = incomingInbox,
        readAt = resolvedReadAt,
        progress = incProgress,
        interactionUpdatedAt = mergedInteraction,
        updatedAt = mergedUpdatedAt,
        isCachedOffline = existingState?.isCachedOffline ?: false,
        hlc = maxHlc(stateHlc, existingState?.hlc),
        isLocalDirty = false,
    )
}

@Suppress("LongParameterList")
private fun mergeEqualHlcEntryState(
    targetId: String,
    existingState: EntryStateEntity,
    stateDto: SyncEntryStateDto,
    incomingInbox: String,
    incProgress: Double,
    mergedUpdatedAt: String,
    fallbackCreatedAt: String,
): EntryStateEntity {
    val existingInbox = normalizeInboxState(existingState.inboxState, fallback = INBOX_STATE_NONE)
    val mergedInbox = joinInboxState(existingInbox, incomingInbox)
    val mergedProgress = maxOf(clampFiniteProgress(existingState.progress), incProgress)
    val mergedRawReadAt = newerIsoTimestamp(existingState.readAt, stateDto.readAt)
    val mergedInteraction =
        newerIsoTimestamp(existingState.interactionUpdatedAt, stateDto.interactionUpdatedAt)
    val resolvedReadAt =
        resolveStateReadAt(
            inboxState = mergedInbox,
            primaryReadAt = mergedRawReadAt,
            existingReadAt = existingState.readAt,
            incomingReadAt = stateDto.readAt,
            interactionUpdatedAt = mergedInteraction,
            fallbackCreatedAt = fallbackCreatedAt,
        )
    val incomingEffectiveReadAt =
        resolveStateReadAt(
            inboxState = incomingInbox,
            primaryReadAt = stateDto.readAt?.takeIf { it.isNotBlank() },
            existingReadAt = null,
            incomingReadAt = stateDto.readAt,
            interactionUpdatedAt = stateDto.interactionUpdatedAt,
            fallbackCreatedAt = fallbackCreatedAt,
        )
    val mergedMatchesIncoming =
        mergedInbox == incomingInbox &&
            mergedProgress == incProgress &&
            sameOptionalTimestamp(resolvedReadAt, incomingEffectiveReadAt)
    return EntryStateEntity(
        entryId = targetId,
        inboxState = mergedInbox,
        readAt = resolvedReadAt,
        progress = mergedProgress,
        interactionUpdatedAt = mergedInteraction,
        updatedAt = mergedUpdatedAt,
        isCachedOffline = existingState.isCachedOffline,
        hlc = existingState.hlc,
        isLocalDirty = !mergedMatchesIncoming,
    )
}

internal fun clampFiniteProgress(raw: Double): Double =
    if (raw.isFinite()) raw.coerceIn(0.0, 1.0) else 0.0

internal fun normalizeInboxState(raw: String?, fallback: String): String {
    val clean = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
    return when (clean) {
        INBOX_STATE_DISMISSED -> INBOX_STATE_DISMISSED
        INBOX_STATE_UNREAD -> INBOX_STATE_UNREAD
        INBOX_STATE_NONE -> INBOX_STATE_NONE
        else -> fallback
    }
}

internal fun joinInboxState(a: String, b: String): String =
    when {
        a == INBOX_STATE_DISMISSED || b == INBOX_STATE_DISMISSED -> INBOX_STATE_DISMISSED
        a == INBOX_STATE_UNREAD || b == INBOX_STATE_UNREAD -> INBOX_STATE_UNREAD
        else -> INBOX_STATE_NONE
    }

@Suppress("LongParameterList")
private fun resolveStateReadAt(
    inboxState: String,
    primaryReadAt: String?,
    existingReadAt: String?,
    incomingReadAt: String?,
    interactionUpdatedAt: String?,
    fallbackCreatedAt: String,
): String? =
    if (inboxState == INBOX_STATE_DISMISSED) {
        primaryReadAt?.takeIf { it.isNotBlank() }
            ?: existingReadAt?.takeIf { it.isNotBlank() }
            ?: incomingReadAt?.takeIf { it.isNotBlank() }
            ?: interactionUpdatedAt?.takeIf { it.isNotBlank() }
            ?: fallbackCreatedAt
    } else {
        primaryReadAt?.takeIf { it.isNotBlank() }
    }

@Suppress("LongParameterList")
private fun resolveSyncedContentDuration(
    contentType: String,
    wireDuration: String?,
    existingDuration: String?,
    summary: String?,
    contentText: String?,
    contentHtml: String?,
): String? =
    resolveArticleDuration(
        existingDuration = wireDuration ?: existingDuration,
        isArticle = ContentType.fromWireValue(contentType) == ContentType.ARTICLE,
        hasExtendedContent =
            summary.orEmpty().length > LIST_PREVIEW_SUMMARY_CHARS ||
                contentText.orEmpty().length > LIST_PREVIEW_TEXT_CHARS ||
                contentHtml.orEmpty().length > LIST_PREVIEW_HTML_CHARS,
        fallbackTextSource = contentText ?: contentHtml ?: summary.orEmpty(),
    )

@Suppress("LongParameterList")
private suspend fun mergeIncomingIdentifiersInDao(
    dao: RocheDao,
    targetId: String,
    mergedInto: String?,
    resolvedKind: EntryKind,
    rec: SyncEntryRecordDto,
    existingUrl: String?,
    editAuthority: EditMergeAuthority,
    idRemap: Map<String, String> = emptyMap(),
) {
    val identOwner = mergedInto?.takeIf { dao.getEntryById(it) != null } ?: targetId
    val cleanUrl = rec.url?.trim()?.takeIf { it.isNotEmpty() }
    val isPlainEntry = rec.feedSource == null && rec.collectionSpec == null
    if (editAuthority == EditMergeAuthority.INCOMING_EDIT && isPlainEntry) {
        clearEditedIdentifiersInDao(dao, identOwner, existingUrl, cleanUrl)
    }
    val rows =
        collectIncomingIdentRows(
            identOwner,
            resolvedKind,
            rec,
            cleanUrl,
            editAuthority,
            isPlainEntry,
            idRemap,
        )
    if (rows.isNotEmpty()) {
        dao.insertEntryIdentifiersIgnore(rows.distinctBy { it.scheme to it.value })
    }
}

private suspend fun clearEditedIdentifiersInDao(
    dao: RocheDao,
    identOwner: String,
    existingUrl: String?,
    cleanUrl: String?,
) {
    dao.deleteEntryIdentifiersByScheme(SCHEME_DOI, identOwner)
    dao.deleteEntryIdentifiersByScheme(SCHEME_ISBN, identOwner)
    dao.deleteEntryIdentifiersByScheme(SCHEME_ARXIV, identOwner)
    if (cleanUrl != existingUrl) {
        dao.deleteEntryIdentifiersByScheme("url", identOwner)
    }
}

@Suppress("LongParameterList")
private fun collectIncomingIdentRows(
    identOwner: String,
    resolvedKind: EntryKind,
    rec: SyncEntryRecordDto,
    cleanUrl: String?,
    editAuthority: EditMergeAuthority,
    isPlainEntry: Boolean,
    idRemap: Map<String, String>,
): List<EntryIdentifierEntity> = buildList {
    val protectEdited =
        editAuthority == EditMergeAuthority.EXISTING_EDIT ||
            editAuthority == EditMergeAuthority.EQUAL_EDIT
    for (ident in rec.identifiers) {
        toValidIncomingIdentRow(identOwner, resolvedKind, ident, protectEdited, idRemap)?.let(::add)
    }
    if (!protectEdited && isPlainEntry && cleanUrl != null) {
        appendUrlDerivedIdents(
            identOwner = identOwner,
            cleanUrl = cleanUrl,
            includeArxiv = editAuthority != EditMergeAuthority.INCOMING_EDIT,
            out = this,
        )
    }
}

private fun toValidIncomingIdentRow(
    identOwner: String,
    resolvedKind: EntryKind,
    ident: EntryIdentifierDto,
    protectEdited: Boolean,
    idRemap: Map<String, String>,
): EntryIdentifierEntity? {
    val scheme = normalizeIdentifierScheme(ident.scheme)
    val blocked =
        scheme.isEmpty() ||
            scheme in RESERVED_SYNC_IDENT_SCHEMES ||
            protectEdited && scheme in EDITABLE_IDENT_SCHEMES
    if (blocked) return null
    val normalized = normalizeIdentifierValue(resolvedKind, scheme, ident.value)
    val value =
        if (scheme == SCHEME_FEED_GUID) remapFeedGuidValue(normalized, idRemap) else normalized
    return value.takeIf { it.isNotEmpty() }?.let { EntryIdentifierEntity(scheme, it, identOwner) }
}

private fun appendUrlDerivedIdents(
    identOwner: String,
    cleanUrl: String,
    includeArxiv: Boolean,
    out: MutableList<EntryIdentifierEntity>,
) {
    canonicalizeSyncUrl(cleanUrl)
        .takeIf { it.isNotEmpty() }
        ?.let { out.add(EntryIdentifierEntity("url", it, identOwner)) }
    if (includeArxiv) {
        extractArxivIdentifier(cleanUrl)?.let {
            out.add(EntryIdentifierEntity(SCHEME_ARXIV, it, identOwner))
        }
    }
}

private val EDITABLE_IDENT_SCHEMES = setOf(SCHEME_DOI, SCHEME_ISBN, SCHEME_ARXIV, "url")

internal fun shouldIncomingWinHlc(
    incomingHlc: String,
    localHlc: String?,
    localDirty: Boolean,
): Boolean {
    if (localHlc.isNullOrBlank()) return true
    val cmp = compareHlc(incomingHlc, localHlc)
    return if (localDirty) cmp > 0 else cmp >= 0
}

internal fun isProtectedSpec(spec: CollectionSpecEntity): Boolean =
    spec.collectionId in PROTECTED_SYSTEM_COLLECTION_IDS ||
        CollectionRole.fromWireValue(spec.role) == CollectionRole.SYSTEM ||
        spec.isDynamic
