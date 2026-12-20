package com.grayvines.roche.ui.shell

import android.os.Bundle
import androidx.lifecycle.SavedStateHandle
import androidx.savedstate.serialization.decodeFromSavedState
import com.grayvines.roche.data.DomainStreams
import com.grayvines.roche.data.RepositorySnapshot
import com.grayvines.roche.data.RocheRepository
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.playback.cast.CastSessionManager
import com.grayvines.roche.playback.smarttube.SmartTubeController
import com.grayvines.roche.ui.boards.BoardsFeatureModel
import com.grayvines.roche.ui.boards.BoardsFeatureState
import com.grayvines.roche.ui.catalog.CatalogCollectionFeatureModel
import com.grayvines.roche.ui.player.CastFeatureController
import com.grayvines.roche.ui.player.PlaybackFeatureController
import com.grayvines.roche.ui.player.PlaybackHostCallbacks
import com.grayvines.roche.ui.queue.QueueFeatureModel
import com.grayvines.roche.ui.reader.ReaderFeatureModel
import com.grayvines.roche.ui.search.SearchFeatureModel
import com.grayvines.roche.ui.settings.AntennaPodImportCoordinator
import com.grayvines.roche.ui.settings.SettingsFeatureModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map

internal fun restoreSavedNavigationState(
    savedStateHandle: SavedStateHandle
): SavedNavigationUiState? {
    val savedBundle = savedStateHandle.remove<Bundle>(MainViewModel.SAVED_NAV_STATE_KEY)
    return savedBundle?.let { bundle ->
        runCatching { decodeFromSavedState(SavedNavigationUiState.serializer(), bundle) }
            .getOrNull()
    }
}

internal fun dispatchNavigationTransition(
    action: MainAction.Ui,
    navController: RocheNavController,
    activeAudioEntryId: String?,
) {
    when (action) {
        is MainAction.SelectTab -> navController.selectTab(action.tab)
        is MainAction.OpenSettingsSubpage -> navController.openSettingsSubpage(action.page)
        MainAction.CloseSettingsSubpage -> navController.closeSettingsSubpage()
        MainAction.ResetSettingsToHub -> navController.resetSettingsToHub()
        is MainAction.FilterByTag -> navController.filterByTag(action.tagName)
        is MainAction.FilterByFeed -> navController.filterByFeed(action.feedId)
        MainAction.NavigateBackFromScope -> navController.navigateBackFromScope()
        is MainAction.OpenCatalogCollection -> navController.selectTab(AppTab.LISTS)
        is MainAction.OpenWantQueue -> navController.selectTab(AppTab.QUEUE)
        else -> dispatchOverlayNavigation(action, navController, activeAudioEntryId)
    }
}

private fun dispatchOverlayNavigation(
    action: MainAction.Ui,
    navController: RocheNavController,
    activeAudioEntryId: String?,
) {
    when (action) {
        MainAction.OpenSearch -> navController.openSearch()
        MainAction.CloseSearch -> navController.closeSearch()
        is MainAction.OpenReader -> navController.openReader(action.entryId)
        MainAction.CloseReader -> navController.closeReader()
        is MainAction.OpenBoardReader ->
            navController.openBoardReader(action.boardId, action.externalId)
        MainAction.CloseBoardReader -> navController.closeBoardReader()
        MainAction.OpenFullscreenPlayer ->
            activeAudioEntryId?.let { navController.openFullscreenPlayer(it) }
        MainAction.CloseFullscreenPlayer -> navController.closeFullscreenPlayer()
        else -> Unit
    }
}

internal fun dispatchFeatureUiTransition(
    action: MainAction.Ui,
    boardsFeature: BoardsFeatureModel,
    readerFeature: ReaderFeatureModel,
    searchFeature: SearchFeatureModel,
    catalogCollectionFeature: CatalogCollectionFeatureModel,
) {
    when (action) {
        is MainAction.BoardUi -> applyBoardUiTransition(action, readerFeature, boardsFeature)
        MainAction.OpenSearch -> openSearchOverlay(readerFeature, boardsFeature, searchFeature)
        MainAction.CloseSearch ->
            applySearchQueryTransition(null, searchFeature, catalogCollectionFeature)
        is MainAction.UpdateSearchQuery ->
            applySearchQueryTransition(action.query, searchFeature, catalogCollectionFeature)
        is MainAction.OpenReader -> openInboxReader(action.entryId, readerFeature, boardsFeature)
        MainAction.CloseReader -> readerFeature.closeReader()
        is MainAction.SelectTab,
        is MainAction.OpenSettingsSubpage,
        is MainAction.FilterByTag,
        is MainAction.FilterByFeed,
        MainAction.NavigateBackFromScope,
        is MainAction.OpenCatalogCollection,
        is MainAction.OpenWantQueue ->
            closeActiveReaders(
                readerFeature = readerFeature,
                boardsFeature = boardsFeature,
                searchFeature = searchFeature,
                catalogCollectionFeature = catalogCollectionFeature,
            )
        else -> Unit
    }
}

private fun applyBoardUiTransition(
    action: MainAction.BoardUi,
    readerFeature: ReaderFeatureModel,
    boardsFeature: BoardsFeatureModel,
) {
    if (action is MainAction.OpenBoardReader) {
        readerFeature.closeReader()
    }
    boardsFeature.handleUiAction(action)
}

private fun applySearchQueryTransition(
    query: String?,
    searchFeature: SearchFeatureModel,
    catalogCollectionFeature: CatalogCollectionFeatureModel,
) {
    catalogCollectionFeature.resetBrowseCatalogLimit()
    if (query == null) {
        searchFeature.closeSearch()
    } else {
        searchFeature.updateSearchQuery(query)
    }
}

private fun openSearchOverlay(
    readerFeature: ReaderFeatureModel,
    boardsFeature: BoardsFeatureModel,
    searchFeature: SearchFeatureModel,
) {
    closeActiveReaders(readerFeature, boardsFeature)
    searchFeature.openSearch()
}

private fun openInboxReader(
    entryId: String,
    readerFeature: ReaderFeatureModel,
    boardsFeature: BoardsFeatureModel,
) {
    boardsFeature.cancelBoardReaderLoad()
    boardsFeature.clearBoardReaderState()
    readerFeature.openReader(entryId)
}

private fun closeActiveReaders(
    readerFeature: ReaderFeatureModel,
    boardsFeature: BoardsFeatureModel,
    searchFeature: SearchFeatureModel? = null,
    catalogCollectionFeature: CatalogCollectionFeatureModel? = null,
) {
    if (searchFeature != null && catalogCollectionFeature != null) {
        applySearchQueryTransition(null, searchFeature, catalogCollectionFeature)
    }
    readerFeature.closeReader()
    boardsFeature.cancelBoardReaderLoad()
    boardsFeature.clearBoardReaderState()
}

@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun observeSettledStarEntriesNarrow(
    transientState: StateFlow<TransientUiState>,
    domainStreams: DomainStreams,
    onSettled: (Map<String, Boolean>) -> Unit,
) {
    transientState
        .map { it.optimisticFavorites.keys }
        .distinctUntilChanged()
        .flatMapLatest { keys ->
            if (keys.isEmpty()) {
                emptyFlow()
            } else {
                val idList = keys.toList()
                combine(domainStreams.starSettlementStamp, domainStreams.hydrationRevision) { s, h
                        ->
                        s to h
                    }
                    .conflate()
                    .map {
                        val starred = domainStreams.dao.getStarredEntryIdsIn(idList).toHashSet()
                        buildMap {
                            for (id in idList) {
                                val persistedFav = id in starred
                                if (domainStreams.isStarSettledInActiveSlices(id, persistedFav)) {
                                    put(id, persistedFav)
                                }
                            }
                        }
                    }
            }
        }
        .collect(onSettled)
}

internal suspend fun findMissingRestoredSelectionNarrow(
    restored: SavedNavigationUiState,
    repository: RocheRepository,
): MissingRestoredSelection {
    val dao = repository.domainStreams.dao
    repository.catalog.ensureSystemSeeded()
    val stack = restored.resolveInitialBackStack()
    val boardReader = stack.selectedBoardReader
    return MissingRestoredSelection(
        readerId =
            stack.selectedReaderEntryId?.takeIf { targetId -> !dao.isLiveInboxEntry(targetId) },
        feedId =
            stack.selectedFeedId?.takeIf { targetFeedId ->
                !dao.feedExists(targetFeedId) && !dao.hasAnyFeedScopedInboxItem(targetFeedId)
            },
        boardId =
            restored.selectedBoardId?.takeIf { targetBoardId -> !dao.boardExists(targetBoardId) },
        boardReaderId =
            boardReader?.boardId?.takeIf { targetBoardId -> !dao.boardExists(targetBoardId) },
    )
}

internal fun findMissingRestoredSelection(
    restored: SavedNavigationUiState,
    snapshot: RepositorySnapshot,
): MissingRestoredSelection {
    val stack = restored.resolveInitialBackStack()
    val boardReader = stack.selectedBoardReader
    return MissingRestoredSelection(
        readerId =
            stack.selectedReaderEntryId?.takeIf { targetId ->
                snapshot.entries.none { it.id == targetId }
            },
        feedId =
            stack.selectedFeedId?.takeIf { targetFeedId ->
                snapshot.feeds.none { it.id == targetFeedId } &&
                    snapshot.entries.none { it.feedId == targetFeedId }
            },
        boardId =
            restored.selectedBoardId?.takeIf { targetBoardId ->
                snapshot.boards.none { it.id == targetBoardId }
            },
        boardReaderId =
            boardReader?.boardId?.takeIf { targetBoardId ->
                snapshot.boards.none { it.id == targetBoardId }
            },
    )
}

internal fun createBoardsFeatureForHost(
    host: MainViewModel,
    scope: CoroutineScope,
    restoredNavState: SavedNavigationUiState?,
    restoredBackStack: List<RocheNavKey>,
    onOpenRankSession: suspend (String, String) -> Boolean,
): BoardsFeatureModel =
    BoardsFeatureModel(
        scope = scope,
        boardRepository = host.repository.boards,
        catalog = host.repository.catalog,
        latestBoards = { host.repository.domainStreams.latestBoards },
        onCloseBoardContext = { bId, extId ->
            host.updateActiveModal { it.clearBoardContextIfMatching(bId, extId) }
        },
        onCloseDeletedBoardModals = { bId ->
            host.updateActiveModal { it.clearForDeletedBoard(bId) }
        },
        onCloseAddBoardSheet = { host.updateActiveModal { it.clearAddBoard() } },
        onCloseEditBoardSheetIfMatching = { bId ->
            host.updateActiveModal { it.clearEditBoardIfMatching(bId) }
        },
        onCloseBoardReader = host.navController::closeBoardReader,
        onCloseBoardReaderIfBoardMatches = host.navController::closeBoardReaderIfMatches,
        onShowStatusMessage = host::showStatusMessage,
        onShowUndoAction = host::showUndoAction,
        onOpenRankSession = onOpenRankSession,
        initialState =
            restoredNavState?.toInitialBoardsState(restoredBackStack) ?: BoardsFeatureState(),
    )

internal fun createSettingsFeatureForHost(host: MainViewModel): SettingsFeatureModel =
    SettingsFeatureModel(
        settingsRepository = host.settingsRepository,
        syncManager = host.repository.sync,
        onRefreshLocalNetworkTier = host::refreshLocalNetworkTier,
        onShowStatusMessage = host::showStatusMessage,
        onShowUndoAction = host::showUndoAction,
    )

internal fun createAntennaPodCoordinatorForHost(host: MainViewModel): AntennaPodImportCoordinator =
    AntennaPodImportCoordinator(
        feedsRepository = host.repository.feeds,
        currentActiveModal = { host.currentTransientState().activeModal },
        updateActiveModal = host::updateActiveModal,
        tryAcquireSyncLock = host::tryAcquireSyncLock,
        releaseSyncLock = { host.updateTransient { it.copy(isSyncing = false) } },
        onShowStatusMessage = host::showStatusMessage,
    )

internal fun createPlaybackControllerForHost(host: MainViewModel): PlaybackFeatureController =
    PlaybackFeatureController(
        playerController = host.playerController,
        playbackOrchestrator = host.playbackOrchestrator,
        settingsRepository = host.settingsRepository,
        feedsRepository = host.repository.feeds,
        callbacks =
            PlaybackHostCallbacks(
                onOpenFullscreenPlayer = host.navController::openFullscreenPlayer,
                onCloseFullscreenPlayer = host.navController::closeFullscreenPlayer,
                onClearAllModals = { host.updateActiveModal { null } },
                onClearEntryContextModal = { host.updateActiveModal { it.clearEntryContext() } },
                onClearPlayerModals = { host.updateActiveModal { it.clearIfPlayerSheet() } },
                onCloseReaderForPlayback = { entryId ->
                    host.readerFeature.closeReaderKeepingNotesFor(entryId)
                    host.boardsFeature.cancelBoardReaderLoad()
                    host.boardsFeature.clearBoardReaderState()
                },
                onShowStatusMessage = host::showStatusMessage,
            ),
    )

internal fun createQueueFeatureForHost(host: MainViewModel): QueueFeatureModel =
    QueueFeatureModel(
        inbox = host.repository.inbox,
        audioQueue = host.repository.audioQueue,
        playerController = host.playerController,
        playbackOrchestrator = host.playbackOrchestrator,
        onCloseContextSheet = { host.updateActiveModal { it.clearEntryContext() } },
        onShowStatusMessage = host::showStatusMessage,
        onShowUndoAction = host::showUndoAction,
        onRefreshOfflineSizes = host::refreshOfflineSizes,
    )

internal fun createCastControllerForHost(
    host: MainViewModel,
    castSessionManager: CastSessionManager?,
    smartTubeController: SmartTubeController?,
): CastFeatureController =
    CastFeatureController(
        castSessionManager = castSessionManager,
        smartTubeController = smartTubeController,
        showStatusMessage = host::showStatusMessage,
        onCloseContextSheet = { host.updateActiveModal { it.clearEntryContext() } },
    )

internal fun hasRestoredSelection(
    restored: SavedNavigationUiState,
    stack: List<RocheNavKey>,
): Boolean =
    listOfNotNull(
            stack.selectedReaderEntryId,
            stack.selectedFeedId,
            restored.selectedBoardId,
            stack.selectedBoardReader?.boardId,
        )
        .isNotEmpty()

@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun observeRemovedActiveReaderNarrow(host: MainViewModel) {
    host.navController.backStack
        .map { it.selectedReaderEntryId }
        .distinctUntilChanged()
        .flatMapLatest { openReaderId ->
            if (openReaderId == null) {
                emptyFlow()
            } else {
                host.repository.domainStreams.liveEntryExistenceStamp.conflate().map {
                    openReaderId to host.repository.inbox.isLiveReaderEntry(openReaderId)
                }
            }
        }
        .collect { (openReaderId, stillExists) ->
            if (!stillExists) {
                host.readerFeature.pruneMissingReader(openReaderId)
                host.navController.closeReaderIfMatches(openReaderId)
            }
        }
}

internal suspend fun observeActiveEpisodeNotesForHost(host: MainViewModel) {
    host.playerController.state
        .map { it.currentEntryId }
        .distinctUntilChanged()
        .collectLatest { entryId ->
            if (entryId != null) {
                host.navController.syncFullscreenPlayerEntry(entryId)
            }
            host.readerFeature.refreshActiveEpisodeNotes(entryId)
        }
}

internal suspend fun cleanupRemovedEntriesForHost(host: MainViewModel, removedIds: Set<String>) {
    if (removedIds.isEmpty()) return
    val currentQueue = host.repository.audioQueue.getQueueEntryIds()
    if (currentQueue.any { it in removedIds }) {
        for (removedId in removedIds) {
            if (removedId in currentQueue) {
                host.repository.audioQueue.remove(removedId)
            }
        }
        host.playbackOrchestrator.syncActivePlayerQueueState(host.playerController)
    }
    val clearingActivePlayer = host.playerController.state.value.currentEntryId in removedIds
    if (clearingActivePlayer) {
        host.playerController.stopAndClear()
    }
    host.readerFeature.clearRemovedEntries(removedIds)
    host.navController.clearRemovedEntries(removedIds, clearingActivePlayer)
    host.updateActiveModal { modal ->
        modal.clearForRemovedEntries(removedIds, clearingActivePlayer)
    }
}
