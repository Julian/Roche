package com.grayvines.roche.ui.boards

import com.grayvines.roche.core.KeyedMutexMap
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.BoardRepository
import com.grayvines.roche.data.BoardRevisionStamp
import com.grayvines.roche.data.DomainStreams
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardSummary
import com.grayvines.roche.data.boards.ProjectedBoardsSnapshot
import com.grayvines.roche.data.computeRequiredBoardStamp
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.SNACKBAR_TITLE_LIMIT
import com.grayvines.roche.ui.shell.UndoActionEvent
import com.grayvines.roche.ui.shell.UndoActionKind
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

internal data class OptimisticBoardDismissPatch(val dismissedAt: String?) {
    val isDismissed: Boolean
        get() = dismissedAt != null

    fun applyTo(item: BoardItemView): BoardItemView =
        if (dismissedAt != null) {
            item.copy(dismissedAt = dismissedAt)
        } else {
            item.copy(dismissedAt = null, isDismissedInFeed = false)
        }
}

internal class OptimisticBoardDismissCoordinator(
    private val itemLocks: KeyedMutexMap<Pair<String, String>>,
    private val domainStreams: DomainStreams?,
) {
    private val stateLock = Any()
    private var nextOpId = 0L
    private val inFlightCounts = HashMap<Pair<String, String>, Int>()
    private val latestOpIds = HashMap<Pair<String, String>, Long>()
    private val requiredStamps = HashMap<Pair<String, String>, BoardRevisionStamp>()
    private val _finishTick = MutableStateFlow(0L)
    val finishTick: StateFlow<Long> = _finishTick

    fun begin(key: Pair<String, String>): Long =
        synchronized(stateLock) {
            nextOpId += 1L
            val id = nextOpId
            inFlightCounts[key] = (inFlightCounts[key] ?: 0) + 1
            latestOpIds[key] = id
            requiredStamps.remove(key)
            id
        }

    suspend fun <T> withKeyLock(key: Pair<String, String>, block: suspend () -> T): T =
        itemLocks.withKeyLock(key) { block() }

    fun isCurrentTarget(key: Pair<String, String>, opId: Long): Boolean =
        synchronized(stateLock) { latestOpIds[key] == opId }

    fun hasPendingRequiredStamp(key: Pair<String, String>): Boolean =
        synchronized(stateLock) { requiredStamps[key]?.isZero == false }

    fun finish(
        key: Pair<String, String>,
        opId: Long,
        expectedPatch: OptimisticBoardDismissPatch,
        forceClear: Boolean,
        requiredStamp: BoardRevisionStamp,
        stateFlow: MutableStateFlow<BoardsFeatureState>,
    ) {
        val (remaining, wasLatestOp) =
            synchronized(stateLock) {
                recordFinishStateLocked(key, opId, forceClear, requiredStamp)
            }
        if (remaining == 0) {
            if (forceClear && wasLatestOp) {
                clearPatchIfIdle(key, expectedPatch, stateFlow)
            } else {
                _finishTick.update { it + 1L }
                reconcile(stateFlow)
            }
        }
    }

    private fun recordFinishStateLocked(
        key: Pair<String, String>,
        opId: Long,
        forceClear: Boolean,
        requiredStamp: BoardRevisionStamp,
    ): Pair<Int, Boolean> {
        val wasLatestOp = latestOpIds[key] == opId
        val next = ((inFlightCounts[key] ?: 1) - 1).coerceAtLeast(0)
        if (!forceClear && !requiredStamp.isZero) {
            val prev = requiredStamps[key]
            requiredStamps[key] = prev?.maxWith(requiredStamp) ?: requiredStamp
        }
        if (next == 0) {
            inFlightCounts.remove(key)
            latestOpIds.remove(key)
            if (forceClear && wasLatestOp) {
                requiredStamps.remove(key)
            } else if (key !in requiredStamps) {
                requiredStamps[key] = BoardRevisionStamp.ZERO
            }
        } else {
            inFlightCounts[key] = next
        }
        return next to wasLatestOp
    }

    fun reconcile(stateFlow: MutableStateFlow<BoardsFeatureState>) {
        val removedStamps = HashMap<Pair<String, String>, BoardRevisionStamp>()
        stateFlow.update { current ->
            removedStamps.clear()
            val patches = current.optimisticDismissByKey
            if (patches.isEmpty()) {
                current
            } else {
                collectSettledStamps(patches.keys, removedStamps)
                if (removedStamps.isEmpty()) {
                    current
                } else {
                    current.copy(optimisticDismissByKey = patches - removedStamps.keys)
                }
            }
        }
        if (removedStamps.isNotEmpty()) {
            synchronized(stateLock) {
                for ((key, stamp) in removedStamps) {
                    requiredStamps.remove(key, stamp)
                }
            }
        }
    }

    private fun collectSettledStamps(
        keys: Set<Pair<String, String>>,
        out: MutableMap<Pair<String, String>, BoardRevisionStamp>,
    ) {
        synchronized(stateLock) {
            for (key in keys) {
                val required = requiredStamps[key]
                val settled =
                    inFlightCounts[key] ?: 0 == 0 &&
                        required != null &&
                        (domainStreams == null ||
                            domainStreams.areActiveBoardSlicesHydratedAt(required))
                if (settled) {
                    out[key] = checkNotNull(required)
                }
            }
        }
    }

    private fun clearPatchIfIdle(
        key: Pair<String, String>,
        expectedPatch: OptimisticBoardDismissPatch,
        stateFlow: MutableStateFlow<BoardsFeatureState>,
    ) {
        stateFlow.update { current ->
            val canClear =
                synchronized(stateLock) {
                    inFlightCounts[key] ?: 0 == 0 &&
                        requiredStamps[key] == null &&
                        current.optimisticDismissByKey[key] == expectedPatch
                }
            if (canClear) {
                current.copy(optimisticDismissByKey = current.optimisticDismissByKey - key)
            } else {
                current
            }
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun observeSettledBoardDismissNarrow(
    boardsState: StateFlow<BoardsFeatureState>,
    domainStreams: DomainStreams,
    finishTick: StateFlow<Long>,
    onCheckSettlement: () -> Unit,
) {
    boardsState
        .map { it.optimisticDismissByKey.isNotEmpty() }
        .distinctUntilChanged()
        .flatMapLatest { hasOptimistic ->
            if (!hasOptimistic) {
                emptyFlow()
            } else {
                combine(domainStreams.hydrationRevision, finishTick) { hydration, tick ->
                    hydration to tick
                }
            }
        }
        .collect { onCheckSettlement() }
}

internal data class OptimisticBoardDismissEnv(
    val state: MutableStateFlow<BoardsFeatureState>,
    val coordinator: OptimisticBoardDismissCoordinator,
    val boardRepository: BoardRepository,
    val domainStreams: DomainStreams?,
    val latestBoards: () -> ProjectedBoardsSnapshot?,
    val resolveItemUrl: (boardId: String, externalId: String, explicitUrl: String?) -> String?,
    val cancelBoardReaderLoad: () -> Unit,
    val onCloseBoardReader: () -> Unit,
    val onCloseBoardContext: (boardId: String, externalId: String) -> Unit,
    val onShowStatusMessage: (String) -> Unit,
    val onShowCompletionMessage: (String, Long) -> Unit,
    val onClearStaleBoardUndo: (boardId: String, externalId: String) -> Unit,
    val currentMessageSequence: () -> Long,
    val onShowUndoAction: (UndoActionEvent) -> Unit,
)

internal fun prepareOptimisticBoardDismissOp(
    env: OptimisticBoardDismissEnv,
    action: MainAction.DismissBoardItem,
): suspend () -> Unit {
    val key = action.boardId to action.externalId
    val effectiveUrl = env.resolveItemUrl(action.boardId, action.externalId, action.itemUrl)
    val patch = OptimisticBoardDismissPatch(dismissedAt = nowUtcIso())
    val opId = env.coordinator.begin(key)
    applyOptimisticBoardDismissFrame1(env, action, key, patch, effectiveUrl)
    return { executeOptimisticBoardDismiss(env, action, key, opId, patch, effectiveUrl) }
}

private fun applyOptimisticBoardDismissFrame1(
    env: OptimisticBoardDismissEnv,
    action: MainAction.DismissBoardItem,
    key: Pair<String, String>,
    patch: OptimisticBoardDismissPatch,
    effectiveUrl: String?,
) {
    val closingReader =
        action.closeReaderIfOpen &&
            env.state.value.selectedReaderBoardId == action.boardId &&
            env.state.value.selectedReaderExternalId == action.externalId
    if (closingReader) {
        env.cancelBoardReaderLoad()
    }
    val snap = env.latestBoards()
    env.state.update { current ->
        val withPatch =
            current.copy(optimisticDismissByKey = current.optimisticDismissByKey + (key to patch))
        if (closingReader) {
            val retained =
                snapshotRetainedBoardReader(withPatch, snap) ?: withPatch.retainedBoardReader
            withPatch.copy(
                selectedReaderBoardId = null,
                selectedReaderExternalId = null,
                readerState = null,
                retainedBoardReader = retained,
            )
        } else {
            withPatch
        }
    }
    if (closingReader) {
        env.onCloseBoardReader()
    }
    env.onCloseBoardContext(action.boardId, action.externalId)
    env.onShowUndoAction(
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

private suspend fun executeOptimisticBoardDismiss(
    env: OptimisticBoardDismissEnv,
    action: MainAction.DismissBoardItem,
    key: Pair<String, String>,
    opId: Long,
    patch: OptimisticBoardDismissPatch,
    effectiveUrl: String?,
) {
    runLockedOptimisticBoardOp(env, key, opId, patch) {
        val dao = env.domainStreams?.dao
        val stampBefore = dao?.getRepositoryStamp()
        var forceClear = false
        var requiredStamp = BoardRevisionStamp.ZERO
        runSuspendCatching {
            val changed =
                env.boardRepository.dismissBoardItem(
                    boardId = action.boardId,
                    externalId = action.externalId,
                    itemUrl = effectiveUrl,
                )
            if (!changed) {
                val hasPrior = env.coordinator.hasPendingRequiredStamp(key)
                forceClear = !hasPrior
                if (!hasPrior) {
                    env.onClearStaleBoardUndo(action.boardId, action.externalId)
                }
            } else {
                if (dao != null && stampBefore != null) {
                    requiredStamp = computeRequiredBoardStamp(stampBefore, dao.getRepositoryStamp())
                }
                env.state.update { cur ->
                    patchBoardItemInState(cur, action.boardId, action.externalId, patch::applyTo)
                }
            }
        }
            .onFailure { err ->
                forceClear = true
                env.onClearStaleBoardUndo(action.boardId, action.externalId)
                env.onShowStatusMessage("Could not dismiss story (${err.message ?: "error"})")
            }
        forceClear to requiredStamp
    }
}

internal fun prepareOptimisticBoardUndismissOp(
    env: OptimisticBoardDismissEnv,
    boardId: String,
    externalId: String,
    itemUrl: String?,
): suspend () -> Unit {
    val key = boardId to externalId
    val effectiveUrl = env.resolveItemUrl(boardId, externalId, itemUrl)
    val patch = OptimisticBoardDismissPatch(dismissedAt = null)
    val opId = env.coordinator.begin(key)
    val startedSeq = env.currentMessageSequence()
    env.state.update { current ->
        current.copy(optimisticDismissByKey = current.optimisticDismissByKey + (key to patch))
    }
    env.onCloseBoardContext(boardId, externalId)
    return {
        executeOptimisticBoardUndismiss(
            env = env,
            boardId = boardId,
            externalId = externalId,
            key = key,
            opId = opId,
            startedSeq = startedSeq,
            patch = patch,
            effectiveUrl = effectiveUrl,
        )
    }
}

private suspend fun executeOptimisticBoardUndismiss(
    env: OptimisticBoardDismissEnv,
    boardId: String,
    externalId: String,
    key: Pair<String, String>,
    opId: Long,
    startedSeq: Long,
    patch: OptimisticBoardDismissPatch,
    effectiveUrl: String?,
) {
    runLockedOptimisticBoardOp(env, key, opId, patch) {
        val dao = env.domainStreams?.dao
        val stampBefore = dao?.getRepositoryStamp()
        var forceClear = false
        var requiredStamp = BoardRevisionStamp.ZERO
        runSuspendCatching {
            val changed =
                env.boardRepository.undismissBoardItem(
                    boardId = boardId,
                    externalId = externalId,
                    itemUrl = effectiveUrl,
                )
            if (!changed) {
                forceClear = !env.coordinator.hasPendingRequiredStamp(key)
            } else {
                if (dao != null && stampBefore != null) {
                    requiredStamp = computeRequiredBoardStamp(stampBefore, dao.getRepositoryStamp())
                }
                env.state.update { cur ->
                    patchBoardItemInState(cur, boardId, externalId, patch::applyTo)
                }
                if (env.coordinator.isCurrentTarget(key, opId)) {
                    env.onShowCompletionMessage("Restored story", startedSeq)
                }
            }
        }
            .onFailure { err ->
                forceClear = true
                env.onShowStatusMessage("Could not restore story (${err.message ?: "error"})")
            }
        forceClear to requiredStamp
    }
}

private suspend fun runLockedOptimisticBoardOp(
    env: OptimisticBoardDismissEnv,
    key: Pair<String, String>,
    opId: Long,
    expectedPatch: OptimisticBoardDismissPatch,
    body: suspend () -> Pair<Boolean, BoardRevisionStamp>,
) {
    var finished = false
    try {
        env.coordinator.withKeyLock(key) {
            var forceClear = true
            var requiredStamp = BoardRevisionStamp.ZERO
            try {
                val (fc, stamp) = body()
                forceClear = fc
                requiredStamp = stamp
            } finally {
                finished = true
                env.coordinator.finish(
                    key = key,
                    opId = opId,
                    expectedPatch = expectedPatch,
                    forceClear = forceClear,
                    requiredStamp = requiredStamp,
                    stateFlow = env.state,
                )
            }
        }
    } finally {
        if (!finished) {
            env.coordinator.finish(
                key = key,
                opId = opId,
                expectedPatch = expectedPatch,
                forceClear = true,
                requiredStamp = BoardRevisionStamp.ZERO,
                stateFlow = env.state,
            )
        }
    }
}

internal fun applyOptimisticBoardDismissToItems(
    boardItemsByBoardId: Map<String, List<BoardItemView>>,
    patches: Map<Pair<String, String>, OptimisticBoardDismissPatch>,
): Map<String, List<BoardItemView>> {
    if (patches.isEmpty() || boardItemsByBoardId.isEmpty()) return boardItemsByBoardId
    val affectedBoardIds = patches.keys.mapTo(HashSet()) { it.first }
    return boardItemsByBoardId.mapValues { (boardId, items) ->
        if (boardId !in affectedBoardIds) {
            items
        } else {
            items.map { item -> patches[boardId to item.externalId]?.applyTo(item) ?: item }
        }
    }
}

internal fun applyOptimisticBoardDismissToPagination(
    paginationByBoardId: Map<String, BoardPaginationState>,
    patches: Map<Pair<String, String>, OptimisticBoardDismissPatch>,
): Map<String, BoardPaginationState> {
    if (patches.isEmpty() || paginationByBoardId.isEmpty()) return paginationByBoardId
    val affectedBoardIds = patches.keys.mapTo(HashSet()) { it.first }
    return paginationByBoardId.mapValues { (boardId, pag) ->
        if (boardId !in affectedBoardIds || pag.ephemeralItems.isEmpty()) {
            pag
        } else {
            pag.copy(
                ephemeralItems =
                    pag.ephemeralItems.map { item ->
                        patches[boardId to item.externalId]?.applyTo(item) ?: item
                    }
            )
        }
    }
}

internal fun applyOptimisticBoardDismissToReader(
    reader: BoardReaderUiState?,
    patches: Map<Pair<String, String>, OptimisticBoardDismissPatch>,
): BoardReaderUiState? {
    if (reader == null || patches.isEmpty()) return reader
    val patch = patches[reader.boardId to reader.externalId] ?: return reader
    return reader.copy(
        initialItem = reader.initialItem?.let(patch::applyTo),
        content = reader.content?.let { it.copy(item = patch.applyTo(it.item)) },
    )
}

internal fun applyOptimisticBoardDismissToSummaries(
    boards: List<BoardSummary>,
    rawBoardItemsByBoardId: Map<String, List<BoardItemView>>,
    patches: Map<Pair<String, String>, OptimisticBoardDismissPatch>,
): List<BoardSummary> {
    if (patches.isEmpty() || boards.isEmpty()) return boards
    val affectedBoardIds = patches.keys.mapTo(HashSet()) { it.first }
    return boards.map { board ->
        if (board.id in affectedBoardIds) {
            applyPatchesToBoardSummary(board, rawBoardItemsByBoardId[board.id].orEmpty(), patches)
        } else {
            board
        }
    }
}

private fun applyPatchesToBoardSummary(
    board: BoardSummary,
    rawItems: List<BoardItemView>,
    patches: Map<Pair<String, String>, OptimisticBoardDismissPatch>,
): BoardSummary {
    var visibleDelta = 0
    var dismissedDelta = 0
    for (item in rawItems) {
        val patch = patches[board.id to item.externalId]
        if (patch != null && item.isDismissed != patch.isDismissed) {
            val delta = if (patch.isDismissed) 1 else -1
            visibleDelta -= delta
            dismissedDelta += delta
        }
    }
    return if (visibleDelta == 0 && dismissedDelta == 0) {
        board
    } else {
        board.copy(
            visibleItemCount = (board.visibleItemCount + visibleDelta).coerceAtLeast(0),
            dismissedItemCount = (board.dismissedItemCount + dismissedDelta).coerceAtLeast(0),
        )
    }
}
