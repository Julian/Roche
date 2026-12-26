package com.grayvines.roche.data

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.LocalMutationNotifier
import com.grayvines.roche.core.RocheDispatchers
import com.grayvines.roche.core.RocheLog
import com.grayvines.roche.core.canonicalArxivAbstractUrl
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.boards.BOARD_DEFAULT_PAGE_SIZE
import com.grayvines.roche.data.boards.BoardAdapterRegistry
import com.grayvines.roche.data.boards.BoardDedupKey
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardPageResult
import com.grayvines.roche.data.boards.BoardPromoteAction
import com.grayvines.roche.data.boards.BoardPromoteParams
import com.grayvines.roche.data.boards.BoardPromoteResult
import com.grayvines.roche.data.boards.BoardReaderContent
import com.grayvines.roche.data.boards.BoardReaderHtmlCache
import com.grayvines.roche.data.boards.BoardSummary
import com.grayvines.roche.data.boards.DEFAULT_BOARD_POLL_INTERVAL_MINUTES
import com.grayvines.roche.data.boards.HackerNewsSection
import com.grayvines.roche.data.boards.LocalBoardPoller
import com.grayvines.roche.data.boards.buildBoardSummary
import com.grayvines.roche.data.boards.createOrReactivateBoardInTx
import com.grayvines.roche.data.boards.deleteBoardWithTombstonesInTx
import com.grayvines.roche.data.boards.loadBoardItemReaderContent
import com.grayvines.roche.data.boards.loadScopedBoardDedupLookup
import com.grayvines.roche.data.boards.markBoardItemSeenInTx
import com.grayvines.roche.data.boards.projectBoardCandidateView
import com.grayvines.roche.data.boards.projectBoardItemView
import com.grayvines.roche.data.boards.promoteBoardItemInTx
import com.grayvines.roche.data.boards.pruneExpiredBoardStatesInDao
import com.grayvines.roche.data.boards.resolveBoardItemForAction
import com.grayvines.roche.data.boards.setBoardItemDismissedInTx
import com.grayvines.roche.data.boards.updateBoardConfigInTx
import com.grayvines.roche.data.boards.validateUsablePreviewThumbnail
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.deleteConsumedLogsInDao
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.setItemReadProgress
import com.grayvines.roche.data.local.setItemStatusAndReadAt
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.BoardOrderMode
import com.grayvines.roche.model.ItemStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

class BoardRepository
internal constructor(
    private val publicWebFetcher: PublicWebFetcher,
    private val settings: SettingsRepository,
    private val catalog: CatalogStore,
    private val boardAdapterRegistry: BoardAdapterRegistry,
    private val syncManager: SyncManager,
    private val feedRepository: FeedRepository,
    private val mutationNotifier: LocalMutationNotifier = syncManager,
    private val dispatchers: RocheDispatchers = RocheDispatchers.Default,
    private val peekPreviewThumbnail: (String) -> String? = { null },
    private val onExtractedThumbnail: (url: String, thumbnailUrl: String?) -> Unit = { _, _ -> },
) {
    private val database: RocheDatabase = catalog.database
    private val dao = database.dao()
    private val boardReaderCache = BoardReaderHtmlCache()

    internal suspend fun hasActiveBoards(): Boolean =
        withContext(dispatchers.default) { dao.hasActiveBoards() }

    internal suspend fun boardExists(boardId: String): Boolean =
        withContext(dispatchers.default) { dao.boardExists(boardId) }

    suspend fun createBoard(
        adapterType: BoardAdapterType = BoardAdapterType.HACKER_NEWS,
        sectionOrUrl: String,
        title: String? = null,
        pollInterval: Int = DEFAULT_BOARD_POLL_INTERVAL_MINUTES,
    ): Result<BoardSummary> = syncManager.withSyncIndicator {
        withContext(dispatchers.default) {
            runSuspendCatching {
                val section =
                    when (adapterType) {
                        BoardAdapterType.HACKER_NEWS ->
                            HackerNewsSection.fromSectionOrUrl(sectionOrUrl)
                                ?: throw IllegalArgumentException(
                                    "Unsupported Hacker News section or URL: $sectionOrUrl"
                                )
                    }
                val currentSettings = settings.settings.first()
                val nodeId = currentSettings.peerId.ifBlank { DEFAULT_LOCAL_HLC_NODE }
                val created = database.inWriteTx {
                    dao.createOrReactivateBoardInTx(
                        adapterType = adapterType,
                        sourceKey = section.sourceKey,
                        sourceUrl = section.sourceUrl,
                        sourceConfigJson = section.sourceConfigJson,
                        title = title,
                        defaultTitle = section.defaultTitle,
                        orderMode = section.orderMode.wireValue,
                        pollInterval = pollInterval,
                        nodeId = nodeId,
                    )
                }
                if (syncManager.currentNetworkTier() != NetworkTier.OFFLINE) {
                    pollBoardBestEffort(created, currentSettings.peerId)
                }
                mutationNotifier.notifyLocalMutation()
                loadBoardSummaryFromDao(created.id) ?: buildBoardSummary(created, emptyList())
            }
        }
    }

    suspend fun updateBoard(
        boardId: String,
        title: String? = null,
        pollInterval: Int? = null,
        isActive: Boolean? = null,
        orderMode: BoardOrderMode? = null,
    ): Result<BoardSummary> =
        withContext(dispatchers.default) {
            runSuspendCatching {
                val nodeId = syncManager.currentLocalPeerId()
                val updated = database.inWriteTx {
                    dao.updateBoardConfigInTx(
                        boardId = boardId,
                        title = title,
                        pollInterval = pollInterval,
                        isActive = isActive,
                        orderMode = orderMode,
                        nodeId = nodeId,
                    )
                }
                mutationNotifier.notifyLocalMutation()
                loadBoardSummaryFromDao(updated.id) ?: buildBoardSummary(updated, emptyList())
            }
        }

    suspend fun deleteBoard(boardId: String): Result<String> =
        withContext(dispatchers.default) {
            runSuspendCatching {
                val nodeId = syncManager.currentLocalPeerId()
                val deletedTitle = database.inWriteTx {
                    dao.deleteBoardWithTombstonesInTx(boardId, nodeId)
                }
                boardReaderCache.clear()
                mutationNotifier.notifyLocalMutation()
                deletedTitle ?: boardId
            }
        }

    suspend fun refreshBoard(boardId: String): Result<Int> = syncManager.withSyncIndicator {
        withContext(dispatchers.default) {
            runSuspendCatching {
                catalog.ensureSystemSeeded()
                check(syncManager.currentNetworkTier() != NetworkTier.OFFLINE) {
                    OFFLINE_BOARD_REFRESH_ERROR
                }
                val currentSettings = settings.settings.first()
                val board = dao.getBoardById(boardId) ?: missingBoardError(boardId)
                val localPoll =
                    LocalBoardPoller.pollBoard(
                        dao = dao,
                        publicWebFetcher = publicWebFetcher,
                        board = board,
                        localPeerId = currentSettings.peerId,
                        adapterRegistry = boardAdapterRegistry,
                        writeLock = database.writeLock,
                    )
                if (localPoll.isSuccess) {
                    mutationNotifier.notifyLocalMutation()
                } else {
                    val synced =
                        syncManager.canAttemptServerAutoRequest(currentSettings) &&
                            syncManager.syncWithServer().isSuccess
                    if (!synced) {
                        localPoll.exceptionOrNull()?.let { throw it }
                    }
                }
                localPoll.getOrDefault(dao.countBoardItems(boardId))
            }
        }
    }

    suspend fun refreshAllBoards(): Result<Int> = syncManager.withSyncIndicator {
        withContext(dispatchers.default) {
            runSuspendCatching {
                catalog.ensureSystemSeeded()
                check(syncManager.currentNetworkTier() != NetworkTier.OFFLINE) {
                    OFFLINE_BOARD_REFRESH_ERROR
                }
                val currentSettings = settings.settings.first()
                database.inBackgroundWriteTx { pruneExpiredBoardStatesInDao(dao) }
                val activeBoards = dao.getActiveBoards()
                var polledCount = 0
                for (board in activeBoards) {
                    val outcome =
                        LocalBoardPoller.pollBoard(
                            dao = dao,
                            publicWebFetcher = publicWebFetcher,
                            board = board,
                            localPeerId = currentSettings.peerId,
                            adapterRegistry = boardAdapterRegistry,
                            writeLock = database.writeLock,
                        )
                    if (outcome.isSuccess) {
                        polledCount++
                    }
                }
                if (polledCount > 0) {
                    mutationNotifier.notifyLocalMutation()
                } else if (
                    activeBoards.isNotEmpty() &&
                        syncManager.canAttemptServerAutoRequest(currentSettings)
                ) {
                    syncManager.syncWithServer()
                }
                polledCount
            }
        }
    }

    suspend fun fetchLiveBoardPage(
        boardId: String,
        offset: Int,
        limit: Int = BOARD_DEFAULT_PAGE_SIZE,
    ): Result<BoardPageResult> =
        withContext(dispatchers.default) {
            runSuspendCatching {
                val board = dao.getBoardById(boardId) ?: missingBoardError(boardId)
                val adapter =
                    boardAdapterRegistry.resolve(board.adapterType)
                        ?: error("Unsupported board adapter: ${board.adapterType}")
                val safeOffset = offset.coerceAtLeast(0)
                val safeLimit = limit.coerceAtLeast(1)
                val batch =
                    adapter
                        .fetchPage(
                            sourceKey = board.sourceKey,
                            sourceConfigJson = board.sourceConfigJson,
                            offset = safeOffset,
                            limit = safeLimit,
                        )
                        .getOrThrow()
                val dedupKeys =
                    batch.items.map { candidate ->
                        BoardDedupKey(board.adapterType, candidate.url, candidate.externalId)
                    }
                val dedup = loadScopedBoardDedupLookup(dao, dedupKeys)
                val statesByExtId =
                    dao.getBoardItemStatesForBoard(board.id).associateBy { it.externalId }
                val projected =
                    batch.items.map { candidate ->
                        projectBoardCandidateView(
                            board = board,
                            candidate = candidate,
                            fetchedAtIso = batch.fetchedAtIso,
                            state = statesByExtId[candidate.externalId],
                            dedup = dedup,
                            isEphemeralPageItem = true,
                        )
                    }
                BoardPageResult(
                    items = projected,
                    offset = safeOffset,
                    nextOffset = batch.nextOffset,
                    totalAvailable = batch.totalAvailable,
                    hasMore = batch.nextOffset < batch.totalAvailable,
                )
            }
        }

    suspend fun markBoardItemSeen(boardId: String, externalId: String): Boolean =
        withContext(dispatchers.default) {
            val nodeId = syncManager.currentLocalPeerId()
            val changed = database.inWriteTx {
                dao.markBoardItemSeenInTx(
                    boardId = boardId,
                    externalId = externalId,
                    nodeId = nodeId,
                )
            }
            if (changed) {
                mutationNotifier.notifyLocalMutation()
            }
            changed
        }

    suspend fun dismissBoardItem(
        boardId: String,
        externalId: String,
        itemUrl: String? = null,
    ): Boolean =
        withContext(dispatchers.default) {
            val nodeId = syncManager.currentLocalPeerId()
            val changed = database.inWriteTx {
                dao.setBoardItemDismissedInTx(
                    boardId = boardId,
                    externalId = externalId,
                    dismissed = true,
                    fallbackUrl = itemUrl,
                    nodeId = nodeId,
                )
            }
            if (changed) {
                mutationNotifier.notifyLocalMutation()
            }
            changed
        }

    suspend fun undismissBoardItem(
        boardId: String,
        externalId: String,
        itemUrl: String? = null,
    ): Boolean =
        withContext(dispatchers.default) {
            val nodeId = syncManager.currentLocalPeerId()
            val changed = database.inWriteTx {
                dao.setBoardItemDismissedInTx(
                    boardId = boardId,
                    externalId = externalId,
                    dismissed = false,
                    fallbackUrl = itemUrl,
                    nodeId = nodeId,
                )
            }
            if (changed) {
                mutationNotifier.notifyLocalMutation()
            }
            changed
        }

    suspend fun loadBoardItemReader(
        boardId: String,
        externalId: String,
        fallbackItem: BoardItemView? = null,
        forceRefresh: Boolean = false,
    ): Result<BoardReaderContent> =
        withContext(dispatchers.default) {
            runSuspendCatching {
                val board = dao.getBoardById(boardId) ?: missingBoardError(boardId)
                markBoardItemSeen(boardId, externalId)
                val loaded =
                    loadBoardItemReaderContent(
                        dao = dao,
                        publicWebFetcher = publicWebFetcher,
                        adapterRegistry = boardAdapterRegistry,
                        readerCache = boardReaderCache,
                        board = board,
                        externalId = externalId,
                        fallbackItem = fallbackItem,
                        forceRefresh = forceRefresh,
                    ) ?: error("Board item not found: $externalId")
                validateUsablePreviewThumbnail(loaded.extractedThumbnailUrl)?.let { validThumb ->
                    onExtractedThumbnail(loaded.item.url, validThumb)
                }
                loaded
            }
        }

    suspend fun unfinishBoardItem(
        boardId: String,
        externalId: String,
        entryId: String,
    ): Result<Unit> =
        withContext(dispatchers.default) {
            runSuspendCatching {
                val resolvedId = catalog.followMergedId(entryId) ?: entryId
                val nodeId = syncManager.currentLocalPeerId()
                val updated = database.inWriteTx {
                    if (dao.getEntryById(resolvedId) == null) {
                        false
                    } else {
                        val nowIso = nowUtcIso()
                        deleteConsumedLogsInDao(dao, resolvedId, nowIso, nodeId)
                        dao.setItemStatusAndReadAt(
                            itemId = resolvedId,
                            status = ItemStatus.UNREAD.wireValue,
                            readAt = null,
                            nodeId = nodeId,
                            restoreToWantToRead = false,
                        )
                        dao.setItemReadProgress(resolvedId, MIN_READ_PROGRESS, null, nodeId)
                        dao.markBoardItemSeenInTx(
                            boardId = boardId,
                            externalId = externalId,
                            nodeId = nodeId,
                        )
                        true
                    }
                }
                if (updated) {
                    mutationNotifier.notifyLocalMutation()
                }
            }
        }

    suspend fun promoteBoardItem(
        boardId: String,
        externalId: String,
        action: BoardPromoteAction,
        fallbackItem: BoardItemView? = null,
        extractedHtml: String? = null,
        notes: String? = null,
        tagName: String? = null,
        listId: String? = null,
    ): Result<BoardPromoteResult> =
        withContext(dispatchers.default) {
            runSuspendCatching {
                val board = dao.getBoardById(boardId) ?: missingBoardError(boardId)
                val resolvedItem =
                    resolveBoardItemForAction(
                        dao = dao,
                        adapterRegistry = boardAdapterRegistry,
                        board = board,
                        externalId = externalId,
                        fallbackItem = fallbackItem,
                    ) ?: error("Board item not found: $externalId")
                val cachedExtract = boardReaderCache.get(resolvedItem.url)
                val effectiveHtml =
                    extractedHtml?.takeIf { it.isNotBlank() } ?: cachedExtract?.contentHtml
                val nodeId = syncManager.currentLocalPeerId()
                catalog.ensureSystemSeeded()
                val commit = database.inWriteTx {
                    dao.promoteBoardItemInTx(
                        BoardPromoteParams(
                            board = board,
                            item = resolvedItem,
                            action = action,
                            extractedHtml = effectiveHtml,
                            extractedSummary = cachedExtract?.summary,
                            extractedAuthors = cachedExtract?.authors.orEmpty(),
                            extractedPublishedAt = cachedExtract?.publishedAt,
                            extractedReleaseYear = cachedExtract?.releaseYear,
                            extractedThumbnailUrl = cachedExtract?.thumbnailUrl,
                            previewThumbnailUrl = peekPreviewThumbnail(resolvedItem.url),
                            notes = notes,
                            tagName = tagName,
                            listId = listId,
                            nodeId = nodeId,
                        )
                    )
                }
                mutationNotifier.notifyLocalMutation()
                if (commit.needsHtmlEnrichment && feedRepository.hasBackgroundScope) {
                    feedRepository.launchWantToReadEnrichment(
                        itemId = commit.result.entryId,
                        url = canonicalArxivAbstractUrl(resolvedItem.url) ?: resolvedItem.url,
                        hasUserTitleOverride = true,
                        pdfInputStream = null,
                    )
                }
                commit.result
            }
        }

    private suspend fun pollBoardBestEffort(board: BoardEntity, peerId: String) {
        LocalBoardPoller.pollBoard(
                dao = dao,
                publicWebFetcher = publicWebFetcher,
                board = board,
                localPeerId = peerId,
                adapterRegistry = boardAdapterRegistry,
                writeLock = database.writeLock,
            )
            .onFailure { err ->
                RocheLog.warn(
                    BOARD_LOG_TAG,
                    "Initial poll failed for board ${board.sourceUrl}",
                    err,
                )
            }
    }

    private suspend fun loadBoardSummaryFromDao(boardId: String): BoardSummary? {
        val board = dao.getBoardById(boardId) ?: return null
        val items = dao.getBoardItemsForBoard(boardId)
        val statesByExtId = dao.getBoardItemStatesForBoard(boardId).associateBy { it.externalId }
        val dedupKeys = items.map { item ->
            BoardDedupKey(board.adapterType, item.url, item.externalId)
        }
        val dedup = loadScopedBoardDedupLookup(dao, dedupKeys)
        val projected = items.map { item ->
            projectBoardItemView(
                board = board,
                item = item,
                state = statesByExtId[item.externalId],
                dedup = dedup,
            )
        }
        return buildBoardSummary(board, projected)
    }
}

private const val BOARD_LOG_TAG = "BoardRepository"
private const val OFFLINE_BOARD_REFRESH_ERROR = "Offline — connect to refresh boards"

internal fun missingBoardError(boardId: String): Nothing = error("Board not found: $boardId")
