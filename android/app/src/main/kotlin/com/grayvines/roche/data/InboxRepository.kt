package com.grayvines.roche.data

import com.grayvines.roche.core.ENTRY_KIND_PODCAST_EPISODE
import com.grayvines.roche.core.LocalMutationNotifier
import com.grayvines.roche.core.RocheDispatchers
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ITEM
import com.grayvines.roche.core.cleanSearchSnippetText
import com.grayvines.roche.core.deterministicTagId
import com.grayvines.roche.core.isLocalPdfUrl
import com.grayvines.roche.core.isSyncableItemUrl
import com.grayvines.roche.core.isSyncableTombstone
import com.grayvines.roche.core.itemNaturalKey
import com.grayvines.roche.core.mergeDiscussionLinkLists
import com.grayvines.roche.core.normalizeTagName
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.boards.findLiveBoardDiscussions
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.deleteRecentAutoLogInDao
import com.grayvines.roche.data.catalog.logFeedItemConsumedInDao
import com.grayvines.roche.data.catalog.toDiaryEntryItem
import com.grayvines.roche.data.local.ItemStateRow
import com.grayvines.roche.data.local.ItemTagRow
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.SearchSnippetRow
import com.grayvines.roche.data.local.TagRow
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.local.buildSqlContainsPattern
import com.grayvines.roche.data.local.deleteItemPreservingHistory
import com.grayvines.roche.data.local.extractFtsTokenQueries
import com.grayvines.roche.data.local.getLiveLinkedComponentSiblingIds
import com.grayvines.roche.data.local.hasOmittedUrlIdentityIdentifiers
import com.grayvines.roche.data.local.insertItemTag
import com.grayvines.roche.data.local.removeItemTag
import com.grayvines.roche.data.local.setItemFavorite
import com.grayvines.roche.data.local.setItemReadAt
import com.grayvines.roche.data.local.setItemReadProgress
import com.grayvines.roche.data.local.setItemStatusAndReadAt
import com.grayvines.roche.data.local.upsertTag
import com.grayvines.roche.media.OfflineCacheManager
import com.grayvines.roche.media.resolveCachedAudioFile
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.model.isPlayablePodcastMedia
import com.grayvines.roche.playback.cast.CastAudioSourceResolver
import java.io.File
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

class InboxRepository
internal constructor(
    private val catalog: CatalogStore,
    private val offlineCacheManager: OfflineCacheManager,
    private val localPeerIdProvider: suspend () -> String,
    private val mutationNotifier: LocalMutationNotifier,
    private val cacheDir: File? = null,
    private val dispatchers: RocheDispatchers = RocheDispatchers.Default,
) {
    private val database: RocheDatabase = catalog.database
    private val dao = database.dao()

    val inFlightOfflineEntryIds: StateFlow<Set<String>> = offlineCacheManager.inFlightEntryIds

    internal suspend fun loadInboxEntry(entryId: String): InboxEntry? {
        val cleanId = entryId.trim()
        if (cleanId.isEmpty()) return null
        val row = dao.getItemById(cleanId) ?: return null
        val entry = toInboxEntry(row, dao.getTagNamesForItem(row.id))
        val liveDiscussions = findLiveBoardDiscussions(dao, row.id, row.url)
        return if (liveDiscussions.isEmpty()) {
            entry
        } else {
            entry.copy(discussions = mergeDiscussionLinkLists(liveDiscussions, entry.discussions))
        }
    }

    internal suspend fun loadInboxEntriesByIds(entryIds: List<String>): List<InboxEntry> {
        val uniqueIds = entryIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (uniqueIds.isEmpty()) return emptyList()
        val rows =
            uniqueIds.chunked(INBOX_ID_LOOKUP_CHUNK_SIZE).flatMap { dao.getPreviewItemsByIds(it) }
        if (rows.isEmpty()) return emptyList()
        val tagNamesByItemId =
            rows
                .map { it.id }
                .distinct()
                .chunked(INBOX_ID_LOOKUP_CHUNK_SIZE)
                .flatMap { dao.getTagNamesForItems(it) }
                .groupBy({ it.itemId }, { it.name })
        return rows.map { row -> toInboxEntry(row, tagNamesByItemId[row.id].orEmpty()) }
    }

    internal suspend fun isLiveReaderEntry(entryId: String): Boolean {
        val cleanId = entryId.trim()
        return cleanId.isNotEmpty() && dao.isLiveInboxEntry(cleanId)
    }

    internal suspend fun loadLiveEntryIdsIn(entryIds: Collection<String>): Set<String> {
        val clean = entryIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (clean.isEmpty()) return emptySet()
        return clean.chunked(INBOX_ID_LOOKUP_CHUNK_SIZE).flatMapTo(HashSet()) {
            dao.getLiveInboxEntryIdsIn(it)
        }
    }

    internal suspend fun loadLiveEntryIdsForFeed(feedId: String): List<String> =
        dao.getLiveEntryIdsForFeed(feedId)

    internal suspend fun loadOfflineCachedEntries(): List<InboxEntry> =
        hydratePreviewEntriesByIds(dao, dao.getOfflineCachedEntryIds())

    internal suspend fun findMatchingUnreadIds(
        filter: com.grayvines.roche.model.InboxFilter,
        formatFilter: com.grayvines.roche.model.InboxFormatFilter,
        selectedFeedId: String?,
        selectedTag: String?,
        searchQuery: String,
        optimisticFavorites: Map<String, Boolean>,
    ): List<String> =
        findMatchingUnreadIdsInDao(
            dao = dao,
            filter = filter,
            formatFilter = formatFilter,
            selectedFeedId = selectedFeedId,
            selectedTag = selectedTag,
            searchQuery = searchQuery,
            optimisticFavorites = optimisticFavorites,
        )

    internal suspend fun searchWorkspace(
        rawQuery: String,
        catalogLimit: Int = DEFAULT_CATALOG_WORKSPACE_SEARCH_LIMIT,
    ): WorkspaceSearchResult =
        withContext(dispatchers.default) {
            val cleanQuery = rawQuery.replace("\u0000", "").trim().trimStart('#').trim()
            if (cleanQuery.isBlank()) {
                WorkspaceSearchResult()
            } else {
                val likePattern = buildSqlContainsPattern(cleanQuery)
                val tokenQueries = extractFtsTokenQueries(cleanQuery)
                val matchedItems =
                    dao.searchFullItemsByTokens(
                        tokenQueries = tokenQueries,
                        likePattern = likePattern,
                    )
                val entries =
                    if (matchedItems.isEmpty()) {
                        emptyList()
                    } else {
                        val tagNamesByItemId =
                            groupSortedTagNamesByItemId(dao.getAllTags(), dao.getAllItemTags())
                        matchedItems.map { entity ->
                            toInboxEntry(entity, tagNamesByItemId[entity.id].orEmpty())
                        }
                    }
                val snippetsById = buildFtsSnippetsMap(dao, tokenQueries)
                val matchedCollectionIds = dao.searchCollectionIdsByTitle(likePattern)
                val globalTiers = catalog.loadGlobalTiersFast()
                val matchedDiaryRows =
                    if (tokenQueries.isNotEmpty()) {
                        val combinedMatch = tokenQueries.joinToString(" ")
                        val diaryFtsQuery = "{title creatorsJson} : ($combinedMatch)"
                        runSuspendCatching {
                            dao.searchDiaryLogsWithFts(diaryFtsQuery, likePattern)
                        }
                            .getOrElse { dao.searchDiaryLogsByLike(likePattern) }
                    } else {
                        dao.searchDiaryLogsByLike(likePattern)
                    }
                val matchedDiaryLogs = matchedDiaryRows.map { toDiaryEntryItem(it, globalTiers) }
                val catalogSearch =
                    catalog.searchCatalogEntries(
                        rawQuery = cleanQuery,
                        includeWhenBlank = false,
                        limit = catalogLimit,
                        globalTiers = globalTiers,
                    )
                WorkspaceSearchResult(
                    entries = entries,
                    snippetsByEntryId = snippetsById,
                    matchedCollectionIds = matchedCollectionIds,
                    matchedDiaryLogs = matchedDiaryLogs,
                    matchedCatalogEntries = catalogSearch.matches,
                    catalogTotalCount = catalogSearch.totalCount,
                )
            }
        }

    internal suspend fun setArchiveStateWithSnapshot(
        itemId: String,
        archived: Boolean,
    ): ArchiveStateSnapshot? {
        val nodeId = localPeerIdProvider()
        val (snapshot, evictAudioCache) =
            database.inWriteTx { archiveWithSnapshotInTx(itemId, archived, nodeId) }
        if (snapshot == null) return null
        if (evictAudioCache) {
            offlineCacheManager.setOfflineCacheState(itemId = itemId, enabled = false)
        }
        mutationNotifier.notifyLocalMutation()
        return snapshot
    }

    internal suspend fun restoreStatus(
        itemId: String,
        status: ItemStatus,
        readAt: String? = null,
        wasFinished: Boolean = false,
        previousProgress: Double = 0.0,
    ) {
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
    }

    internal suspend fun restoreArchiveSnapshots(snapshots: List<ArchiveStateSnapshot>) {
        if (snapshots.isEmpty()) return
        val nodeId = localPeerIdProvider()
        val anyUpdated = database.inWriteTx {
            snapshots.fold(false) { updated, snapshot ->
                restoreStatusInTx(
                    dao = dao,
                    itemId = snapshot.itemId,
                    status = snapshot.previousStatus,
                    readAt = snapshot.previousReadAt,
                    wasFinished = snapshot.wasFinished,
                    previousProgress = snapshot.previousProgress,
                    nodeId = nodeId,
                ) || updated
            }
        }
        if (anyUpdated) {
            mutationNotifier.notifyLocalMutation()
        }
    }

    suspend fun setReadState(itemId: String, isRead: Boolean) {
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

    suspend fun toggleStar(itemId: String, targetFavorite: Boolean? = null): Boolean {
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
        return updated
    }

    suspend fun toggleOfflineCache(itemId: String): Boolean {
        val current = dao.getItemStateById(itemId) ?: return false
        val updated = !current.isCachedOffline
        return offlineCacheManager.setOfflineCacheState(itemId = itemId, enabled = updated)
    }

    suspend fun cacheEntryOffline(itemId: String): Boolean =
        offlineCacheManager.setOfflineCacheState(itemId = itemId, enabled = true)

    suspend fun removeOfflineCache(itemId: String): Boolean =
        offlineCacheManager.setOfflineCacheState(itemId = itemId, enabled = false)

    internal suspend fun cachedItemBytesByEntryId(): Map<String, Long> =
        offlineCacheManager.cachedBytesByEntryId()

    internal suspend fun hydrateItemContentIfNeeded(
        itemId: String,
        onLocalLoaded: (ReaderItemContent) -> Unit = {},
    ): ReaderItemContent? {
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
        val entity = dao.getItemById(itemId) ?: return null
        return ReaderItemContent(
            itemId = entity.id,
            contentHtml = entity.contentHtml,
            contentText = entity.contentText,
            summary = entity.summary,
        )
    }

    internal suspend fun fetchFullArticleContent(
        itemId: String,
        shouldUndoAutoFinish: () -> Boolean = { false },
    ): Result<Pair<ReaderItemContent, Boolean>> = runSuspendCatching {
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

    internal suspend fun archiveBatchWithSnapshots(
        entryIds: List<String>,
        feedId: String? = null,
        allUnread: Boolean = false,
    ): List<ArchiveStateSnapshot> =
        withContext(dispatchers.default) {
            val nodeId = localPeerIdProvider()
            val audioIdsToEvict = ArrayList<String>()
            val snapshots = database.inWriteTx {
                val targetIds = resolveArchiveBatchTargetIds(dao, entryIds, feedId, allUnread)
                val unarchivedItems = dao.getUnarchivedItemStates().filter { it.id in targetIds }
                if (unarchivedItems.isEmpty()) {
                    emptyList()
                } else {
                    collectBatchDismissSnapshots(unarchivedItems, audioIdsToEvict).also {
                        commitBatchDismissInDao(dao, unarchivedItems, nowUtcIso(), nodeId)
                    }
                }
            }
            if (snapshots.isNotEmpty()) {
                for (audioItemId in audioIdsToEvict) {
                    offlineCacheManager.setOfflineCacheState(itemId = audioItemId, enabled = false)
                }
                mutationNotifier.notifyLocalMutation()
            }
            snapshots
        }

    fun resolveAudioPlaybackSource(entry: InboxEntry): String =
        resolveCachedAudioFile(cacheDir = cacheDir, itemId = entry.id)?.absolutePath
            ?: entry.audioUrl?.takeIf { it.isNotBlank() }
            ?: entry.videoUrl?.takeIf { entry.isPodcastEpisode && it.isNotBlank() }
            ?: entry.url

    internal fun resolveRemoteAudioUrl(entry: InboxEntry): String? =
        CastAudioSourceResolver.resolvePublicAudioUrl(
            remoteAudioUrl =
                entry.audioUrl?.takeIf { it.isNotBlank() }
                    ?: entry.videoUrl?.takeIf { entry.isPodcastEpisode && it.isNotBlank() },
            fallbackSource = entry.url,
        )

    internal suspend fun updateReadProgress(
        itemId: String,
        progress: Double,
        recordPlayedTimestamp: Boolean = false,
        syncRemote: Boolean = true,
        fromAudioPlayback: Boolean? = null,
    ): Boolean {
        if (!progress.isFinite()) return false
        val clamped = progress.coerceIn(MIN_READ_PROGRESS, MAX_READ_PROGRESS)
        if (clamped >= AUTO_FINISH_PROGRESS_THRESHOLD) {
            catalog.ensureSystemSeeded()
        }
        val nodeId = localPeerIdProvider()
        val (updated, didAutoFinishLog) =
            database.inWriteTx {
                if (dao.getItemStateById(itemId) == null) {
                    false to false
                } else {
                    val explicitReadAt = if (recordPlayedTimestamp) nowUtcIso() else null
                    dao.setItemReadProgress(itemId, clamped, explicitReadAt, nodeId)
                    val autoLogged =
                        maybeAutoFinishInTx(
                            itemId = itemId,
                            progress = clamped,
                            fromAudioPlayback = fromAudioPlayback,
                            nodeId = nodeId,
                        )
                    clearDirtyStateIfLocalOnlyInTx(dao, itemId)
                    true to autoLogged
                }
            }
        if (updated && (syncRemote || didAutoFinishLog)) {
            mutationNotifier.notifyLocalMutation()
        }
        return didAutoFinishLog
    }

    internal suspend fun recordEpisodePlaybackStarted(itemId: String) {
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

    internal suspend fun toggleTagOnItem(itemId: String, tagName: String) {
        val normalized = normalizeTagName(tagName)
        if (normalized.isBlank()) return
        val nodeId = localPeerIdProvider()
        val updated = database.inWriteTx {
            if (dao.getItemStateById(itemId) == null) {
                false
            } else {
                val isSyncable = dao.getEntryById(itemId)?.url?.let(::isLocalPdfUrl) != true
                val existingTag =
                    dao.getTagByName(normalized)
                        ?: TagRow(id = deterministicTagId(normalized), name = normalized).also {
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
                true
            }
        }
        if (updated) {
            mutationNotifier.notifyLocalMutation()
        }
    }

    suspend fun deleteItem(itemId: String): Result<String> =
        withContext(dispatchers.default) {
            runSuspendCatching {
                val nodeId = localPeerIdProvider()
                val title = database.inWriteTx {
                    val existing = dao.getItemById(itemId)
                    val omitsUrlIdentity =
                        existing != null && dao.hasOmittedUrlIdentityIdentifiers(itemId)
                    if (existing != null && existing.url.isNotBlank() && !omitsUrlIdentity) {
                        val feedUrl =
                            existing.feedUrl
                                ?: existing.feedId?.let { fid -> dao.getFeedById(fid)?.url }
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
                    existing?.title ?: itemId
                }
                offlineCacheManager.evictCachedItemFiles(itemId)
                mutationNotifier.notifyLocalMutation()
                title
            }
        }

    internal suspend fun markFeedItemFinished(itemId: String): String? {
        catalog.ensureSystemSeeded()
        val nodeId = localPeerIdProvider()
        val (result, evictAudioCache) =
            database.inWriteTx {
                val state = dao.getItemStateById(itemId)
                if (state == null) {
                    null to false
                } else {
                    val nowIso = nowUtcIso()
                    val finishTs = state.readAt?.takeIf { it.isNotBlank() } ?: nowIso
                    dao.setItemStatusAndReadAt(
                        itemId,
                        ItemStatus.ARCHIVED.wireValue,
                        finishTs,
                        nodeId,
                    )
                    clearDirtyStateIfLocalOnlyInTx(dao, itemId)
                    val completedId =
                        logGroupAwareCompletionInTx(
                            dao = dao,
                            catalog = catalog,
                            itemId = itemId,
                            nowIso = nowIso,
                            nodeId = nodeId,
                        )
                    completedId to (state.isCachedOffline && isAudioItemState(state))
                }
            }
        if (result == null) return null
        if (evictAudioCache) {
            offlineCacheManager.setOfflineCacheState(itemId = itemId, enabled = false)
        }
        mutationNotifier.notifyLocalMutation()
        return result
    }

    internal suspend fun unfinishFeedItem(itemId: String): Boolean {
        val nodeId = localPeerIdProvider()
        val updated = database.inWriteTx {
            if (dao.getItemStateById(itemId) == null) {
                false
            } else {
                val nowIso = nowUtcIso()
                val (_, clearedSiblings) = clearGroupConsumedLogsInTx(dao, itemId, nowIso, nodeId)
                dao.setItemStatusAndReadAt(itemId, ItemStatus.UNREAD.wireValue, null, nodeId)
                dao.setItemReadProgress(itemId, MIN_READ_PROGRESS, null, nodeId)
                restoreDismissedLinkedSiblingsInTx(dao, itemId, clearedSiblings, nowIso, nodeId)
                clearDirtyStateIfLocalOnlyInTx(dao, itemId)
                true
            }
        }
        if (updated) {
            mutationNotifier.notifyLocalMutation()
        }
        return updated
    }

    internal suspend fun prepareFeedItemForRank(itemId: String): Pair<String, EntryKind>? {
        if (dao.getItemById(itemId) == null) return null
        val resolvedId = catalog.followMergedId(itemId) ?: itemId
        val kind =
            dao.getEntryById(resolvedId)?.let { EntryKind.fromWireValue(it.kind) }
                ?: EntryKind.ARTICLE
        return resolvedId to kind
    }

    private suspend fun archiveWithSnapshotInTx(
        itemId: String,
        archived: Boolean,
        nodeId: String,
    ): Pair<ArchiveStateSnapshot?, Boolean> {
        val current = dao.getItemStateById(itemId) ?: return null to false
        val nowIso = nowUtcIso()
        val (deletedLogs, clearedSiblings) = clearGroupConsumedLogsInTx(dao, itemId, nowIso, nodeId)
        val wasFinished = current.isFinished || deletedLogs > 0
        val transition = buildArchiveTransition(current, archived, wasFinished)
        dao.setItemStatusAndReadAt(
            itemId,
            transition.newStatus.wireValue,
            transition.newReadAt,
            nodeId,
        )
        if (wasFinished) {
            dao.setItemReadProgress(itemId, MIN_READ_PROGRESS, null, nodeId)
        }
        if (!archived) {
            restoreDismissedLinkedSiblingsInTx(dao, itemId, clearedSiblings, nowIso, nodeId)
        }
        clearDirtyStateIfLocalOnlyInTx(dao, itemId)
        return transition.snapshot to transition.shouldEvictAudio
    }

    private suspend fun maybeAutoFinishInTx(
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
        dao.setItemStatusAndReadAt(
            itemId,
            ItemStatus.ARCHIVED.wireValue,
            finishTs,
            nodeId,
        )
        return logGroupAwareCompletionInTx(
            dao = dao,
            catalog = catalog,
            itemId = itemId,
            nowIso = nowIso,
            nodeId = nodeId,
            skipIfDirectTerminalLog = true,
        ) != null
    }
}

internal const val DEFAULT_CATALOG_WORKSPACE_SEARCH_LIMIT = 24
private const val INBOX_ID_LOOKUP_CHUNK_SIZE = 450
private const val AUDIO_CONTENT_TYPE = "audio"
internal const val MIN_READ_PROGRESS = 0.0
private const val MAX_READ_PROGRESS = 1.0
private const val AUTO_FINISH_PROGRESS_THRESHOLD = 0.98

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
        shouldEvictAudio = archived && current.isCachedOffline && isAudioItemState(current),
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
                dao.getLiveLinkedComponentSiblingIds(itemId).any { dao.hasConsumedLogForEntry(it) }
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
): List<ArchiveStateSnapshot> = items.map { item ->
    if (item.isCachedOffline && isAudioItemState(item)) {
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

internal suspend fun commitBatchDismissInDao(
    dao: RocheDao,
    items: List<ItemStateRow>,
    nowIso: String,
    nodeId: String,
) {
    for (item in items) {
        val isNonFeed = item.inboxState.equals("none", ignoreCase = true)
        val nextReadAt =
            if (isNonFeed) {
                item.readAt?.takeIf { it.isNotBlank() } ?: nowIso
            } else {
                null
            }
        dao.setItemStatusAndReadAt(
            item.id,
            ItemStatus.ARCHIVED.wireValue,
            nextReadAt,
            nodeId,
        )
        clearDirtyStateIfLocalOnlyInTx(dao, item.id)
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
): Set<String> =
    when {
        entryIds.isNotEmpty() -> entryIds.toSet()
        !feedId.isNullOrBlank() -> dao.getUnarchivedItemIdsForFeed(feedId).toSet()
        allUnread -> dao.getUnarchivedInboxItemIds().toSet()
        else -> emptySet()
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

private suspend fun isEntryStateSyncableInTx(dao: RocheDao, itemId: String): Boolean {
    val entry = dao.getEntryById(itemId) ?: return false
    val rawUrl = entry.url?.trim().orEmpty()
    return !isLocalPdfUrl(rawUrl) && (rawUrl.isEmpty() || isSyncableItemUrl(rawUrl))
}

internal suspend fun clearDirtyStateIfLocalOnlyInTx(dao: RocheDao, itemId: String) {
    if (!isEntryStateSyncableInTx(dao, itemId)) {
        dao.getEntryStateById(itemId)?.let { state ->
            dao.clearEntryStateDirtyIfSameHlc(itemId, state.hlc)
        }
    }
}
