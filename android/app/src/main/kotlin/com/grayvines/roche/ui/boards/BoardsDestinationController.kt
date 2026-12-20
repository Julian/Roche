package com.grayvines.roche.ui.boards

import com.grayvines.roche.data.boards.ProjectedBoardsSnapshot
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.ui.shell.DestinationUiEnv
import com.grayvines.roche.ui.shell.RocheNavKey
import com.grayvines.roche.ui.shell.selectedBoardReader
import com.grayvines.roche.ui.shell.stateInDestination
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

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
                env.domainStreams.boards
                    .map<ProjectedBoardsSnapshot, ProjectedBoardsSnapshot?> { it }
                    .onStart { emit(env.domainStreams.latestBoards) }
                    .distinctUntilChanged(),
                boardsFeature.state,
            ) { projected, featureState ->
                projected to featureState
            }
            .conflate()
            .map { (projected, featureState) ->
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
                Triple(projected, featureState, reconciledPagination)
            }
            .distinctUntilChanged()

    val state: StateFlow<BoardsUiState> =
        combine(
                projectedWithPaginationFlow,
                env.redactedSettingsForUi,
                env.navBackStack.map { it.selectedBoardReader }.distinctUntilChanged(),
                env.inboxFeedsFeature.isManualRefreshing,
                ::assembleState,
            )
            .distinctUntilChanged()
            .stateInDestination(env) {
                val featureState = boardsFeature.state.value
                assembleState(
                    boardsTriple =
                        Triple(
                            env.domainStreams.latestBoards,
                            featureState,
                            featureState.paginationByBoardId,
                        ),
                    settings = env.currentRedactedSettings(),
                    boardReader = env.navBackStack.value.selectedBoardReader,
                    isManualRefreshing = env.inboxFeedsFeature.isManualRefreshing.value,
                )
            }

    private fun assembleState(
        boardsTriple:
            Triple<
                ProjectedBoardsSnapshot?,
                BoardsFeatureState,
                Map<String, BoardPaginationState>,
            >,
        settings: Settings,
        boardReader: RocheNavKey.BoardReader?,
        isManualRefreshing: Boolean,
    ): BoardsUiState {
        val (projected, boards, reconciledPagination) = boardsTriple
        val isInitialLoading = projected == null
        val boardList = projected?.boards.orEmpty()
        val boardExists =
            isInitialLoading ||
                boardReader == null ||
                boardList.any { it.id == boardReader.boardId }
        val effectiveBoardReader = boardReader?.takeIf { boardExists }
        val activeReader =
            boards.readerState?.takeIf { reader ->
                effectiveBoardReader != null &&
                    reader.boardId == effectiveBoardReader.boardId &&
                    reader.externalId == effectiveBoardReader.externalId
            }
        val effectiveRetained =
            if (isDisappearingActiveBoardReader(boardReader, boardExists, boards.readerState)) {
                snapshotRetainedBoardReader(boards, projected) ?: boards.retainedBoardReader
            } else {
                boards.retainedBoardReader
            }
        return BoardsUiState(
            isInitialLoading = isInitialLoading,
            boards = boardList,
            boardItemsByBoardId = projected?.boardItems.orEmpty(),
            selectedBoardId = boards.selectedBoardId,
            streamFilter = boards.streamFilter,
            filterQuery = boards.filterQuery,
            creatingBoardKeys = boards.creatingBoardKeys,
            refreshingBoardIds = boards.refreshingBoardIds,
            paginationByBoardId = reconciledPagination,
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
