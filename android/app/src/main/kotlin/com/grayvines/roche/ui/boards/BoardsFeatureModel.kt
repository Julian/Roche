package com.grayvines.roche.ui.boards

import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.deterministicBoardId
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.BoardRepository
import com.grayvines.roche.data.RepositorySnapshot
import com.grayvines.roche.data.boards.BOARD_DEFAULT_PAGE_SIZE
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardPageResult
import com.grayvines.roche.data.boards.BoardPromoteAction
import com.grayvines.roche.data.boards.BoardReaderContent
import com.grayvines.roche.data.boards.HackerNewsSection
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.RocheNavKey
import com.grayvines.roche.ui.shell.SNACKBAR_TITLE_LIMIT
import com.grayvines.roche.ui.shell.UndoActionEvent
import com.grayvines.roche.ui.shell.UndoActionKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal data class BoardsFeatureState(
    val selectedBoardId: String? = null,
    val streamFilter: BoardStreamFilter = BoardStreamFilter.ACTIVE,
    val filterQuery: String = "",
    val creatingBoardKeys: Set<String> = emptySet(),
    val refreshingBoardIds: Set<String> = emptySet(),
    val paginationByBoardId: Map<String, BoardPaginationState> = emptyMap(),
    val selectedReaderBoardId: String? = null,
    val selectedReaderExternalId: String? = null,
    val readerState: BoardReaderUiState? = null,
    val retainedBoardReader: RetainedBoardReaderEntry? = null,
)

internal class BoardsFeatureModel(
    private val scope: CoroutineScope,
    private val boardRepository: BoardRepository,
    private val catalog: CatalogStore,
    private val latestSnapshot: () -> RepositorySnapshot?,
    private val onCloseBoardContext: (boardId: String, externalId: String) -> Unit = { _, _ -> },
    private val onCloseDeletedBoardModals: (boardId: String) -> Unit = {},
    private val onCloseAddBoardSheet: () -> Unit = {},
    private val onCloseEditBoardSheetIfMatching: (boardId: String) -> Unit = {},
    private val onCloseBoardReader: () -> Unit = {},
    private val onCloseBoardReaderIfBoardMatches: (boardId: String) -> Unit = {},
    private val onShowStatusMessage: (String) -> Unit = {},
    private val onShowUndoAction: (UndoActionEvent) -> Unit = {},
    private val onOpenRankSession:
        suspend (collectionIdOrSlug: String, focusEntryId: String) -> Boolean =
        { _, _ ->
            false
        },
    initialState: BoardsFeatureState = BoardsFeatureState(),
) {
    private val _state = MutableStateFlow(initialState)
    val state: StateFlow<BoardsFeatureState> = _state.asStateFlow()

    private var readerLoadJob: Job? = null

    fun handleUiAction(action: MainAction.BoardUi) {
        when (action) {
            is MainAction.SelectBoard -> selectBoard(action.boardId)
            is MainAction.SelectBoardStreamFilter ->
                _state.update { it.copy(streamFilter = action.filter) }
            is MainAction.UpdateBoardFilterQuery ->
                _state.update { it.copy(filterQuery = action.query) }
            is MainAction.OpenBoardReader -> openBoardReader(action)
            MainAction.CloseBoardReader -> closeBoardReader()
            else -> Unit
        }
    }

    private fun selectBoard(boardId: String) {
        _state.update {
            it.copy(
                selectedBoardId = boardId,
                streamFilter = BoardStreamFilter.ACTIVE,
                filterQuery = "",
            )
        }
    }

    private fun openBoardReader(action: MainAction.OpenBoardReader) {
        loadBoardReader(
            boardId = action.boardId,
            externalId = action.externalId,
            fallbackItem = action.item,
            forceRefresh = false,
            openSelection = true,
        )
    }

    private fun closeBoardReader() {
        cancelBoardReaderLoad()
        clearBoardReaderState()
    }

    fun clearBoardReaderState() {
        val snap = latestSnapshot()
        _state.update { current ->
            val retained = snapshotRetainedBoardReader(current, snap) ?: current.retainedBoardReader
            current.copy(
                selectedReaderBoardId = null,
                selectedReaderExternalId = null,
                readerState = null,
                retainedBoardReader = retained,
            )
        }
    }

    fun pruneMissingBoardSelection(missingBoardId: String?, missingBoardReaderId: String?) {
        if (
            missingBoardReaderId != null &&
                _state.value.selectedReaderBoardId == missingBoardReaderId
        ) {
            cancelBoardReaderLoad()
        }
        _state.update { current ->
            applyPrunedBoardSelection(current, missingBoardId, missingBoardReaderId)
        }
    }

    fun restoreDismissedBoardItem(boardId: String, externalId: String) {
        _state.update { current ->
            patchBoardItemInState(current, boardId, externalId) {
                it.copy(dismissedAt = null, isDismissedInFeed = false)
            }
        }
    }

    fun loadBoardReader(
        boardId: String,
        externalId: String,
        fallbackItem: BoardItemView?,
        forceRefresh: Boolean = false,
        openSelection: Boolean = false,
    ) {
        readerLoadJob?.cancel()
        val resolvedFallback = fallbackItem ?: resolveCurrentItem(boardId, externalId, null)
        val snap = if (openSelection) latestSnapshot() else null
        _state.update { current ->
            val base =
                if (openSelection) {
                    applyOpenBoardReaderSelection(current, snap, boardId, externalId)
                } else {
                    current
                }
            markBoardReaderLoading(base, boardId, externalId, resolvedFallback)
        }
        readerLoadJob = scope.launch {
            val result =
                boardRepository.loadBoardItemReader(
                    boardId = boardId,
                    externalId = externalId,
                    fallbackItem = resolvedFallback,
                    forceRefresh = forceRefresh,
                )
            _state.update { current ->
                applyBoardReaderLoadResult(current, boardId, externalId, result)
            }
        }
    }

    fun cancelBoardReaderLoad() {
        readerLoadJob?.cancel()
        readerLoadJob = null
    }

    suspend fun execute(action: MainAction.BoardMutation) {
        when (action) {
            is MainAction.CreateBoard -> performCreateBoard(action)
            is MainAction.UpdateBoard -> performUpdateBoard(action)
            is MainAction.DeleteBoard -> performDeleteBoard(action.boardId)
            is MainAction.RefreshBoard -> performRefreshBoard(action.boardId)
            MainAction.RefreshAllBoards -> performRefreshAllBoards()
            is MainAction.LoadMoreBoardItems -> performLoadMore(action.boardId)
            else -> executeItemMutation(action)
        }
    }

    private suspend fun executeItemMutation(action: MainAction.BoardMutation) {
        when (action) {
            is MainAction.MarkBoardItemSeen ->
                boardRepository.markBoardItemSeen(action.boardId, action.externalId)
            is MainAction.DismissBoardItem -> performDismissItem(action)
            is MainAction.UndismissBoardItem ->
                performUndismissItem(action.boardId, action.externalId, action.itemUrl)
            is MainAction.ToggleBoardItemStar -> performToggleStar(action)
            is MainAction.ToggleBoardItemQueue -> performToggleQueue(action)
            is MainAction.FinishBoardItem -> performFinishItem(action)
            is MainAction.UnfinishBoardItem -> performUnfinishItem(action)
            is MainAction.PromoteBoardItemToList -> performPromoteToList(action)
            is MainAction.RetryLoadBoardReader ->
                loadBoardReader(
                    boardId = action.boardId,
                    externalId = action.externalId,
                    fallbackItem = action.item,
                    forceRefresh = true,
                )
            else -> Unit
        }
    }

    private suspend fun performCreateBoard(action: MainAction.CreateBoard) {
        val creationKey = boardCreationKey(action.adapterType, action.sectionOrUrl)
        if (creationKey in _state.value.creatingBoardKeys) return
        val predictedBoardId = predictBoardId(action.adapterType, action.sectionOrUrl)
        onCloseAddBoardSheet()
        _state.update { current ->
            current.copy(
                creatingBoardKeys = current.creatingBoardKeys + creationKey,
                refreshingBoardIds =
                    predictedBoardId?.let { id -> current.refreshingBoardIds + id }
                        ?: current.refreshingBoardIds,
            )
        }
        try {
            boardRepository
                .createBoard(
                    adapterType = action.adapterType,
                    sectionOrUrl = action.sectionOrUrl,
                    title = action.title,
                    pollInterval = action.pollInterval,
                )
                .onSuccess { board ->
                    _state.update { current ->
                        current.copy(
                            selectedBoardId = board.id,
                            streamFilter = BoardStreamFilter.ACTIVE,
                            filterQuery = "",
                            paginationByBoardId = current.paginationByBoardId - board.id,
                        )
                    }
                    onShowStatusMessage(
                        "Added \"${stripInlineMathDelimiters(board.title).take(SNACKBAR_TITLE_LIMIT)}\""
                    )
                }
                .onFailure { err ->
                    onShowStatusMessage("Could not add board (${err.message ?: "invalid source"})")
                }
        } finally {
            _state.update { current ->
                current.copy(
                    creatingBoardKeys = current.creatingBoardKeys - creationKey,
                    refreshingBoardIds =
                        predictedBoardId?.let { id -> current.refreshingBoardIds - id }
                            ?: current.refreshingBoardIds,
                )
            }
        }
    }

    private fun predictBoardId(adapterType: BoardAdapterType, sectionOrUrl: String): String? =
        if (adapterType == BoardAdapterType.HACKER_NEWS) {
            HackerNewsSection.fromSectionOrUrl(sectionOrUrl)?.let { section ->
                deterministicBoardId(adapterType.wireValue, section.sourceKey)
            }
        } else {
            null
        }

    private suspend fun performUpdateBoard(action: MainAction.UpdateBoard) {
        boardRepository
            .updateBoard(
                boardId = action.boardId,
                title = action.title,
                pollInterval = action.pollInterval,
                isActive = action.isActive,
                orderMode = action.orderMode,
            )
            .onSuccess { updated ->
                onCloseEditBoardSheetIfMatching(action.boardId)
                if (action.orderMode != null) {
                    _state.update { current ->
                        current.copy(
                            paginationByBoardId = current.paginationByBoardId - action.boardId
                        )
                    }
                }
                val message =
                    when {
                        action.isActive == false ->
                            "Paused \"${updated.title.take(SNACKBAR_TITLE_LIMIT)}\""
                        action.isActive == true ->
                            "Resumed \"${updated.title.take(SNACKBAR_TITLE_LIMIT)}\""
                        else -> "Updated \"${updated.title.take(SNACKBAR_TITLE_LIMIT)}\""
                    }
                onShowStatusMessage(message)
            }
            .onFailure { err ->
                onShowStatusMessage("Board update failed (${err.message ?: "error"})")
            }
    }

    private suspend fun performDeleteBoard(boardId: String) {
        val snapBeforeDelete = latestSnapshot()
        boardRepository
            .deleteBoard(boardId)
            .onSuccess { deletedTitle ->
                if (_state.value.selectedReaderBoardId == boardId) {
                    cancelBoardReaderLoad()
                }
                _state.update { current ->
                    val retained =
                        if (current.selectedReaderBoardId == boardId) {
                            snapshotRetainedBoardReader(current, snapBeforeDelete)
                                ?: current.retainedBoardReader
                        } else {
                            current.retainedBoardReader
                        }
                    applyDeletedBoardState(current, boardId).copy(retainedBoardReader = retained)
                }
                onCloseBoardReaderIfBoardMatches(boardId)
                onCloseDeletedBoardModals(boardId)
                onShowStatusMessage("Deleted \"${deletedTitle.take(SNACKBAR_TITLE_LIMIT)}\"")
            }
            .onFailure { err ->
                onShowStatusMessage("Delete failed (${err.message ?: "error"})")
            }
    }

    private suspend fun performRefreshBoard(boardId: String) {
        if (boardId in _state.value.refreshingBoardIds) return
        _state.update { it.copy(refreshingBoardIds = it.refreshingBoardIds + boardId) }
        try {
            boardRepository
                .refreshBoard(boardId)
                .onSuccess { count ->
                    _state.update { current ->
                        current.copy(paginationByBoardId = current.paginationByBoardId - boardId)
                    }
                    val noun = if (count == 1) "story" else "stories"
                    onShowStatusMessage("Refreshed board · $count $noun")
                }
                .onFailure { err ->
                    onShowStatusMessage("Refresh failed (${err.message ?: "unreachable"})")
                }
        } finally {
            _state.update { it.copy(refreshingBoardIds = it.refreshingBoardIds - boardId) }
        }
    }

    private suspend fun performRefreshAllBoards() {
        boardRepository
            .refreshAllBoards()
            .onSuccess { polled ->
                _state.update { current -> current.copy(paginationByBoardId = emptyMap()) }
                val msg =
                    if (polled == 0) {
                        "Boards are up to date"
                    } else {
                        val noun = if (polled == 1) "board" else "boards"
                        "Refreshed $polled $noun"
                    }
                onShowStatusMessage(msg)
            }
            .onFailure { err ->
                onShowStatusMessage("Refresh failed (${err.message ?: "unreachable"})")
            }
    }

    private suspend fun performLoadMore(boardId: String) {
        val pag = _state.value.paginationByBoardId[boardId] ?: BoardPaginationState()
        if (pag.isLoadingMore) return
        val buffered = latestSnapshot()?.boardItems?.get(boardId).orEmpty()
        val stream =
            computeVisibleBoardStream(
                bufferedItems = buffered,
                pagination = pag,
                filter = BoardStreamFilter.ACTIVE,
                filterQuery = "",
            )
        if (stream.hasMoreLocalBuffer) {
            _state.update { state ->
                val curPag = state.paginationByBoardId[boardId] ?: BoardPaginationState()
                val updated =
                    curPag.copy(
                        displayLimit = curPag.displayLimit + BOARD_DEFAULT_PAGE_SIZE,
                        loadMoreError = null,
                    )
                state.copy(paginationByBoardId = state.paginationByBoardId + (boardId to updated))
            }
            return
        }
        if (pag.liveExhausted) return
        fetchNextLivePage(boardId = boardId, buffered = buffered, pag = pag)
    }

    private suspend fun fetchNextLivePage(
        boardId: String,
        buffered: List<BoardItemView>,
        pag: BoardPaginationState,
    ) {
        val offset = pag.nextLiveOffset ?: buffered.size
        _state.update { state ->
            val curPag = state.paginationByBoardId[boardId] ?: BoardPaginationState()
            state.copy(
                paginationByBoardId =
                    state.paginationByBoardId +
                        (boardId to curPag.copy(isLoadingMore = true, loadMoreError = null))
            )
        }
        boardRepository
            .fetchLiveBoardPage(boardId = boardId, offset = offset, limit = BOARD_DEFAULT_PAGE_SIZE)
            .onSuccess { page ->
                _state.update { state -> applyLivePageSuccess(state, boardId, buffered, page) }
            }
            .onFailure { err ->
                _state.update { state ->
                    val curPag = state.paginationByBoardId[boardId] ?: BoardPaginationState()
                    val updated =
                        curPag.copy(
                            isLoadingMore = false,
                            loadMoreError = err.message ?: "Could not load more stories",
                        )
                    state.copy(
                        paginationByBoardId = state.paginationByBoardId + (boardId to updated)
                    )
                }
            }
    }

    private suspend fun performDismissItem(action: MainAction.DismissBoardItem) {
        val effectiveUrl =
            action.itemUrl ?: resolveCurrentItem(action.boardId, action.externalId, null)?.url
        boardRepository.dismissBoardItem(action.boardId, action.externalId, effectiveUrl)
        val dismissedIso = nowUtcIso()
        val closingReader =
            action.closeReaderIfOpen &&
                _state.value.selectedReaderBoardId == action.boardId &&
                _state.value.selectedReaderExternalId == action.externalId
        if (closingReader) {
            cancelBoardReaderLoad()
        }
        val snap = latestSnapshot()
        _state.update { current ->
            val patched =
                patchBoardItemInState(current, action.boardId, action.externalId) {
                    it.copy(dismissedAt = dismissedIso)
                }
            if (closingReader) {
                val retained =
                    snapshotRetainedBoardReader(patched, snap) ?: patched.retainedBoardReader
                patched.copy(
                    selectedReaderBoardId = null,
                    selectedReaderExternalId = null,
                    readerState = null,
                    retainedBoardReader = retained,
                )
            } else {
                patched
            }
        }
        if (closingReader) {
            onCloseBoardReader()
        }
        onCloseBoardContext(action.boardId, action.externalId)
        onShowUndoAction(
            UndoActionEvent(
                message =
                    "Dismissed \"${stripInlineMathDelimiters(action.title).take(SNACKBAR_TITLE_LIMIT)}\"",
                kind =
                    UndoActionKind.RestoreBoardDismiss(
                        boardId = action.boardId,
                        externalId = action.externalId,
                        itemUrl = effectiveUrl,
                    ),
            )
        )
    }

    private suspend fun performUndismissItem(
        boardId: String,
        externalId: String,
        itemUrl: String? = null,
    ) {
        val effectiveUrl = itemUrl ?: resolveCurrentItem(boardId, externalId, null)?.url
        boardRepository.undismissBoardItem(boardId, externalId, effectiveUrl)
        restoreDismissedBoardItem(boardId, externalId)
        onCloseBoardContext(boardId, externalId)
        onShowStatusMessage("Restored story")
    }

    private suspend fun performToggleStar(action: MainAction.ToggleBoardItemStar) {
        val item = resolveCurrentItem(action.boardId, action.externalId, action.item)
        val linkedId = item?.linkedEntryId
        if (item?.isStarred == true && linkedId != null) {
            runSuspendCatching { catalog.removeCollectionEntry(STARRED_COLLECTION_ID, linkedId) }
                .onSuccess {
                    patchTrackedBoardItem(action.boardId, action.externalId, closeContext = true) {
                        it.copy(isStarred = false)
                    }
                    onShowStatusMessage("Removed star")
                }
                .onFailure { err ->
                    onShowStatusMessage("Could not remove star (${err.message ?: "error"})")
                }
            return
        }
        boardRepository
            .promoteBoardItem(
                boardId = action.boardId,
                externalId = action.externalId,
                action = BoardPromoteAction.STAR,
                fallbackItem = item,
                extractedHtml = action.extractedHtml,
            )
            .onSuccess { res ->
                patchTrackedBoardItem(action.boardId, action.externalId, closeContext = true) {
                    it.copy(linkedEntryId = res.entryId, isStarred = true)
                }
                onShowStatusMessage("Starred")
            }
            .onFailure { err ->
                onShowStatusMessage("Could not star story (${err.message ?: "error"})")
            }
    }

    private suspend fun performToggleQueue(action: MainAction.ToggleBoardItemQueue) {
        val item = resolveCurrentItem(action.boardId, action.externalId, action.item)
        val linkedId = item?.linkedEntryId
        if (item?.isInQueue == true && linkedId != null) {
            runSuspendCatching { removeBoardEntryFromWants(catalog, linkedId) }
                .onSuccess {
                    patchTrackedBoardItem(action.boardId, action.externalId, closeContext = true) {
                        it.copy(isInQueue = false)
                    }
                    onShowStatusMessage("Removed from Queue")
                }
                .onFailure { err ->
                    onShowStatusMessage("Could not remove from Queue (${err.message ?: "error"})")
                }
            return
        }
        boardRepository
            .promoteBoardItem(
                boardId = action.boardId,
                externalId = action.externalId,
                action = BoardPromoteAction.QUEUE,
                fallbackItem = item,
                extractedHtml = action.extractedHtml,
            )
            .onSuccess { res ->
                patchTrackedBoardItem(action.boardId, action.externalId, closeContext = true) {
                    it.copy(linkedEntryId = res.entryId, isInQueue = true)
                }
                onShowStatusMessage("Added to ${res.queueTitle ?: "Queue"}")
            }
            .onFailure { err ->
                onShowStatusMessage("Could not queue story (${err.message ?: "error"})")
            }
    }

    private suspend fun performFinishItem(action: MainAction.FinishBoardItem) {
        val item = resolveCurrentItem(action.boardId, action.externalId, action.item)
        if (item?.isFinished == true) {
            if (action.rankImmediately) {
                item.linkedEntryId?.let { id ->
                    openBoardRankSessionForEntry(
                        catalog,
                        id,
                        true,
                        onOpenRankSession,
                        onShowStatusMessage,
                    )
                }
            }
            return
        }
        boardRepository
            .promoteBoardItem(
                boardId = action.boardId,
                externalId = action.externalId,
                action = BoardPromoteAction.FINISH,
                fallbackItem = item,
                extractedHtml = action.extractedHtml,
            )
            .onSuccess { res ->
                patchTrackedBoardItem(action.boardId, action.externalId, closeContext = true) {
                    it.copy(linkedEntryId = res.entryId, isFinished = true, isInQueue = false)
                }
                if (action.rankImmediately) {
                    openBoardRankSessionForEntry(
                        catalog,
                        res.entryId,
                        false,
                        onOpenRankSession,
                        onShowStatusMessage,
                    )
                } else if (!action.silent) {
                    onShowStatusMessage("Marked finished · Saved to Diary")
                }
            }
            .onFailure { err ->
                if (!action.silent) {
                    onShowStatusMessage("Could not finish story (${err.message ?: "error"})")
                }
            }
    }

    private suspend fun performUnfinishItem(action: MainAction.UnfinishBoardItem) {
        boardRepository
            .unfinishBoardItem(action.boardId, action.externalId, action.entryId)
            .onSuccess {
                patchTrackedBoardItem(action.boardId, action.externalId, closeContext = true) {
                    it.copy(isFinished = false)
                }
                onShowStatusMessage("Undid Finished")
            }
            .onFailure { err ->
                onShowStatusMessage("Could not undo finish (${err.message ?: "error"})")
            }
    }

    private suspend fun performPromoteToList(action: MainAction.PromoteBoardItemToList) {
        val item = resolveCurrentItem(action.boardId, action.externalId, action.item)
        boardRepository
            .promoteBoardItem(
                boardId = action.boardId,
                externalId = action.externalId,
                action = BoardPromoteAction.LIST,
                fallbackItem = item,
                extractedHtml = action.extractedHtml,
                listId = action.listId,
            )
            .onSuccess { res ->
                patchTrackedBoardItem(action.boardId, action.externalId, closeContext = true) {
                    it.copy(linkedEntryId = res.entryId)
                }
                onShowStatusMessage("Added to \"${action.listTitle.take(SNACKBAR_TITLE_LIMIT)}\"")
            }
            .onFailure { err ->
                onShowStatusMessage("Could not add to list (${err.message ?: "error"})")
            }
    }

    private fun resolveCurrentItem(
        boardId: String,
        externalId: String,
        fallback: BoardItemView?,
    ): BoardItemView? =
        resolveCurrentBoardItemInState(
            snapshot = latestSnapshot(),
            boardState = _state.value,
            boardId = boardId,
            externalId = externalId,
            fallback = fallback,
        )

    private fun patchTrackedBoardItem(
        boardId: String,
        externalId: String,
        closeContext: Boolean = false,
        transform: (BoardItemView) -> BoardItemView,
    ) {
        _state.update { current -> patchBoardItemInState(current, boardId, externalId, transform) }
        if (closeContext) {
            onCloseBoardContext(boardId, externalId)
        }
    }
}

internal fun applyPrunedBoardSelection(
    current: BoardsFeatureState,
    missingBoardId: String?,
    missingBoardReaderId: String?,
): BoardsFeatureState {
    val prunedBoard =
        if (missingBoardId != null && current.selectedBoardId == missingBoardId) {
            current.copy(selectedBoardId = null)
        } else {
            current
        }
    return if (
        missingBoardReaderId != null && prunedBoard.selectedReaderBoardId == missingBoardReaderId
    ) {
        prunedBoard.copy(
            selectedReaderBoardId = null,
            selectedReaderExternalId = null,
            readerState = null,
        )
    } else {
        prunedBoard
    }
}

internal fun applyDeletedBoardState(
    current: BoardsFeatureState,
    boardId: String,
): BoardsFeatureState {
    val closingReader = current.selectedReaderBoardId == boardId
    return current.copy(
        selectedBoardId = current.selectedBoardId.takeUnless { it == boardId },
        paginationByBoardId = current.paginationByBoardId - boardId,
        selectedReaderBoardId = if (closingReader) null else current.selectedReaderBoardId,
        selectedReaderExternalId = if (closingReader) null else current.selectedReaderExternalId,
        readerState = if (closingReader) null else current.readerState,
    )
}

internal fun applyLivePageSuccess(
    state: BoardsFeatureState,
    boardId: String,
    buffered: List<BoardItemView>,
    page: BoardPageResult,
): BoardsFeatureState {
    val curPag = state.paginationByBoardId[boardId] ?: BoardPaginationState()
    val existingIds =
        (buffered.map { it.externalId } + curPag.ephemeralItems.map { it.externalId }).toHashSet()
    val appended = curPag.ephemeralItems + page.items.filter { it.externalId !in existingIds }
    val updated =
        curPag.copy(
            displayLimit = curPag.displayLimit + BOARD_DEFAULT_PAGE_SIZE,
            ephemeralItems = appended,
            nextLiveOffset = page.nextOffset,
            liveExhausted = !page.hasMore,
            isLoadingMore = false,
            loadMoreError = null,
        )
    return state.copy(paginationByBoardId = state.paginationByBoardId + (boardId to updated))
}

internal fun markBoardReaderLoading(
    current: BoardsFeatureState,
    boardId: String,
    externalId: String,
    resolvedFallback: BoardItemView?,
): BoardsFeatureState {
    val isActive =
        current.selectedReaderBoardId == boardId && current.selectedReaderExternalId == externalId
    if (!isActive) return current
    val matchingPrev =
        current.readerState?.takeIf { it.boardId == boardId && it.externalId == externalId }
    val existingContent = matchingPrev?.content
    return current.copy(
        readerState =
            BoardReaderUiState(
                boardId = boardId,
                externalId = externalId,
                initialItem = resolvedFallback ?: matchingPrev?.initialItem,
                content = existingContent,
                isLoading = true,
                errorMessage = null,
            )
    )
}

internal fun applyBoardReaderLoadResult(
    current: BoardsFeatureState,
    boardId: String,
    externalId: String,
    result: Result<BoardReaderContent>,
): BoardsFeatureState {
    val isActive =
        current.selectedReaderBoardId == boardId && current.selectedReaderExternalId == externalId
    if (!isActive) return current
    val prev = current.readerState ?: BoardReaderUiState(boardId = boardId, externalId = externalId)
    val nextState =
        result.fold(
            onSuccess = { loaded ->
                prev.copy(
                    initialItem = loaded.item,
                    content = loaded,
                    isLoading = false,
                    errorMessage = null,
                )
            },
            onFailure = { err ->
                prev.copy(
                    isLoading = false,
                    errorMessage = err.message ?: "Could not load article",
                )
            },
        )
    return current.copy(readerState = nextState)
}

internal fun applyOpenBoardReaderSelection(
    current: BoardsFeatureState,
    snapshot: RepositorySnapshot?,
    boardId: String,
    externalId: String,
): BoardsFeatureState {
    val switchingStory =
        current.readerState != null &&
            (current.selectedReaderBoardId != boardId ||
                current.selectedReaderExternalId != externalId)
    val retained =
        when {
            switchingStory ->
                snapshotRetainedBoardReader(current, snapshot) ?: current.retainedBoardReader
            current.retainedBoardReader?.key == RocheNavKey.BoardReader(boardId, externalId) -> null
            else -> current.retainedBoardReader
        }
    return current.copy(
        selectedBoardId = boardId,
        selectedReaderBoardId = boardId,
        selectedReaderExternalId = externalId,
        retainedBoardReader = retained,
    )
}

internal fun snapshotRetainedBoardReader(
    current: BoardsFeatureState,
    snapshot: RepositorySnapshot?,
): RetainedBoardReaderEntry? {
    val reader = current.readerState ?: return null
    val key = RocheNavKey.BoardReader(reader.boardId, reader.externalId)
    val board = snapshot?.boards?.firstOrNull { it.id == reader.boardId }
    val item =
        resolveCurrentBoardItemInState(
            snapshot = snapshot,
            boardState = current,
            boardId = reader.boardId,
            externalId = reader.externalId,
            fallback = reader.initialItem,
        )
    return RetainedBoardReaderEntry(key = key, board = board, item = item, readerState = reader)
}

internal fun resolveCurrentBoardItemInState(
    snapshot: RepositorySnapshot?,
    boardState: BoardsFeatureState,
    boardId: String,
    externalId: String,
    fallback: BoardItemView?,
): BoardItemView? {
    val fromSnap = snapshot?.boardItems?.get(boardId)?.firstOrNull { it.externalId == externalId }
    if (fromSnap != null) return fromSnap
    val fromEphemeral =
        boardState.paginationByBoardId[boardId]?.ephemeralItems?.firstOrNull {
            it.externalId == externalId
        }
    if (fromEphemeral != null) return fromEphemeral
    val fromReader =
        boardState.readerState
            ?.takeIf { it.boardId == boardId && it.externalId == externalId }
            ?.let { it.content?.item ?: it.initialItem }
    return fromReader ?: fallback
}

internal fun patchBoardItemInState(
    current: BoardsFeatureState,
    boardId: String,
    externalId: String,
    transform: (BoardItemView) -> BoardItemView,
): BoardsFeatureState {
    val nextPagMap =
        current.paginationByBoardId[boardId]?.let { pag ->
            if (pag.ephemeralItems.any { it.externalId == externalId }) {
                val updatedEphemeral =
                    pag.ephemeralItems.map { item ->
                        if (item.externalId == externalId) transform(item) else item
                    }
                current.paginationByBoardId +
                    (boardId to pag.copy(ephemeralItems = updatedEphemeral))
            } else {
                current.paginationByBoardId
            }
        } ?: current.paginationByBoardId
    val nextReader =
        current.readerState?.let { reader ->
            if (reader.boardId == boardId && reader.externalId == externalId) {
                val updatedInitial = reader.initialItem?.let(transform)
                val updatedContent =
                    reader.content?.let { content ->
                        val nextItem = transform(content.item)
                        content.copy(
                            item = nextItem,
                            linkedEntryId = nextItem.linkedEntryId ?: content.linkedEntryId,
                        )
                    }
                reader.copy(initialItem = updatedInitial, content = updatedContent)
            } else {
                reader
            }
        }
    return current.copy(paginationByBoardId = nextPagMap, readerState = nextReader)
}

internal suspend fun removeBoardEntryFromWants(catalog: CatalogStore, entryId: String) {
    val matchingCols = catalog.findWantCollectionsForEntry(entryId)
    val targets = matchingCols.ifEmpty { listOf(WANT_TO_READ_COLLECTION_ID) }
    for (colId in targets) {
        catalog.removeCollectionEntry(colId, entryId)
    }
}

internal suspend fun openBoardRankSessionForEntry(
    catalog: CatalogStore,
    entryId: String,
    alreadyFinished: Boolean,
    onOpenRankSession: suspend (String, String) -> Boolean,
    onShowStatusMessage: (String) -> Unit,
) {
    val slug = catalog.resolveEntrySystemListSlug(entryId) ?: EntryKind.ARTICLE.systemListSlug
    val opened = onOpenRankSession(slug, entryId)
    if (!opened) {
        val msg =
            if (alreadyFinished) {
                "Need at least 2 entries in this list to compare"
            } else {
                "Logged to Diary (rank #1 — log at least 2 items to compare)"
            }
        onShowStatusMessage(msg)
    }
}
