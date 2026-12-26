package com.grayvines.roche.ui.boards

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardSummary
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.playback.smarttube.SmartTubeVideoRequest
import com.grayvines.roche.ui.shell.MainAction
import kotlinx.coroutines.flow.StateFlow

data class BoardsUiState(
    val isInitialLoading: Boolean = true,
    val boards: List<BoardSummary> = emptyList(),
    val boardItemsByBoardId: Map<String, List<BoardItemView>> = emptyMap(),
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
    val isManualRefreshing: Boolean = false,
    val settings: Settings = Settings(),
) {
    val activeBoard: BoardSummary?
        get() = boards.firstOrNull { it.id == selectedBoardId } ?: boards.firstOrNull()

    val activeBoardId: String?
        get() = activeBoard?.id
}

internal fun BoardsFeatureState.hasEphemeralItems(): Boolean =
    paginationByBoardId.values.any { it.ephemeralItems.isNotEmpty() }

internal fun boardScrollKey(state: BoardsUiState): String =
    "boards:${state.activeBoardId ?: "none"}:${state.streamFilter.name}"

internal fun BoardItemView.toSmartTubeVideoRequest(): SmartTubeVideoRequest =
    SmartTubeVideoRequest(
        entryId = linkedEntryId,
        url = url,
        title = title,
        channel =
            linkedFeedTitle?.takeIf { it.isNotBlank() }
                ?: author?.takeIf { it.isNotBlank() }
                ?: displayDomain.takeIf { it.isNotBlank() },
        readProgress = linkedReadProgress,
    )

@Composable
internal fun BoardReaderDestination(
    boardId: String,
    externalId: String,
    boardsStateFlow: StateFlow<BoardsUiState>,
    onAction: (MainAction) -> Unit,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    isSmartTubeConnected: Boolean = false,
    onOpenVideo: (SmartTubeVideoRequest) -> Unit = { req -> onOpenExternalUrl(req.url) },
) {
    val state by boardsStateFlow.collectAsStateWithLifecycle()
    val retained =
        state.retainedBoardReader?.takeIf { item ->
            item.key.boardId == boardId && item.key.externalId == externalId
        }
    val effectiveBoard = state.boards.firstOrNull { it.id == boardId } ?: retained?.board
    val effectiveItem = resolveLiveBoardReaderItem(state, boardId, externalId) ?: retained?.item
    val effectiveReaderState =
        state.readerState?.takeIf { reader ->
            reader.boardId == boardId && reader.externalId == externalId
        }
            ?: retained?.readerState
            ?: BoardReaderUiState(
                boardId = boardId,
                externalId = externalId,
                initialItem = effectiveItem,
                isLoading = false,
            )
    BoardReaderScreen(
        board = effectiveBoard,
        item = effectiveItem,
        readerState = effectiveReaderState,
        settings = state.settings,
        onAction = onAction,
        onShareLink = onShareLink,
        onOpenExternalUrl = onOpenExternalUrl,
        isSmartTubeConnected = isSmartTubeConnected,
        onOpenVideo = onOpenVideo,
    )
}
