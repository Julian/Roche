package com.grayvines.roche.ui.boards

import com.grayvines.roche.core.KeyedMutexMap
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.deterministicBoardId
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.BoardRepository
import com.grayvines.roche.data.DomainStreams
import com.grayvines.roche.data.boards.BOARD_DEFAULT_PAGE_SIZE
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardPageResult
import com.grayvines.roche.data.boards.BoardReaderContent
import com.grayvines.roche.data.boards.HackerNewsSection
import com.grayvines.roche.data.boards.ProjectedBoardsSnapshot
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
import kotlinx.coroutines.flow.first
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
    val optimisticDismissByKey: Map<Pair<String, String>, OptimisticBoardDismissPatch> = emptyMap(),
)

internal class BoardsFeatureModel(
    private val scope: CoroutineScope,
    private val boardRepository: BoardRepository,
    private val catalog: CatalogStore,
    private val latestBoards: () -> ProjectedBoardsSnapshot? = { null },
    private val domainStreams: DomainStreams? = null,
    private val onCloseBoardContext: (boardId: String, externalId: String) -> Unit = { _, _ -> },
    private val onCloseDeletedBoardModals: (boardId: String) -> Unit = {},
    private val onCloseAddBoardSheet: () -> Unit = {},
    private val onCloseEditBoardSheetIfMatching: (boardId: String) -> Unit = {},
    private val onCloseBoardReader: () -> Unit = {},
    private val onCloseBoardReaderIfBoardMatches: (boardId: String) -> Unit = {},
    private val onShowStatusMessage: (String) -> Unit = {},
    private val onShowCompletionMessage: (String, Long) -> Unit = { msg, _ ->
        onShowStatusMessage(msg)
    },
    private val onClearStaleBoardUndo: (boardId: String, externalId: String) -> Unit = { _, _ -> },
    private val currentMessageSequence: () -> Long = { 0L },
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

    private val activePromotionKeysLock = Any()
    private val activePromotionKeys = HashSet<Pair<String, String>>()
    private val inFlightPromotionCount = MutableStateFlow(0)
    private val itemLocks = KeyedMutexMap<Pair<String, String>>()
    private val dismissCoordinator = OptimisticBoardDismissCoordinator(itemLocks, domainStreams)
    private var readerLoadJob: Job? = null

    val dismissSettlementTick: StateFlow<Long>
        get() = dismissCoordinator.finishTick

    suspend fun awaitActivePromotionsForTest() {
        inFlightPromotionCount.first { it == 0 }
    }

    fun prepareOptimisticDismiss(action: MainAction.DismissBoardItem): suspend () -> Unit =
        prepareOptimisticBoardDismissOp(optimisticDismissEnv(), action)

    fun prepareOptimisticUndismiss(action: MainAction.UndismissBoardItem): suspend () -> Unit =
        prepareOptimisticBoardUndismissOp(
            env = optimisticDismissEnv(),
            boardId = action.boardId,
            externalId = action.externalId,
            itemUrl = action.itemUrl,
        )

    fun prepareOptimisticUndoDismiss(kind: UndoActionKind.RestoreBoardDismiss): suspend () -> Unit =
        prepareOptimisticBoardUndismissOp(
            env = optimisticDismissEnv(),
            boardId = kind.boardId,
            externalId = kind.externalId,
            itemUrl = kind.itemUrl,
        )

    fun reconcileOptimisticDismiss() {
        dismissCoordinator.reconcile(_state)
    }

    private fun optimisticDismissEnv(): OptimisticBoardDismissEnv =
        OptimisticBoardDismissEnv(
            state = _state,
            coordinator = dismissCoordinator,
            boardRepository = boardRepository,
            domainStreams = domainStreams,
            latestBoards = latestBoards,
            resolveItemUrl = { boardId, externalId, explicitUrl ->
                explicitUrl ?: resolveCurrentItem(boardId, externalId, null)?.url
            },
            cancelBoardReaderLoad = ::cancelBoardReaderLoad,
            onCloseBoardReader = onCloseBoardReader,
            onCloseBoardContext = onCloseBoardContext,
            onShowStatusMessage = onShowStatusMessage,
            onShowCompletionMessage = onShowCompletionMessage,
            onClearStaleBoardUndo = onClearStaleBoardUndo,
            currentMessageSequence = currentMessageSequence,
            onShowUndoAction = onShowUndoAction,
        )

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
        val snap = latestBoards()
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

    fun loadBoardReader(
        boardId: String,
        externalId: String,
        fallbackItem: BoardItemView?,
        forceRefresh: Boolean = false,
        openSelection: Boolean = false,
    ) {
        readerLoadJob?.cancel()
        val resolvedFallback = fallbackItem ?: resolveCurrentItem(boardId, externalId, null)
        val snap = if (openSelection) latestBoards() else null
        synchronized(activePromotionKeysLock) {
            _state.update { current ->
                val base =
                    if (openSelection) {
                        applyOpenBoardReaderSelection(current, snap, boardId, externalId)
                    } else {
                        current
                    }
                markBoardReaderLoading(
                    current = base,
                    boardId = boardId,
                    externalId = externalId,
                    resolvedFallback = resolvedFallback,
                    isPromoting = boardId to externalId in activePromotionKeys,
                )
            }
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
            is MainAction.ToggleBoardItemStar ->
                withItemPromotionGuard(action.boardId, action.externalId) { env ->
                    performToggleBoardItemStar(env, action)
                }
            is MainAction.ToggleBoardItemQueue ->
                withItemPromotionGuard(action.boardId, action.externalId) { env ->
                    performToggleBoardItemQueue(env, action)
                }
            is MainAction.FinishBoardItem ->
                withItemPromotionGuard(action.boardId, action.externalId) { env ->
                    performFinishBoardItem(env, action)
                }
            is MainAction.UnfinishBoardItem ->
                withItemPromotionGuard(action.boardId, action.externalId) { env ->
                    performUnfinishBoardItem(env, action)
                }
            is MainAction.PromoteBoardItemToList ->
                withItemPromotionGuard(action.boardId, action.externalId) { env ->
                    performPromoteBoardItemToList(env, action)
                }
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

    private fun syncReaderPromotingLocked(key: Pair<String, String>) {
        val isPromoting = key in activePromotionKeys
        _state.update { current -> syncReaderPromotingInState(current, key, isPromoting) }
    }

    private fun applyPromotionReleaseLocked(
        key: Pair<String, String>,
        patch: ((BoardItemView) -> BoardItemView)?,
    ) {
        _state.update { current ->
            val patched =
                if (patch != null) {
                    patchBoardItemInState(current, key.first, key.second, patch)
                } else {
                    current
                }
            syncReaderPromotingInState(patched, key, isPromoting = key in activePromotionKeys)
        }
    }

    private suspend fun withItemPromotionGuard(
        boardId: String,
        externalId: String,
        block: suspend (BoardItemPromoteEnv) -> Unit,
    ) {
        val key = boardId to externalId
        val acquired =
            synchronized(activePromotionKeysLock) {
                if (activePromotionKeys.add(key)) {
                    inFlightPromotionCount.update { it + 1 }
                    syncReaderPromotingLocked(key)
                    true
                } else {
                    false
                }
            }
        if (!acquired) return
        var released = false
        val finishGuard: (((BoardItemView) -> BoardItemView)?) -> Unit = { patch ->
            synchronized(activePromotionKeysLock) {
                if (!released) {
                    released = true
                    activePromotionKeys.remove(key)
                    applyPromotionReleaseLocked(key, patch)
                }
            }
        }
        try {
            itemLocks.withKeyLock(key) { block(promoteEnv(finishGuard)) }
        } finally {
            finishGuard(null)
            inFlightPromotionCount.update { it - 1 }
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
        val snapBeforeDelete = latestBoards()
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
        val buffered = latestBoards()?.boardItems?.get(boardId).orEmpty()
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
        prepareOptimisticDismiss(action).invoke()
    }

    private suspend fun performUndismissItem(
        boardId: String,
        externalId: String,
        itemUrl: String? = null,
    ) {
        prepareOptimisticBoardUndismissOp(
                env = optimisticDismissEnv(),
                boardId = boardId,
                externalId = externalId,
                itemUrl = itemUrl,
            )
            .invoke()
    }

    private fun promoteEnv(
        finishPromotionGuard: (((BoardItemView) -> BoardItemView)?) -> Unit
    ): BoardItemPromoteEnv =
        BoardItemPromoteEnv(
            boardRepository = boardRepository,
            catalog = catalog,
            resolveCurrentItem = ::resolveCurrentItem,
            patchTrackedBoardItem = ::patchTrackedBoardItem,
            finishPromotionGuard = finishPromotionGuard,
            onShowStatusMessage = onShowStatusMessage,
            onOpenRankSession = onOpenRankSession,
        )

    private fun resolveCurrentItem(
        boardId: String,
        externalId: String,
        fallback: BoardItemView?,
    ): BoardItemView? =
        resolveCurrentBoardItemInState(
            snapshot = latestBoards(),
            boardState = _state.value,
            boardId = boardId,
            externalId = externalId,
            fallback = fallback,
        )

    private fun patchTrackedBoardItem(
        boardId: String,
        externalId: String,
        transform: (BoardItemView) -> BoardItemView,
    ) {
        _state.update { current -> patchBoardItemInState(current, boardId, externalId, transform) }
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
    isPromoting: Boolean = false,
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
                isPromoting = isPromoting || matchingPrev?.isPromoting == true,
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
    snapshot: ProjectedBoardsSnapshot?,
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
    snapshot: ProjectedBoardsSnapshot?,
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
    snapshot: ProjectedBoardsSnapshot?,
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

internal fun syncReaderPromotingInState(
    current: BoardsFeatureState,
    key: Pair<String, String>,
    isPromoting: Boolean,
): BoardsFeatureState {
    val reader = current.readerState
    return if (reader != null && reader.boardId == key.first && reader.externalId == key.second) {
        current.copy(readerState = reader.copy(isPromoting = isPromoting))
    } else {
        current
    }
}

internal suspend fun openBoardRankSessionForEntry(
    catalog: CatalogStore,
    entryId: String,
    alreadyFinished: Boolean,
    onOpenRankSession: suspend (String, String) -> Boolean,
    onShowStatusMessage: (String) -> Unit,
    onBeforeStatusMessage: () -> Unit = {},
) {
    val slug = catalog.resolveEntrySystemListSlug(entryId) ?: EntryKind.ARTICLE.systemListSlug
    val opened = onOpenRankSession(slug, entryId)
    onBeforeStatusMessage()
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
