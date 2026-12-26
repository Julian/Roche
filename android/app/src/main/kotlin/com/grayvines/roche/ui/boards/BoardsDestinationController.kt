package com.grayvines.roche.ui.boards

import com.grayvines.roche.data.BoardRevisionStamp
import com.grayvines.roche.data.SLICE_KEY_BOARDS
import com.grayvines.roche.data.boards.ProjectedBoardsSnapshot
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.ui.shell.DestinationUiEnv
import com.grayvines.roche.ui.shell.RocheNavKey
import com.grayvines.roche.ui.shell.selectedBoardReader
import com.grayvines.roche.ui.shell.stateInTrackedDestination
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

private data class BoardsLoadedBundle(
    val projected: ProjectedBoardsSnapshot?,
    val featureState: BoardsFeatureState,
    val reconciledPagination: Map<String, BoardPaginationState>,
    val boardStamp: BoardRevisionStamp,
)

/**
 * Destination-scoped state holder for Boards & BoardReader. Subscribes to [DomainStreams.boards]
 * (`BoardSnapshotProjector`) ONLY while the Boards tab or BoardReader destination is active.
 */
internal class BoardsDestinationController(
    private val env: DestinationUiEnv,
    private val boardsFeature: BoardsFeatureModel,
) {
    private val projectedWithPaginationFlow =
        combine(
                env.domainStreams.boardsStamped
                    .map<
                        Pair<ProjectedBoardsSnapshot, BoardRevisionStamp>,
                        Pair<ProjectedBoardsSnapshot?, BoardRevisionStamp>,
                    > {
                        it.first to it.second
                    }
                    .onStart { emit(env.domainStreams.latestBoards to BoardRevisionStamp.ZERO) }
                    .distinctUntilChanged(),
                boardsFeature.state,
            ) { (projected, boardStamp), featureState ->
                Triple(projected, boardStamp, featureState)
            }
            .conflate()
            .map { (projected, boardStamp, featureState) ->
                val reconciledPagination =
                    if (projected != null && featureState.hasEphemeralItems()) {
                        reconcileBoardPaginationFromDao(
                            paginationByBoardId = featureState.paginationByBoardId,
                            boardsSnapshot = projected,
                            dao = env.domainStreams.dao,
                        )
                    } else {
                        featureState.paginationByBoardId
                    }
                BoardsLoadedBundle(projected, featureState, reconciledPagination, boardStamp)
            }
            .distinctUntilChanged()

    val state: StateFlow<BoardsUiState> =
        combine(
                projectedWithPaginationFlow,
                env.redactedSettingsForUi,
                env.navBackStack.map { it.selectedBoardReader }.distinctUntilChanged(),
                env.inboxFeedsFeature.isManualRefreshing,
            ) { bundle, settings, boardReader, isManualRefreshing ->
                assembleState(bundle, settings, boardReader, isManualRefreshing) to
                    bundle.boardStamp
            }
            .distinctUntilChanged()
            .stateInTrackedDestination(
                env = env,
                sliceKey = SLICE_KEY_BOARDS,
                snapshotNow = {
                    val featureState = boardsFeature.state.value
                    assembleState(
                        bundle =
                            BoardsLoadedBundle(
                                projected = env.domainStreams.latestBoards,
                                featureState = featureState,
                                reconciledPagination = featureState.paginationByBoardId,
                                boardStamp = BoardRevisionStamp.ZERO,
                            ),
                        settings = env.currentRedactedSettings(),
                        boardReader = env.navBackStack.value.selectedBoardReader,
                        isManualRefreshing = env.inboxFeedsFeature.isManualRefreshing.value,
                    )
                },
                onCommitted = env.domainStreams::recordBoardsCommitted,
            )

    private fun assembleState(
        bundle: BoardsLoadedBundle,
        settings: Settings,
        boardReader: RocheNavKey.BoardReader?,
        isManualRefreshing: Boolean,
    ): BoardsUiState {
        val (projected, boards, reconciledPagination, _) = bundle
        val isInitialLoading = projected == null
        val rawBoardItems = projected?.boardItems.orEmpty()
        val optimisticDismiss = boards.optimisticDismissByKey
        val boardList =
            applyOptimisticBoardDismissToSummaries(
                boards = projected?.boards.orEmpty(),
                rawBoardItemsByBoardId = rawBoardItems,
                patches = optimisticDismiss,
            )
        val effectiveBoardItems =
            applyOptimisticBoardDismissToItems(rawBoardItems, optimisticDismiss)
        val effectivePagination =
            applyOptimisticBoardDismissToPagination(reconciledPagination, optimisticDismiss)
        val boardExists =
            isInitialLoading ||
                boardReader == null ||
                boardList.any { it.id == boardReader.boardId }
        val effectiveBoardReader = boardReader?.takeIf { boardExists }
        val activeReader =
            applyOptimisticBoardDismissToReader(
                reader =
                    boards.readerState?.takeIf { reader ->
                        effectiveBoardReader != null &&
                            reader.boardId == effectiveBoardReader.boardId &&
                            reader.externalId == effectiveBoardReader.externalId
                    },
                patches = optimisticDismiss,
            )
        val effectiveRetained =
            if (isDisappearingActiveBoardReader(boardReader, boardExists, boards.readerState)) {
                snapshotRetainedBoardReader(boards, projected) ?: boards.retainedBoardReader
            } else {
                boards.retainedBoardReader
            }
        return BoardsUiState(
            isInitialLoading = isInitialLoading,
            boards = boardList,
            boardItemsByBoardId = effectiveBoardItems,
            selectedBoardId = boards.selectedBoardId,
            streamFilter = boards.streamFilter,
            filterQuery = boards.filterQuery,
            creatingBoardKeys = boards.creatingBoardKeys,
            refreshingBoardIds = boards.refreshingBoardIds,
            paginationByBoardId = effectivePagination,
            selectedReaderBoardId = effectiveBoardReader?.boardId,
            selectedReaderExternalId = effectiveBoardReader?.externalId,
            readerState = activeReader,
            retainedBoardReader = effectiveRetained,
            isManualRefreshing = isManualRefreshing,
            settings = settings,
        )
    }

    private fun isDisappearingActiveBoardReader(
        boardReader: RocheNavKey.BoardReader?,
        boardExists: Boolean,
        readerState: BoardReaderUiState?,
    ): Boolean {
        if (boardReader == null || boardExists || readerState == null) return false
        return readerState.boardId == boardReader.boardId &&
            readerState.externalId == boardReader.externalId
    }
}
