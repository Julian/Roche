package com.grayvines.roche.data

import com.grayvines.roche.core.ENTRY_KIND_PODCAST_EPISODE
import com.grayvines.roche.core.LocalMutationNotifier
import com.grayvines.roche.core.RocheDispatchers
import com.grayvines.roche.core.RocheLog
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ITEM
import com.grayvines.roche.core.clampNonFinishEpubProgress
import com.grayvines.roche.core.cleanSearchSnippetText
import com.grayvines.roche.core.deterministicTagId
import com.grayvines.roche.core.extractEpubPosition
import com.grayvines.roche.core.isLocalDocumentUrl
import com.grayvines.roche.core.isSyncableItemUrl
import com.grayvines.roche.core.isSyncableTombstone
import com.grayvines.roche.core.isUrlPlaceholderFeedTitle
import com.grayvines.roche.core.itemNaturalKey
import com.grayvines.roche.core.mergeDiscussionLinkLists
import com.grayvines.roche.core.normalizeTagName
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.core.writeEpubPositionIntoMetadata
import com.grayvines.roche.data.boards.findLiveBoardDiscussions
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.data.catalog.GlobalTierIndex
import com.grayvines.roche.data.catalog.deleteRecentAutoLogInDao
import com.grayvines.roche.data.catalog.logFeedItemConsumedInDao
import com.grayvines.roche.data.catalog.toDiaryEntryItem
import com.grayvines.roche.data.local.EntryFallbackFeedTitleRow
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.ItemStateRow
import com.grayvines.roche.data.local.ItemTagRow
import com.grayvines.roche.data.local.MAX_FTS_QUERY_TOKENS
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.SearchSnippetRow
import com.grayvines.roche.data.local.TagRow
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.local.WorkspaceTermMatchSpec
import com.grayvines.roche.data.local.buildDiaryWorkspaceSearchRawQuery
import com.grayvines.roche.data.local.buildFtsClauseForRawToken
import com.grayvines.roche.data.local.buildInboxWorkspaceSearchRawQuery
import com.grayvines.roche.data.local.buildScopedDiaryFtsClauseForRawToken
import com.grayvines.roche.data.local.buildSqlContainsPattern
import com.grayvines.roche.data.local.deleteItemPreservingHistory
import com.grayvines.roche.data.local.extractFtsTokenQueries
import com.grayvines.roche.data.local.getLiveLinkedComponentSiblingIds
import com.grayvines.roche.data.local.hasOmittedUrlIdentityIdentifiers
import com.grayvines.roche.data.local.insertItemTag
import com.grayvines.roche.data.local.listSatisfyingRebroadcastIds
import com.grayvines.roche.data.local.removeItemTag
import com.grayvines.roche.data.local.setItemFavorite
import com.grayvines.roche.data.local.setItemReadAt
import com.grayvines.roche.data.local.setItemReadProgress
import com.grayvines.roche.data.local.setItemStatusAndReadAt
import com.grayvines.roche.data.local.updateEpubReadingPositionInTx
import com.grayvines.roche.data.local.upsertTag
import com.grayvines.roche.media.OfflineCacheManager
import com.grayvines.roche.media.OfflineCacheResult
import com.grayvines.roche.media.OfflineDownloadProgress
import com.grayvines.roche.media.resolveCachedAudioFile
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.model.isPlayablePodcastMedia
import com.grayvines.roche.playback.cast.CastAudioSourceResolver
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.roche_core.EpubReadingPosition

class InboxRepository
internal constructor(
    private val catalog: CatalogStore,
    private val offlineCacheManager: OfflineCacheManager,
    private val localPeerIdProvider: suspend () -> String,
    private val mutationNotifier: LocalMutationNotifier,
    private val cacheDir: File? = null,
    private val backgroundScope: CoroutineScope? = null,
    private val dispatchers: RocheDispatchers = RocheDispatchers.Default,
) {
    private val database: RocheDatabase = catalog.database
    private val dao = database.dao()

    val inFlightOfflineEntryIds: StateFlow<Set<String>> = offlineCacheManager.inFlightEntryIds

    val offlineDownloadProgressByEntryId: StateFlow<Map<String, OfflineDownloadProgress>> =
        offlineCacheManager.downloadProgressByEntryId

    internal fun isOfflineDownloadInFlight(itemId: String): Boolean =
        offlineCacheManager.isInFlight(itemId)

    internal suspend fun loadInboxEntry(entryId: String): InboxEntry? =
        withContext(dispatchers.default) {
            val cleanId = entryId.trim()
            val row = if (cleanId.isEmpty()) null else dao.getItemById(cleanId)
            row?.let { found ->
                val entry = toInboxEntry(found, dao.getTagNamesForItem(found.id))
                val liveDiscussions = findLiveBoardDiscussions(dao, found.id, found.url)
                if (liveDiscussions.isEmpty()) {
                    entry
                } else {
                    entry.copy(
                        discussions = mergeDiscussionLinkLists(liveDiscussions, entry.discussions)
                    )
                }
            }
        }

    internal suspend fun loadInboxEntriesByIds(entryIds: List<String>): List<InboxEntry> =
        withContext(dispatchers.default) {
            val uniqueIds = entryIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            val rows =
                if (uniqueIds.isEmpty()) {
                    emptyList()
                } else {
                    uniqueIds.chunked(INBOX_ID_LOOKUP_CHUNK_SIZE).flatMap {
                        dao.getPreviewItemsByIds(it)
                    }
                }
            if (rows.isEmpty()) {
                emptyList()
            } else {
                val tagNamesByItemId =
                    rows
                        .map { it.id }
                        .distinct()
                        .chunked(INBOX_ID_LOOKUP_CHUNK_SIZE)
                        .flatMap { dao.getTagNamesForItems(it) }
                        .groupBy({ it.itemId }, { it.name })
                rows.map { row -> toInboxEntry(row, tagNamesByItemId[row.id].orEmpty()) }
            }
        }

    internal suspend fun isLiveReaderEntry(entryId: String): Boolean =
        withContext(dispatchers.default) {
            val cleanId = entryId.trim()
            cleanId.isNotEmpty() && dao.isLiveInboxEntry(cleanId)
        }

    internal suspend fun loadLiveEntryIdsIn(entryIds: Collection<String>): Set<String> =
        withContext(dispatchers.default) {
            val clean = entryIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            if (clean.isEmpty()) {
                emptySet()
            } else {
                clean.chunked(INBOX_ID_LOOKUP_CHUNK_SIZE).flatMapTo(HashSet()) {
                    dao.getLiveInboxEntryIdsIn(it)
                }
            }
        }

    internal suspend fun loadFeedTitlesByEntryIds(
        entryIds: Collection<String>
    ): Map<String, String> =
        withContext(dispatchers.default) { loadFeedTitlesByEntryIdsInDao(dao, entryIds) }

    internal suspend fun loadLiveEntryIdsForFeed(feedId: String): List<String> =
        withContext(dispatchers.default) { dao.getLiveEntryIdsForFeed(feedId) }

    internal suspend fun loadOfflineCachedEntries(): List<InboxEntry> =
        withContext(dispatchers.default) {
            hydratePreviewEntriesByIds(dao, dao.getOfflineCachedEntryIds())
        }

    internal suspend fun findMatchingUnreadIds(
        filter: com.grayvines.roche.model.InboxFilter,
        formatFilter: com.grayvines.roche.model.InboxFormatFilter,
        selectedFeedId: String?,
        selectedTag: String?,
        searchQuery: String,
        optimisticFavorites: Map<String, Boolean>,
        olderThanDays: Int? = null,
        cutoffIso: String? = null,
    ): List<String> =
        withContext(dispatchers.default) {
            findMatchingUnreadIdsInDao(
                dao = dao,
                filter = filter,
                formatFilter = formatFilter,
                selectedFeedId = selectedFeedId,
                selectedTag = selectedTag,
                searchQuery = searchQuery,
                optimisticFavorites = optimisticFavorites,
                olderThanDays = olderThanDays,
                cutoffIso = cutoffIso,
            )
        }

    internal suspend fun searchWorkspace(
        rawQuery: String,
        catalogLimit: Int = DEFAULT_CATALOG_WORKSPACE_SEARCH_LIMIT,
        includeFeeds: Boolean = true,
    ): WorkspaceSearchResult =
        withContext(dispatchers.default) {
            executeWorkspaceSearchInDao(dao, catalog, rawQuery, catalogLimit, includeFeeds)
        }

    internal suspend fun setArchiveStateWithSnapshot(
        itemId: String,
        archived: Boolean,
    ): ArchiveStateSnapshot? =
        withContext(dispatchers.default) {
            val nodeId = localPeerIdProvider()
            val deferCacheEviction = backgroundScope != null
            var deferredEpoch: Long? = null
            val (snapshot, evictAudioCache) =
                database.inWriteTx {
                    archiveWithSnapshotInTx(
                            dao = dao,
                            itemId = itemId,
                            archived = archived,
                            nodeId = nodeId,
                            clearCachedAudioFlag = deferCacheEviction,
                            isAudioDownloadInFlight = offlineCacheManager.isInFlight(itemId),
                        )
                        .also { (snap, shouldEvict) ->
                            if (snap != null && deferCacheEviction && shouldEvict) {
                                deferredEpoch = offlineCacheManager.prepareDeferredEviction(itemId)
                            }
                        }
                }
            snapshot?.also {
                if (!deferCacheEviction && evictAudioCache) {
                    offlineCacheManager.setOfflineCacheState(itemId = itemId, enabled = false)
                }
                mutationNotifier.notifyLocalMutation()
                deferredEpoch?.let { epoch ->
                    launchDeferredFileEviction(
                        scope = checkNotNull(backgroundScope),
                        dispatcher = dispatchers.io,
                        offlineCacheManager = offlineCacheManager,
                        evictions = listOf(itemId to epoch),
                    )
                }
            }
        }

    internal suspend fun restoreStatus(
        itemId: String,
        status: ItemStatus,
        readAt: String? = null,
        wasFinished: Boolean = false,
        previousProgress: Double = 0.0,
    ): Boolean =
        withContext(dispatchers.default) {
            val nodeId = localPeerIdProvider()
            val updated = database.inWriteTx {
                restoreStatusInTx(
                    dao = dao,
                    itemId = itemId,
                    status = status,
                    readAt = readAt,
                    wasFinished = wasFinished,
                    previousProgress = previousProgress,
                    nodeId = nodeId,
                )
            }
            if (updated) {
                mutationNotifier.notifyLocalMutation()
            }
            updated
        }

    internal suspend fun restoreArchiveSnapshots(snapshots: List<ArchiveStateSnapshot>): Int =
        withContext(dispatchers.default) {
            if (snapshots.isEmpty()) {
                0
            } else {
                val nodeId = localPeerIdProvider()
                val restoredCount = database.inWriteTx {
                    restoreBatchSnapshotsInTx(dao = dao, snapshots = snapshots, nodeId = nodeId)
                }
                if (restoredCount > 0) {
                    mutationNotifier.notifyLocalMutation()
                }
                restoredCount
            }
        }

    suspend fun setReadState(itemId: String, isRead: Boolean) =
        withContext(dispatchers.default) {
            val nodeId = localPeerIdProvider()
            val updated = database.inWriteTx {
                val current = dao.getItemStateById(itemId)
                val currentlyRead = current != null && !current.readAt.isNullOrBlank()
                if (current == null || currentlyRead == isRead) {
                    false
                } else {
                    val nextReadAt = if (isRead) nowUtcIso() else null
                    dao.setItemReadAt(itemId, nextReadAt, nodeId)
                    clearDirtyStateIfLocalOnlyInTx(dao, itemId)
                    true
                }
            }
            if (updated) {
                mutationNotifier.notifyLocalMutation()
            }
        }

    suspend fun toggleStar(itemId: String, targetFavorite: Boolean? = null): Boolean =
        withContext(dispatchers.default) {
            val nodeId = localPeerIdProvider()
            val (updated, changed) =
                database.inWriteTx {
                    val current = dao.getItemStateById(itemId)
                    if (current == null) {
                        false to false
                    } else {
                        val nextFavorite = targetFavorite ?: !current.isFavorite
                        val didChange = current.isFavorite != nextFavorite
                        if (didChange) {
                            dao.setItemFavorite(itemId, nextFavorite, nodeId)
                            clearDirtyStateIfLocalOnlyInTx(dao, itemId)
                        }
                        nextFavorite to didChange
                    }
                }
            if (changed) {
                mutationNotifier.notifyLocalMutation()
            }
            updated
        }

    suspend fun toggleOfflineCache(itemId: String): Boolean =
        toggleOfflineCacheDetailed(itemId).isCached

    internal suspend fun toggleOfflineCacheDetailed(itemId: String): OfflineCacheResult =
        withContext(dispatchers.default) {
            val current = dao.getItemStateById(itemId)
            if (current == null) {
                OfflineCacheResult(isCached = false)
            } else {
                val targetEnabled = !current.isCachedOffline
                val result =
                    offlineCacheManager.setOfflineCacheStateDetailed(
                        itemId = itemId,
                        enabled = targetEnabled,
                    )
                if (result.isCached != current.isCachedOffline) {
                    mutationNotifier.notifyLocalMutation()
                }
                result
            }
        }

    suspend fun cacheEntryOffline(itemId: String): Boolean =
        cacheEntryOfflineDetailed(itemId).isCached

    internal suspend fun cacheEntryOfflineDetailed(itemId: String): OfflineCacheResult =
        withContext(dispatchers.default) {
            offlineCacheManager
                .setOfflineCacheStateDetailed(itemId = itemId, enabled = true)
                .also { result ->
                    if (result.isCached) {
                        mutationNotifier.notifyLocalMutation()
                    }
                }
        }

    suspend fun cancelOfflineDownload(itemId: String): Boolean =
        withContext(dispatchers.default) {
            offlineCacheManager.cancelInFlightDownload(itemId).also { cancelled ->
                if (cancelled) {
                    mutationNotifier.notifyLocalMutation()
                }
            }
        }

    suspend fun removeOfflineCache(itemId: String): Boolean =
        withContext(dispatchers.default) {
            offlineCacheManager.setOfflineCacheState(itemId = itemId, enabled = false).also {
                mutationNotifier.notifyLocalMutation()
            }
        }

    internal suspend fun cachedItemBytesByEntryId(): Map<String, Long> =
        withContext(dispatchers.default) { offlineCacheManager.cachedBytesByEntryId() }

    internal suspend fun hydrateItemContentIfNeeded(
        itemId: String,
        onLocalLoaded: (ReaderItemContent) -> Unit = {},
    ): ReaderItemContent? =
        withContext(dispatchers.default) {
            val localBefore = dao.getItemById(itemId)
            localBefore?.let { local ->
                onLocalLoaded(
                    ReaderItemContent(
                        itemId = local.id,
                        contentHtml = local.contentHtml,
                        contentText = local.contentText,
                        summary = local.summary,
                    )
                )
            }
            offlineCacheManager.hydrateItemForReader(itemId)
            dao.getItemById(itemId)?.let { entity ->
                ReaderItemContent(
                    itemId = entity.id,
                    contentHtml = entity.contentHtml,
                    contentText = entity.contentText,
                    summary = entity.summary,
                )
            }
        }

    internal suspend fun hydratePodcastChaptersIfNeeded(itemId: String): Boolean =
        withContext(dispatchers.io) { offlineCacheManager.hydratePodcastChaptersIfNeeded(itemId) }

    internal suspend fun fetchFullArticleContent(
        itemId: String,
        shouldUndoAutoFinish: () -> Boolean = { false },
    ): Result<Pair<ReaderItemContent, Boolean>> =
        withContext(dispatchers.default) {
            runSuspendCatching {
                val nodeId = localPeerIdProvider()
                var didUndoAutoFinish = false
                val updated =
                    try {
                        offlineCacheManager.fetchFullArticleForReader(
                            itemId = itemId,
                            nodeId = nodeId,
                            afterPersistInTx = { txDao, persisted ->
                                didUndoAutoFinish =
                                    resetTeaserProgressInTx(
                                        dao = txDao,
                                        itemId = persisted.id,
                                        undoAutoFinish = shouldUndoAutoFinish(),
                                        nodeId = nodeId,
                                    )
                            },
                        )
                    } finally {
                        mutationNotifier.notifyLocalMutation()
                    } ?: error("Could not extract readable article content from the original page")
                ReaderItemContent(
                    itemId = updated.id,
                    contentHtml = updated.contentHtml,
                    contentText = updated.contentText,
                    summary = updated.summary,
                ) to didUndoAutoFinish
            }
        }

    internal suspend fun archiveBatchWithOutcome(
        entryIds: List<String>,
        feedId: String? = null,
        allUnread: Boolean = false,
        olderThanDays: Int? = null,
        cutoffIso: String? = null,
        expectedMaxCount: Int? = null,
    ): BatchDismissOutcome =
        withContext(dispatchers.default) {
            val nodeId = localPeerIdProvider()
            val deferCacheEviction = backgroundScope != null
            val audioIdsToEvict = ArrayList<String>()
            var deferredEvictions: List<Pair<String, Long>> = emptyList()
            val outcome = database.inWriteTx {
                executeBatchDismissInTx(
                        dao = dao,
                        entryIds = entryIds,
                        feedId = feedId,
                        allUnread = allUnread,
                        olderThanDays = olderThanDays,
                        cutoffIso = cutoffIso,
                        expectedMaxCount = expectedMaxCount,
                        audioIdsToEvict = audioIdsToEvict,
                        nodeId = nodeId,
                        clearCachedAudioFlags = deferCacheEviction,
                        isAudioDownloadInFlight = offlineCacheManager::isInFlight,
                    )
                    .also { batchOutcome ->
                        if (batchOutcome.snapshots.isNotEmpty() && deferCacheEviction) {
                            deferredEvictions = audioIdsToEvict.map { id ->
                                id to offlineCacheManager.prepareDeferredEviction(id)
                            }
                        }
                    }
            }
            if (outcome.snapshots.isNotEmpty()) {
                finalizeBatchDismissEvictions(
                    deferCacheEviction = deferCacheEviction,
                    audioIdsToEvict = audioIdsToEvict,
                    deferredEvictions = deferredEvictions,
                )
            }
            outcome
        }

    private suspend fun finalizeBatchDismissEvictions(
        deferCacheEviction: Boolean,
        audioIdsToEvict: List<String>,
        deferredEvictions: List<Pair<String, Long>>,
    ) {
        if (!deferCacheEviction) {
            for (audioItemId in audioIdsToEvict) {
                offlineCacheManager.setOfflineCacheState(itemId = audioItemId, enabled = false)
            }
        }
        mutationNotifier.notifyLocalMutation()
        if (deferredEvictions.isNotEmpty()) {
            launchDeferredFileEviction(
                scope = checkNotNull(backgroundScope),
                dispatcher = dispatchers.io,
                offlineCacheManager = offlineCacheManager,
                evictions = deferredEvictions,
            )
        }
    }

    fun resolveAudioPlaybackSource(entry: InboxEntry): String =
        resolveCachedAudioFile(cacheDir = cacheDir, itemId = entry.id)?.absolutePath
            ?: entry.audioUrl?.takeIf { it.isNotBlank() }
            ?: entry.videoUrl?.takeIf { entry.isPodcastEpisode && it.isNotBlank() }
            ?: entry.url

    internal fun resolveRemoteAudioUrl(entry: InboxEntry): String? =
        CastAudioSourceResolver.resolveEntryPublicAudioUrl(entry)

    internal suspend fun updateReadProgress(
        itemId: String,
        progress: Double,
        recordPlayedTimestamp: Boolean = false,
        syncRemote: Boolean = true,
        fromAudioPlayback: Boolean? = null,
    ): Boolean =
        withContext(dispatchers.default) {
            updateReadProgressCore(
                catalog = catalog,
                localPeerIdProvider = localPeerIdProvider,
                mutationNotifier = mutationNotifier,
                itemId = itemId,
                progress = progress,
                recordPlayedTimestamp = recordPlayedTimestamp,
                syncRemote = syncRemote,
                fromAudioPlayback = fromAudioPlayback,
            )
        }

    suspend fun updateEpubProgress(
        entryId: String,
        overallProgress: Double,
        epubPosition: EpubReadingPosition,
        markFinished: Boolean = false,
    ) =
        withContext(dispatchers.default) {
            updateEpubProgressCore(
                catalog = catalog,
                localPeerIdProvider = localPeerIdProvider,
                mutationNotifier = mutationNotifier,
                entryId = entryId,
                overallProgress = overallProgress,
                epubPosition = epubPosition,
                markFinished = markFinished,
            )
        }

    internal suspend fun recordEpisodePlaybackStarted(itemId: String) =
        withContext(dispatchers.default) {
            val nodeId = localPeerIdProvider()
            val updated = database.inWriteTx {
                if (dao.getItemStateById(itemId) == null) {
                    false
                } else {
                    dao.setItemReadAt(itemId, nowUtcIso(), nodeId)
                    clearDirtyStateIfLocalOnlyInTx(dao, itemId)
                    true
                }
            }
            if (updated) {
                mutationNotifier.notifyLocalMutation()
            }
        }

    internal suspend fun toggleTagOnItem(itemId: String, tagName: String) =
        withContext(dispatchers.default) {
            val normalized = normalizeTagName(tagName)
            if (normalized.isNotBlank()) {
                val nodeId = localPeerIdProvider()
                val updated = database.inWriteTx {
                    toggleTagOnItemInTx(dao, itemId, normalized, nodeId)
                }
                if (updated) {
                    mutationNotifier.notifyLocalMutation()
                }
            }
        }

    suspend fun deleteItem(itemId: String): Result<String> =
        withContext(dispatchers.default) {
            runSuspendCatching {
                val nodeId = localPeerIdProvider()
                val bgScope = backgroundScope
                var deferredEpoch: Long? = null
                val (title, contentRemoved) =
                    database.inWriteTx {
                        deleteItemWithTombstonesInTx(dao, itemId, nodeId).also { (_, removed) ->
                            if (bgScope != null && removed) {
                                deferredEpoch = offlineCacheManager.prepareDeferredEviction(itemId)
                            }
                        }
                    }
                evictDeletedContentAndNotify(
                    offlineCacheManager = offlineCacheManager,
                    mutationNotifier = mutationNotifier,
                    dispatchers = dispatchers,
                    itemId = itemId,
                    contentRemoved = contentRemoved,
                    bgScope = bgScope,
                    deferredEpoch = deferredEpoch,
                )
                title
            }
        }

    internal suspend fun markFeedItemFinished(itemId: String): String? =
        withContext(dispatchers.default) {
            catalog.ensureSystemSeeded()
            val nodeId = localPeerIdProvider()
            val deferCacheEviction = backgroundScope != null
            var deferredEpoch: Long? = null
            val (result, evictAudioCache) =
                database.inWriteTx {
                    markFeedItemFinishedInTx(
                            dao = dao,
                            catalog = catalog,
                            itemId = itemId,
                            nodeId = nodeId,
                            clearCachedAudioFlag = deferCacheEviction,
                            isAudioDownloadInFlight = offlineCacheManager.isInFlight(itemId),
                        )
                        .also { (res, shouldEvict) ->
                            if (res != null && deferCacheEviction && shouldEvict) {
                                deferredEpoch = offlineCacheManager.prepareDeferredEviction(itemId)
                            }
                        }
                }
            result?.also {
                if (!deferCacheEviction && evictAudioCache) {
                    offlineCacheManager.setOfflineCacheState(itemId = itemId, enabled = false)
                }
                mutationNotifier.notifyLocalMutation()
                deferredEpoch?.let { epoch ->
                    launchDeferredFileEviction(
                        scope = checkNotNull(backgroundScope),
                        dispatcher = dispatchers.io,
                        offlineCacheManager = offlineCacheManager,
                        evictions = listOf(itemId to epoch),
                    )
                }
            }
        }

    internal suspend fun unfinishFeedItem(itemId: String): Boolean =
        withContext(dispatchers.default) {
            val nodeId = localPeerIdProvider()
            val updated = database.inWriteTx {
                if (dao.getItemStateById(itemId) == null) {
                    false
                } else {
                    val nowIso = nowUtcIso()
                    val (deletedLogs, clearedSiblings) =
                        clearGroupConsumedLogsInTx(dao, itemId, nowIso, nodeId)
                    guardInheritedRebroadcastFinishedInTx(dao, itemId, deletedLogs, clearedSiblings)
                    dao.setItemStatusAndReadAt(itemId, ItemStatus.UNREAD.wireValue, null, nodeId)
                    dao.setItemReadProgress(itemId, MIN_READ_PROGRESS, null, nodeId)
                    resetEpubPositionOnUnfinishInTx(dao, itemId, nowIso, nodeId)
                    restoreDismissedLinkedSiblingsInTx(dao, itemId, clearedSiblings, nowIso, nodeId)
                    clearDirtyStateIfLocalOnlyInTx(dao, itemId)
                    true
                }
            }
            if (updated) {
                mutationNotifier.notifyLocalMutation()
            }
            updated
        }

    internal suspend fun prepareFeedItemForRank(itemId: String): Pair<String, EntryKind>? =
        withContext(dispatchers.default) {
            dao.getItemById(itemId)?.let {
                val resolvedId = catalog.followMergedId(itemId) ?: itemId
                val kind =
                    dao.getEntryById(resolvedId)?.let { entry ->
                        EntryKind.fromWireValue(entry.kind)
                    } ?: EntryKind.ARTICLE
                resolvedId to kind
            }
        }
}

internal suspend fun evictDeletedContentAndNotify(
    offlineCacheManager: OfflineCacheManager,
    mutationNotifier: LocalMutationNotifier,
    dispatchers: RocheDispatchers,
    itemId: String,
    contentRemoved: Boolean,
    bgScope: CoroutineScope?,
    deferredEpoch: Long?,
) {
    if (bgScope == null) {
        if (contentRemoved) {
            offlineCacheManager.evictCachedItemFiles(itemId)
        }
        mutationNotifier.notifyLocalMutation()
        return
    }
    mutationNotifier.notifyLocalMutation()
    if (deferredEpoch != null) {
        launchDeferredFileEviction(
            scope = bgScope,
            dispatcher = dispatchers.io,
            offlineCacheManager = offlineCacheManager,
            evictions = listOf(itemId to deferredEpoch),
        )
    }
}

internal suspend fun updateReadProgressCore(
    catalog: CatalogStore,
    localPeerIdProvider: suspend () -> String,
    mutationNotifier: LocalMutationNotifier,
    itemId: String,
    progress: Double,
    recordPlayedTimestamp: Boolean,
    syncRemote: Boolean,
    fromAudioPlayback: Boolean?,
): Boolean {
    if (!progress.isFinite()) return false
    val clamped = progress.coerceIn(MIN_READ_PROGRESS, MAX_READ_PROGRESS)
    if (clamped >= AUTO_FINISH_PROGRESS_THRESHOLD) {
        catalog.ensureSystemSeeded()
    }
    val database = catalog.database
    val dao = database.dao()
    val nodeId = localPeerIdProvider()
    val (updated, didAutoFinishLog) =
        database.inWriteTx {
            updateReadProgressInTx(
                dao = dao,
                catalog = catalog,
                itemId = itemId,
                clampedProgress = clamped,
                recordPlayedTimestamp = recordPlayedTimestamp,
                fromAudioPlayback = fromAudioPlayback,
                nodeId = nodeId,
            )
        }
    if (updated && (syncRemote || didAutoFinishLog)) {
        mutationNotifier.notifyLocalMutation()
    }
    return didAutoFinishLog
}

internal suspend fun updateEpubProgressCore(
    catalog: CatalogStore,
    localPeerIdProvider: suspend () -> String,
    mutationNotifier: LocalMutationNotifier,
    entryId: String,
    overallProgress: Double,
    epubPosition: EpubReadingPosition,
    markFinished: Boolean,
) {
    val targetProgress =
        if (markFinished) MAX_READ_PROGRESS else clampNonFinishEpubProgress(overallProgress)
    if (markFinished) {
        catalog.ensureSystemSeeded()
    }
    val database = catalog.database
    val dao = database.dao()
    val nodeId = localPeerIdProvider()
    val updated = database.inWriteTx {
        updateEpubProgressInTx(
            dao = dao,
            catalog = catalog,
            entryId = entryId,
            targetProgress = targetProgress,
            epubPosition = epubPosition,
            markFinished = markFinished,
            nodeId = nodeId,
        )
    }
    if (updated) {
        mutationNotifier.notifyLocalMutation()
    }
}

internal suspend fun updateEpubProgressInTx(
    dao: RocheDao,
    catalog: CatalogStore,
    entryId: String,
    targetProgress: Double,
    epubPosition: EpubReadingPosition,
    markFinished: Boolean,
    nodeId: String,
): Boolean {
    val updated =
        dao.updateEpubReadingPositionInTx(
            entryId = entryId,
            overallProgress = targetProgress,
            epubPosition = epubPosition,
            markFinished = markFinished,
            nodeId = nodeId,
        )
    if (!updated) return false
    if (markFinished) {
        maybeAutoFinishInTx(
            dao = dao,
            catalog = catalog,
            itemId = entryId,
            progress = targetProgress,
            fromAudioPlayback = false,
            nodeId = nodeId,
        )
    }
    clearDirtyStateIfLocalOnlyInTx(dao, entryId)
    return true
}

internal suspend fun updateReadProgressInTx(
    dao: RocheDao,
    catalog: CatalogStore,
    itemId: String,
    clampedProgress: Double,
    recordPlayedTimestamp: Boolean,
    fromAudioPlayback: Boolean?,
    nodeId: String,
): Pair<Boolean, Boolean> {
    if (dao.getItemStateById(itemId) == null) return false to false
    val explicitReadAt = if (recordPlayedTimestamp) nowUtcIso() else null
    dao.setItemReadProgress(itemId, clampedProgress, explicitReadAt, nodeId)
    val autoLogged =
        maybeAutoFinishInTx(
            dao = dao,
            catalog = catalog,
            itemId = itemId,
            progress = clampedProgress,
            fromAudioPlayback = fromAudioPlayback,
            nodeId = nodeId,
        )
    clearDirtyStateIfLocalOnlyInTx(dao, itemId)
    return true to autoLogged
}

internal suspend fun toggleTagOnItemInTx(
    dao: RocheDao,
    itemId: String,
    normalizedTag: String,
    nodeId: String,
): Boolean {
    if (dao.getItemStateById(itemId) == null) return false
    val isSyncable = dao.getEntryById(itemId)?.url?.let(::isLocalDocumentUrl) != true
    val existingTag =
        dao.getTagByName(normalizedTag)
            ?: TagRow(id = deterministicTagId(normalizedTag), name = normalizedTag).also {
                dao.upsertTag(it, markDirty = true, nodeId = nodeId)
            }
    val alreadyAssigned = dao.hasCollectionMembership(existingTag.id, itemId) > 0
    if (alreadyAssigned) {
        dao.removeItemTag(
            itemId = itemId,
            tagId = existingTag.id,
            markDirty = isSyncable,
            nodeId = nodeId,
        )
    } else {
        dao.insertItemTag(
            ItemTagRow(itemId = itemId, tagId = existingTag.id),
            markDirty = isSyncable,
            nodeId = nodeId,
        )
    }
    return true
}

internal suspend fun deleteItemWithTombstonesInTx(
    dao: RocheDao,
    itemId: String,
    nodeId: String,
): Pair<String, Boolean> {
    val existing = dao.getItemById(itemId)
    val omitsUrlIdentity = existing != null && dao.hasOmittedUrlIdentityIdentifiers(itemId)
    if (existing != null && existing.url.isNotBlank() && !omitsUrlIdentity) {
        val feedUrl = existing.feedUrl ?: existing.feedId?.let { fid -> dao.getFeedById(fid)?.url }
        val natKey = itemNaturalKey(feedUrl, existing.url)
        val nowIso = nowUtcIso()
        val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
        dao.upsertTombstone(
            TombstoneEntity(
                entityType = TOMBSTONE_ENTITY_ITEM,
                naturalKey = natKey,
                deletedAt = nowIso,
                hlc = hlc,
                isLocalDirty = isSyncableTombstone(TOMBSTONE_ENTITY_ITEM, natKey),
            )
        )
    }
    dao.deleteItemPreservingHistory(
        itemId = itemId,
        recordTombstones = true,
        nodeId = nodeId,
    )
    if (omitsUrlIdentity && dao.getEntryById(itemId) == null) {
        val nowIso = nowUtcIso()
        val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
        dao.upsertTombstone(
            TombstoneEntity(
                entityType = TOMBSTONE_ENTITY_ENTRY,
                naturalKey = itemId,
                deletedAt = nowIso,
                hlc = hlc,
                isLocalDirty = isSyncableTombstone(TOMBSTONE_ENTITY_ENTRY, itemId),
            )
        )
    }
    val contentRemoved = dao.getEntryContentById(itemId) == null
    return (existing?.title ?: itemId) to contentRemoved
}

internal suspend fun markFeedItemFinishedInTx(
    dao: RocheDao,
    catalog: CatalogStore,
    itemId: String,
    nodeId: String,
    clearCachedAudioFlag: Boolean,
    isAudioDownloadInFlight: Boolean = false,
): Pair<String?, Boolean> {
    val state = dao.getItemStateById(itemId) ?: return null to false
    val nowIso = nowUtcIso()
    val finishTs = state.readAt?.takeIf { it.isNotBlank() } ?: nowIso
    dao.setItemStatusAndReadAt(itemId, ItemStatus.ARCHIVED.wireValue, finishTs, nodeId)
    val shouldEvict = (state.isCachedOffline || isAudioDownloadInFlight) && isAudioItemState(state)
    if (clearCachedAudioFlag && shouldEvict) {
        dao.updateItemCachedOffline(itemId, false)
    }
    clearDirtyStateIfLocalOnlyInTx(dao, itemId)
    val completedId =
        logGroupAwareCompletionInTx(
            dao = dao,
            catalog = catalog,
            itemId = itemId,
            nowIso = nowIso,
            nodeId = nodeId,
        )
    return completedId to shouldEvict
}

internal suspend fun archiveWithSnapshotInTx(
    dao: RocheDao,
    itemId: String,
    archived: Boolean,
    nodeId: String,
    clearCachedAudioFlag: Boolean,
    isAudioDownloadInFlight: Boolean = false,
): Pair<ArchiveStateSnapshot?, Boolean> {
    val current = dao.getItemStateById(itemId) ?: return null to false
    val nowIso = nowUtcIso()
    val (deletedLogs, clearedSiblings) = clearGroupConsumedLogsInTx(dao, itemId, nowIso, nodeId)
    guardInheritedRebroadcastFinishedInTx(dao, itemId, deletedLogs, clearedSiblings)
    val wasFinished = deletedLogs > 0
    val transition =
        buildArchiveTransition(
            current = current,
            archived = archived,
            wasFinished = wasFinished,
            isAudioDownloadInFlight = isAudioDownloadInFlight,
        )
    dao.setItemStatusAndReadAt(
        itemId,
        transition.newStatus.wireValue,
        transition.newReadAt,
        nodeId,
    )
    if (clearCachedAudioFlag && transition.shouldEvictAudio) {
        dao.updateItemCachedOffline(itemId, false)
    }
    if (wasFinished) {
        dao.setItemReadProgress(itemId, MIN_READ_PROGRESS, null, nodeId)
    }
    if (archived) {
        pruneSatisfiedRebroadcastQueuesInTx(dao, itemId, nowIso, nodeId)
    } else {
        restoreDismissedLinkedSiblingsInTx(dao, itemId, clearedSiblings, nowIso, nodeId)
    }
    clearDirtyStateIfLocalOnlyInTx(dao, itemId)
    return transition.snapshot to transition.shouldEvictAudio
}

private const val INHERITED_REBROADCAST_FINISHED_MSG =
    "Finished status is inherited from another linked rebroadcast edition; " +
        "open that edition or unlink this rebroadcast to change it."

internal suspend fun guardInheritedRebroadcastFinishedInTx(
    dao: RocheDao,
    itemId: String,
    deletedLogs: Int,
    clearedSiblings: Set<String>,
) {
    if (deletedLogs > 0 || clearedSiblings.isNotEmpty()) return
    val satisfyingIds = dao.listSatisfyingRebroadcastIds(itemId)
    if (satisfyingIds.any { dao.hasConsumedLogForEntry(it) }) {
        throw IllegalStateException(INHERITED_REBROADCAST_FINISHED_MSG)
    }
}

private suspend fun maybeAutoFinishInTx(
    dao: RocheDao,
    catalog: CatalogStore,
    itemId: String,
    progress: Double,
    fromAudioPlayback: Boolean?,
    nodeId: String,
): Boolean {
    if (progress < AUTO_FINISH_PROGRESS_THRESHOLD) return false
    val state = dao.getItemStateById(itemId) ?: return false
    if (!shouldAutoFinishState(state, fromAudioPlayback)) return false
    val nowIso = nowUtcIso()
    val finishTs = state.readAt?.takeIf { it.isNotBlank() } ?: nowIso
    dao.setItemStatusAndReadAt(itemId, ItemStatus.ARCHIVED.wireValue, finishTs, nodeId)
    return logGroupAwareCompletionInTx(
        dao = dao,
        catalog = catalog,
        itemId = itemId,
        nowIso = nowIso,
        nodeId = nodeId,
        skipIfDirectTerminalLog = true,
    ) != null
}

private const val INBOX_LOG_TAG = "InboxRepository"
internal const val DEFAULT_CATALOG_WORKSPACE_SEARCH_LIMIT = 24
internal const val BATCH_DISMISS_NEW_ITEMS_ARRIVED_MESSAGE =
    "New items arrived while confirming — please review and try again"
private const val INBOX_ID_LOOKUP_CHUNK_SIZE = 450
private const val INBOX_STATE_UNREAD = "unread"
private const val INBOX_STATE_DISMISSED = "dismissed"
private const val AUDIO_CONTENT_TYPE = "audio"
internal const val MIN_READ_PROGRESS = 0.0
private const val MAX_READ_PROGRESS = 1.0
private const val AUTO_FINISH_PROGRESS_THRESHOLD = 0.98

internal data class BatchDismissOutcome(
    val snapshots: List<ArchiveStateSnapshot> = emptyList(),
    val abortedNewItemsArrived: Boolean = false,
)

internal data class ArchiveTransition(
    val snapshot: ArchiveStateSnapshot,
    val newStatus: ItemStatus,
    val newReadAt: String?,
    val shouldEvictAudio: Boolean,
)

internal fun isAudioItemState(state: ItemStateRow): Boolean =
    isPlayablePodcastMedia(
        entryKind = state.entryKind,
        contentType = state.contentType,
        audioUrl = state.audioUrl,
        videoUrl = state.videoUrl,
    )

internal fun buildArchiveTransition(
    current: ItemStateRow,
    archived: Boolean,
    wasFinished: Boolean,
    isAudioDownloadInFlight: Boolean = false,
): ArchiveTransition {
    val snapshot =
        ArchiveStateSnapshot(
            itemId = current.id,
            previousStatus = ItemStatus.fromWireValue(current.status),
            previousReadAt = current.readAt,
            wasFinished = wasFinished,
            previousProgress = current.readProgress,
        )
    val newStatus = if (archived) ItemStatus.ARCHIVED else ItemStatus.UNREAD
    val isNonFeed = current.inboxState.equals("none", ignoreCase = true)
    val newReadAt =
        if (archived && isNonFeed) {
            current.readAt?.takeIf { it.isNotBlank() } ?: nowUtcIso()
        } else {
            null
        }
    return ArchiveTransition(
        snapshot = snapshot,
        newStatus = newStatus,
        newReadAt = newReadAt,
        shouldEvictAudio =
            archived &&
                (current.isCachedOffline || isAudioDownloadInFlight) &&
                isAudioItemState(current),
    )
}

internal suspend fun restoreStatusInTx(
    dao: RocheDao,
    itemId: String,
    status: ItemStatus,
    readAt: String?,
    wasFinished: Boolean,
    previousProgress: Double,
    nodeId: String,
): Boolean {
    val current = dao.getItemStateById(itemId) ?: return false
    val nowIso = nowUtcIso()
    val isNonFeed = current.inboxState.equals("none", ignoreCase = true)
    val targetReadAt =
        if (status == ItemStatus.ARCHIVED && (wasFinished || isNonFeed)) {
            readAt?.takeIf { it.isNotBlank() } ?: nowIso
        } else {
            readAt?.takeIf { it.isNotBlank() }
        }
    dao.setItemStatusAndReadAt(itemId, status.wireValue, targetReadAt, nodeId)
    if (wasFinished) {
        val groupAlreadyConsumed =
            dao.hasConsumedLogForEntry(itemId) ||
                dao.getLiveLinkedComponentSiblingIds(itemId).any {
                    dao.hasConsumedLogForEntry(it)
                } ||
                dao.listSatisfyingRebroadcastIds(itemId).any { dao.hasConsumedLogForEntry(it) }
        if (!groupAlreadyConsumed) {
            logFeedItemConsumedInDao(dao, itemId, nowIso, nodeId)
        }
        dao.setItemReadProgress(
            itemId,
            previousProgress.coerceIn(MIN_READ_PROGRESS, MAX_READ_PROGRESS),
            null,
            nodeId,
        )
    }
    clearDirtyStateIfLocalOnlyInTx(dao, itemId)
    return true
}

internal fun collectBatchDismissSnapshots(
    items: List<ItemStateRow>,
    audioIdsToEvict: MutableList<String>,
    isAudioDownloadInFlight: (String) -> Boolean = { false },
): List<ArchiveStateSnapshot> = items.map { item ->
    if ((item.isCachedOffline || isAudioDownloadInFlight(item.id)) && isAudioItemState(item)) {
        audioIdsToEvict.add(item.id)
    }
    ArchiveStateSnapshot(
        itemId = item.id,
        previousStatus = ItemStatus.fromWireValue(item.status),
        previousReadAt = item.readAt,
        wasFinished = item.isFinished,
        previousProgress = item.readProgress,
    )
}

internal suspend fun executeBatchDismissInTx(
    dao: RocheDao,
    entryIds: List<String>,
    feedId: String?,
    allUnread: Boolean,
    olderThanDays: Int?,
    cutoffIso: String?,
    expectedMaxCount: Int?,
    audioIdsToEvict: MutableList<String>,
    nodeId: String,
    clearCachedAudioFlags: Boolean = false,
    isAudioDownloadInFlight: (String) -> Boolean = { false },
): BatchDismissOutcome {
    val targetIds =
        resolveArchiveBatchTargetIds(
            dao = dao,
            entryIds = entryIds,
            feedId = feedId,
            allUnread = allUnread,
            olderThanDays = olderThanDays,
            cutoffIso = cutoffIso,
        )
    if (targetIds.isEmpty()) return BatchDismissOutcome()
    val unarchivedItems =
        targetIds.chunked(INBOX_ID_LOOKUP_CHUNK_SIZE).flatMap { chunk ->
            dao.getUnarchivedItemStatesByIds(chunk)
        }
    if (unarchivedItems.isEmpty()) return BatchDismissOutcome()
    if (expectedMaxCount != null && unarchivedItems.size > expectedMaxCount) {
        return BatchDismissOutcome(abortedNewItemsArrived = true)
    }
    val snapshots =
        collectBatchDismissSnapshots(unarchivedItems, audioIdsToEvict, isAudioDownloadInFlight)
    commitBatchDismissInDao(
        dao = dao,
        items = unarchivedItems,
        nowIso = nowUtcIso(),
        nodeId = nodeId,
        clearCachedAudioFlags = clearCachedAudioFlags,
    )
    return BatchDismissOutcome(snapshots = snapshots)
}

internal suspend fun commitBatchDismissInDao(
    dao: RocheDao,
    items: List<ItemStateRow>,
    nowIso: String,
    nodeId: String,
    clearCachedAudioFlags: Boolean = false,
) {
    if (items.isEmpty()) return
    val ids = items.map { it.id }
    val entriesById =
        ids.chunked(INBOX_ID_LOOKUP_CHUNK_SIZE)
            .flatMap { dao.getEntrySyncProjectionsByIds(it) }
            .associateBy { it.id }
    val existingStatesById =
        ids.chunked(INBOX_ID_LOOKUP_CHUNK_SIZE)
            .flatMap { dao.getEntryStatesByIds(it) }
            .associateBy { it.entryId }
    val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
    val updatedStates = items.mapNotNull { item ->
        val isSyncable = entriesById[item.id]?.let { isEntryUrlSyncable(it.url) } == true
        val clearOffline = clearCachedAudioFlags && item.isCachedOffline && isAudioItemState(item)
        existingStatesById[item.id]?.let { existing ->
            existing.copy(
                inboxState = INBOX_STATE_DISMISSED,
                readAt = null,
                isCachedOffline = if (clearOffline) false else existing.isCachedOffline,
                interactionUpdatedAt = nowIso,
                updatedAt = nowIso,
                hlc = hlc,
                isLocalDirty = isSyncable,
            )
        }
    }
    for (chunk in updatedStates.chunked(INBOX_ID_LOOKUP_CHUNK_SIZE)) {
        dao.updateEntryStates(chunk)
    }
}

internal fun launchDeferredFileEviction(
    scope: CoroutineScope,
    dispatcher: kotlinx.coroutines.CoroutineDispatcher,
    offlineCacheManager: OfflineCacheManager,
    evictions: List<Pair<String, Long>>,
) {
    scope.launch(dispatcher) {
        for ((itemId, expectedEpoch) in evictions) {
            runSuspendCatching {
                offlineCacheManager.evictFilesIfEpochUnchanged(itemId, expectedEpoch)
            }
                .onFailure { err ->
                    RocheLog.warn(
                        INBOX_LOG_TAG,
                        "Deferred offline file eviction failed for $itemId",
                        err,
                    )
                }
        }
    }
}

internal suspend fun restoreBatchSnapshotsInTx(
    dao: RocheDao,
    snapshots: List<ArchiveStateSnapshot>,
    nodeId: String,
): Int {
    if (snapshots.isEmpty()) return 0
    val (fallbackSnapshots, bulkSnapshots) =
        snapshots.partition { it.wasFinished || it.previousStatus != ItemStatus.UNREAD }
    var fallbackRestored = 0
    for (snapshot in fallbackSnapshots) {
        val restored =
            restoreStatusInTx(
                dao = dao,
                itemId = snapshot.itemId,
                status = snapshot.previousStatus,
                readAt = snapshot.previousReadAt,
                wasFinished = snapshot.wasFinished,
                previousProgress = snapshot.previousProgress,
                nodeId = nodeId,
            )
        if (restored) fallbackRestored++
    }
    return fallbackRestored + restoreUnreadBatchSnapshotsInTx(dao, bulkSnapshots, nodeId)
}

private data class DismissedLiveEntry(
    val id: String,
    val url: String?,
    val state: EntryStateEntity,
)

private suspend fun loadDismissedLiveEntriesInTx(
    dao: RocheDao,
    ids: List<String>,
): List<DismissedLiveEntry> {
    if (ids.isEmpty()) return emptyList()
    val entriesById =
        ids.chunked(INBOX_ID_LOOKUP_CHUNK_SIZE)
            .flatMap { dao.getEntrySyncProjectionsByIds(it) }
            .associateBy { it.id }
    val statesById =
        ids.chunked(INBOX_ID_LOOKUP_CHUNK_SIZE)
            .flatMap { dao.getEntryStatesByIds(it) }
            .associateBy { it.entryId }
    val finishedIds =
        ids.chunked(INBOX_ID_LOOKUP_CHUNK_SIZE).flatMapTo(HashSet()) {
            dao.getFinishedEntryIdsIn(it)
        }
    return ids.mapNotNull { id ->
        val entry = entriesById[id]
        val existing = statesById[id]
        val canRestore =
            entry != null &&
                entry.mergedIntoId.isNullOrBlank() &&
                existing != null &&
                existing.inboxState.equals(INBOX_STATE_DISMISSED, ignoreCase = true) &&
                id !in finishedIds
        if (canRestore) DismissedLiveEntry(id = id, url = entry.url, state = existing) else null
    }
}

private suspend fun restoreUnreadBatchSnapshotsInTx(
    dao: RocheDao,
    snapshots: List<ArchiveStateSnapshot>,
    nodeId: String,
): Int {
    if (snapshots.isEmpty()) return 0
    val uniqueById = snapshots.associateBy { it.itemId }
    val eligible = loadDismissedLiveEntriesInTx(dao, uniqueById.keys.toList())
    if (eligible.isEmpty()) return 0
    val nowIso = nowUtcIso()
    val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
    val primaryRestores = eligible.map { item ->
        val readAt = uniqueById[item.id]?.previousReadAt?.takeIf { it.isNotBlank() }
        item.state.copy(
            inboxState = INBOX_STATE_UNREAD,
            readAt = readAt,
            interactionUpdatedAt = nowIso,
            updatedAt = nowIso,
            hlc = hlc,
            isLocalDirty = isEntryUrlSyncable(item.url),
        )
    }
    val primaryIds = eligible.mapTo(HashSet(eligible.size)) { it.id }
    val siblingRestores = buildDismissedSiblingRestoresInTx(dao, primaryIds, nowIso, hlc)
    for (chunk in (primaryRestores + siblingRestores).chunked(INBOX_ID_LOOKUP_CHUNK_SIZE)) {
        dao.updateEntryStates(chunk)
    }
    return primaryRestores.size
}

private suspend fun collectDirectLinkedSiblingIdsInTx(
    dao: RocheDao,
    primaryIds: Set<String>,
): List<String> {
    val siblingIds = LinkedHashSet<String>()
    for (chunk in primaryIds.toList().chunked(INBOX_ID_LOOKUP_CHUNK_SIZE)) {
        for (edge in dao.getActiveLiveEntryLinksForEntries(chunk)) {
            if (edge.entryAId in primaryIds && edge.entryBId !in primaryIds) {
                siblingIds.add(edge.entryBId)
            }
            if (edge.entryBId in primaryIds && edge.entryAId !in primaryIds) {
                siblingIds.add(edge.entryAId)
            }
        }
    }
    return siblingIds.toList()
}

private suspend fun buildDismissedSiblingRestoresInTx(
    dao: RocheDao,
    primaryIds: Set<String>,
    nowIso: String,
    hlc: String,
): List<EntryStateEntity> {
    val sibIds = LinkedHashSet(collectDirectLinkedSiblingIdsInTx(dao, primaryIds))
    for (id in primaryIds) {
        for (satId in dao.listSatisfyingRebroadcastIds(id)) {
            if (satId !in primaryIds) sibIds.add(satId)
        }
    }
    return loadDismissedLiveEntriesInTx(dao, sibIds.toList()).map { item ->
        item.state.copy(
            inboxState = INBOX_STATE_UNREAD,
            readAt = null,
            interactionUpdatedAt = nowIso,
            updatedAt = nowIso,
            hlc = hlc,
            isLocalDirty = isEntryUrlSyncable(item.url),
        )
    }
}

internal fun shouldAutoFinishState(
    state: ItemStateRow,
    fromAudioPlayback: Boolean?,
): Boolean {
    val isPodcastOrAudioOnly =
        state.entryKind.equals(ENTRY_KIND_PODCAST_EPISODE, ignoreCase = true) ||
            state.contentType.equals(AUDIO_CONTENT_TYPE, ignoreCase = true)
    val hasAudio = isPodcastOrAudioOnly || !state.audioUrl.isNullOrBlank()
    val isVideo = !hasAudio && state.contentType.equals("video", ignoreCase = true)
    return when {
        isVideo -> false
        fromAudioPlayback == true -> hasAudio
        fromAudioPlayback == false -> !isPodcastOrAudioOnly
        else -> true
    }
}

internal suspend fun loadFeedTitlesByEntryIdsInDao(
    dao: RocheDao,
    entryIds: Collection<String>,
): Map<String, String> {
    val uniqueIds = entryIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    if (uniqueIds.isEmpty()) return emptyMap()
    val seen = HashSet<String>(uniqueIds.size)
    val result = HashMap<String, String>(uniqueIds.size)
    for (chunk in uniqueIds.chunked(INBOX_ID_LOOKUP_CHUNK_SIZE)) {
        for (row in dao.getPrimaryFeedTitlesForEntries(chunk)) {
            if (!seen.add(row.entryId)) continue
            val cleanTitle = row.feedTitle?.trim().orEmpty()
            if (cleanTitle.isNotEmpty() && !isUrlPlaceholderFeedTitle(cleanTitle, row.feedUrl)) {
                result[row.entryId] = cleanTitle
            }
        }
    }
    return result
}

internal suspend fun executeWorkspaceSearchInDao(
    dao: RocheDao,
    catalog: CatalogStore,
    rawQuery: String,
    catalogLimit: Int,
    includeFeeds: Boolean,
): WorkspaceSearchResult {
    val rawTokens = tokenizeSearchQuery(rawQuery)
    if (rawTokens.isEmpty()) return WorkspaceSearchResult()
    val cleanQuery = cleanSearchQuery(rawQuery).trimStart('#').trim()
    val allFeeds = dao.getAllFeeds()
    val terms = buildWorkspaceTermMatchSpecs(dao, allFeeds, rawTokens)
    val entries = searchWorkspaceInboxEntries(dao, terms)
    val ftsTokens = rawTokens.flatMap(::extractFtsTokenQueries).take(MAX_FTS_QUERY_TOKENS)
    val snippetsById = buildFtsSnippetsMap(dao, ftsTokens)
    val matchedFeeds =
        if (includeFeeds) searchFeedsFromRows(dao, allFeeds, rawQuery) else emptyList()
    val likePattern = buildSqlContainsPattern(cleanQuery)
    val matchedCollectionIds = dao.searchCollectionIdsByTitle(likePattern)
    val globalTiers = catalog.loadGlobalTiersFast()
    val matchedDiaryLogs = searchDiaryLogsInDao(dao, terms, likePattern, globalTiers)
    val catalogSearch =
        catalog.searchCatalogEntries(
            rawQuery = cleanQuery,
            includeWhenBlank = false,
            limit = catalogLimit,
            globalTiers = globalTiers,
        )
    return WorkspaceSearchResult(
        entries = entries,
        snippetsByEntryId = snippetsById,
        matchedFeeds = matchedFeeds,
        matchedCollectionIds = matchedCollectionIds,
        matchedDiaryLogs = matchedDiaryLogs,
        matchedCatalogEntries = catalogSearch.matches,
        catalogTotalCount = catalogSearch.totalCount,
    )
}

internal suspend fun buildWorkspaceTermMatchSpecs(
    dao: RocheDao,
    allFeeds: List<FeedRow>,
    rawTokens: List<String>,
): List<WorkspaceTermMatchSpec> {
    val perTermFeedIds = findMatchingFeedIdsByTitle(allFeeds, rawTokens)
    val perTermTagIds = findMatchingTagIdsPerToken(dao.getAllTags(), rawTokens)
    val perTermFallbackIds =
        findMatchingFallbackEntryIdsPerToken(dao.getFallbackFeedTitleRows(), rawTokens)
    return rawTokens.indices.map { index ->
        val rawToken = rawTokens[index]
        val feedIds = perTermFeedIds[index]
        WorkspaceTermMatchSpec(
            ftsClause = buildFtsClauseForRawToken(rawToken),
            diaryFtsClause = buildScopedDiaryFtsClauseForRawToken(rawToken),
            likePattern = buildSqlContainsPattern(rawToken),
            collectionIds = feedIds + perTermTagIds[index],
            feedIds = feedIds,
            fallbackEntryIds = perTermFallbackIds[index],
        )
    }
}

internal fun findMatchingFallbackEntryIdsPerToken(
    rows: List<EntryFallbackFeedTitleRow>,
    rawTokens: List<String>,
): List<Set<String>> {
    val foldedTokens = rawTokens.map(::normalizeForSearchFolded)
    if (foldedTokens.isEmpty() || rows.isEmpty()) {
        return List(foldedTokens.size) { emptySet() }
    }
    val perTerm = List(foldedTokens.size) { HashSet<String>() }
    for (row in rows) {
        val searchable = resolveSearchableFeedTitle(null, row.fallbackFeedTitle) ?: continue
        val plain = normalizeForSearchFolded(stripInlineMathDelimiters(searchable))
        val raw = normalizeForSearchFolded(searchable)
        for (index in foldedTokens.indices) {
            val tok = foldedTokens[index]
            val matched =
                tok.isNotEmpty() &&
                    (containsCollectionSearchToken(plain, tok) ||
                        containsCollectionSearchToken(raw, tok))
            if (matched) {
                perTerm[index].add(row.entryId)
            }
        }
    }
    return perTerm
}

internal suspend fun searchWorkspaceInboxEntries(
    dao: RocheDao,
    terms: List<WorkspaceTermMatchSpec>,
): List<InboxEntry> {
    val matchedItems = runSuspendCatching {
        dao.searchItemsRaw(buildInboxWorkspaceSearchRawQuery(terms))
    }
        .getOrDefault(emptyList())
    if (matchedItems.isEmpty()) return emptyList()
    val tagNamesByItemId =
        matchedItems
            .map { it.id }
            .distinct()
            .chunked(INBOX_ID_LOOKUP_CHUNK_SIZE)
            .flatMap { dao.getTagNamesForItems(it) }
            .groupBy({ it.itemId }, { it.name })
    return matchedItems.map { entity ->
        toInboxEntry(entity, tagNamesByItemId[entity.id].orEmpty())
    }
}

internal suspend fun searchFeedsFromRows(
    dao: RocheDao,
    rawFeeds: List<FeedRow>,
    rawQuery: String,
): List<FeedItem> {
    if (rawFeeds.isEmpty()) return emptyList()
    val matched =
        searchAndRankFeeds(
            feeds = rawFeeds.map { it.toDomainFeedItem(unreadCount = 0) },
            rawQuery = rawQuery,
        )
    if (matched.isEmpty()) return emptyList()
    val statsById =
        matched
            .map { it.id }
            .chunked(INBOX_ID_LOOKUP_CHUNK_SIZE)
            .flatMap { dao.getFeedStatsByIds(it) }
            .associateBy { it.id }
    return matched.map { feed ->
        val stats = statsById[feed.id]
        if (stats == null) {
            feed
        } else {
            feed.copy(
                unreadCount = stats.unreadCount,
                consumedCount = stats.consumedCount,
                entryCount = stats.entryCount,
                latestEntryAt = stats.latestEntryAt,
            )
        }
    }
}

internal suspend fun searchDiaryLogsInDao(
    dao: RocheDao,
    terms: List<WorkspaceTermMatchSpec>,
    likePattern: String,
    globalTiers: GlobalTierIndex,
): List<DiaryEntryItem> {
    val matchedRows = runSuspendCatching {
        dao.searchDiaryLogsRaw(buildDiaryWorkspaceSearchRawQuery(terms))
    }
        .getOrElse { dao.searchDiaryLogsByLike(likePattern) }
    return matchedRows.map { toDiaryEntryItem(it, globalTiers) }
}

internal suspend fun buildFtsSnippetsMap(
    dao: RocheDao,
    tokenQueries: List<String>,
): Map<String, String> {
    val firstToken = tokenQueries.firstOrNull() ?: return emptyMap()
    val combinedMatch = tokenQueries.joinToString(" ")
    val snippets = LinkedHashMap<String, String>()
    querySnippetsWithFallback(combinedMatch, firstToken, tokenQueries.size > 1) { q ->
            dao.searchContentFtsSnippets(q)
        }
        .forEach { row ->
            val clean = sanitizeSnippetExcerpt(row.excerpt)
            if (clean.isNotEmpty() && row.entryId !in snippets) {
                snippets[row.entryId] = clean
            }
        }
    querySnippetsWithFallback(combinedMatch, firstToken, tokenQueries.size > 1) { q ->
            dao.searchEntryFtsSnippets(q)
        }
        .forEach { row ->
            val clean = sanitizeSnippetExcerpt(row.excerpt)
            if (clean.isNotEmpty() && row.entryId !in snippets) {
                snippets[row.entryId] = clean
            }
        }
    return snippets
}

private suspend fun querySnippetsWithFallback(
    combinedMatch: String,
    firstToken: String,
    hasMultipleTokens: Boolean,
    query: suspend (String) -> List<SearchSnippetRow>,
): List<SearchSnippetRow> {
    val primary = runSuspendCatching { query(combinedMatch) }.getOrNull()
    if (!primary.isNullOrEmpty()) return primary
    return if (primary == null || hasMultipleTokens) {
        runSuspendCatching { query(firstToken) }.getOrDefault(emptyList())
    } else {
        emptyList()
    }
}

internal fun sanitizeSnippetExcerpt(raw: String): String = cleanSearchSnippetText(raw)

internal suspend fun resolveArchiveBatchTargetIds(
    dao: RocheDao,
    entryIds: List<String>,
    feedId: String?,
    allUnread: Boolean,
    olderThanDays: Int? = null,
    cutoffIso: String? = null,
): List<String> {
    if (entryIds.isNotEmpty()) return entryIds.distinct().take(MAX_DISMISS_BATCH_IDS)
    val effectiveCutoffIso = resolveBatchDismissCutoffIso(olderThanDays, cutoffIso)
    return when {
        !feedId.isNullOrBlank() ->
            dao.getFeedScopedBatchDismissibleIds(
                feedId = feedId,
                cutoffIso = effectiveCutoffIso,
                limit = MAX_DISMISS_BATCH_IDS,
            )
        allUnread ->
            dao.getBatchDismissibleUnreadInboxIds(
                cutoffIso = effectiveCutoffIso,
                limit = MAX_DISMISS_BATCH_IDS,
            )
        else -> emptyList()
    }
}

internal suspend fun resetTeaserProgressInTx(
    dao: RocheDao,
    itemId: String,
    undoAutoFinish: Boolean,
    nodeId: String,
): Boolean {
    val state = dao.getItemStateById(itemId) ?: return false
    if (undoAutoFinish && state.isFinished) {
        val (deletedRecent, hasRemaining) =
            deleteRecentAutoLogInDao(
                dao = dao,
                entryId = itemId,
                nowIso = nowUtcIso(),
                nodeId = nodeId,
            )
        if (deletedRecent) {
            if (!hasRemaining) {
                dao.setItemStatusAndReadAt(itemId, ItemStatus.UNREAD.wireValue, null, nodeId)
                dao.setItemReadProgress(itemId, MIN_READ_PROGRESS, null, nodeId)
                clearDirtyStateIfLocalOnlyInTx(dao, itemId)
            }
            return !hasRemaining
        }
    }
    if (
        !state.isFinished &&
            state.status == ItemStatus.UNREAD.wireValue &&
            state.readProgress > MIN_READ_PROGRESS
    ) {
        dao.setItemReadProgress(itemId, MIN_READ_PROGRESS, null, nodeId)
        clearDirtyStateIfLocalOnlyInTx(dao, itemId)
    }
    return false
}

private fun isEntryUrlSyncable(rawUrl: String?): Boolean {
    val trimmed = rawUrl?.trim().orEmpty()
    return !isLocalDocumentUrl(trimmed) && (trimmed.isEmpty() || isSyncableItemUrl(trimmed))
}

private suspend fun isEntryStateSyncableInTx(dao: RocheDao, itemId: String): Boolean {
    val entry = dao.getEntryById(itemId) ?: return false
    return isEntryUrlSyncable(entry.url)
}

internal suspend fun clearDirtyStateIfLocalOnlyInTx(dao: RocheDao, itemId: String) {
    if (!isEntryStateSyncableInTx(dao, itemId)) {
        dao.getEntryStateById(itemId)?.let { state ->
            dao.clearEntryStateDirtyIfSameHlc(itemId, state.hlc)
        }
    }
}

internal suspend fun resetEpubPositionOnUnfinishInTx(
    dao: RocheDao,
    itemId: String,
    nowIso: String,
    nodeId: String,
) {
    val entry = dao.getEntryById(itemId)?.takeIf { it.mergedIntoId.isNullOrBlank() } ?: return
    val existingPosition = extractEpubPosition(entry.metadataJson) ?: return
    val hlc =
        PersistedHlcClock.witnessInTx(
            dao = dao,
            nodeId = nodeId,
            remoteHlcValues = listOf(existingPosition.updatedHlc, entry.hlc),
        )
    val nextMetadataJson =
        writeEpubPositionIntoMetadata(
            metadataJson = entry.metadataJson,
            position = INITIAL_EPUB_READING_POSITION,
            hlc = hlc,
        )
    if (nextMetadataJson != null && nextMetadataJson != entry.metadataJson) {
        dao.upsertEntryPreservingMatchKey(
            entry.copy(
                metadataJson = nextMetadataJson,
                updatedAt = nowIso,
                hlc = hlc,
                isLocalDirty = isEntryUrlSyncable(entry.url),
            )
        )
    }
}

private val INITIAL_EPUB_READING_POSITION =
    EpubReadingPosition(
        spineIndex = 0u,
        chapterProgress = MIN_READ_PROGRESS,
        fragment = null,
        updatedHlc = null,
    )
