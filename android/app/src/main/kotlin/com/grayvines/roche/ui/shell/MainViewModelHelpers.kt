package com.grayvines.roche.ui.shell

import android.os.Bundle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.savedstate.serialization.decodeFromSavedState
import com.grayvines.roche.core.parseDurationToSecondsLong
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.DomainStreams
import com.grayvines.roche.data.RocheRepository
import com.grayvines.roche.data.toSqlFormatMode
import com.grayvines.roche.data.toSqlStatusMode
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.InboxFormatFilter
import com.grayvines.roche.playback.cast.CastSessionManager
import com.grayvines.roche.playback.smarttube.SmartTubeController
import com.grayvines.roche.playback.smarttube.SmartTubeVideoRequest
import com.grayvines.roche.playback.smarttube.shouldCastVideoToSmartTube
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal fun MainViewModel.showStatusMessageReturningSeq(message: String): Long {
    var seq = 0L
    updateTransient { current ->
        val nextSeq = current.messageSequence + 1
        seq = nextSeq
        current.copy(
            undoEvent = null,
            statusBanner = message,
            messageSequence = nextSeq,
        )
    }
    return seq
}

internal fun MainViewModel.showCompletionStatusIfNoNewerUndo(message: String, startedSeq: Long) {
    updateTransient { current ->
        if (current.messageSequence != startedSeq && current.undoEvent != null) {
            current
        } else {
            current.copy(
                undoEvent = null,
                statusBanner = message,
                messageSequence = current.messageSequence + 1,
            )
        }
    }
}

internal fun MainViewModel.clearStatusBannerIfMatching(expected: String, expectedSeq: Long) {
    updateTransient { current ->
        if (current.statusBanner == expected && current.messageSequence == expectedSeq) {
            current.copy(statusBanner = null)
        } else {
            current
        }
    }
}

internal fun MainViewModel.clearUndoEventIfMatching(predicate: (UndoActionKind) -> Boolean) {
    updateTransient { current ->
        val kind = current.undoEvent?.kind
        if (kind != null && predicate(kind)) {
            current.copy(undoEvent = null)
        } else {
            current
        }
    }
}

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
        is MainAction.OpenReader ->
            navController.openReader(action.entryId, exactEdition = action.exactEdition)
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
    finishTick: StateFlow<Long>,
    onCheckSettlement: () -> Unit,
) {
    transientState
        .map { it.optimisticFavorites.isNotEmpty() }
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
        domainStreams = host.repository.domainStreams,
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
        onShowCompletionMessage = host::showCompletionStatusIfNoNewerUndo,
        onClearStaleBoardUndo = { bId, extId ->
            host.clearUndoEventIfMatching { kind ->
                kind is UndoActionKind.RestoreBoardDismiss &&
                    kind.boardId == bId &&
                    kind.externalId == extId
            }
        },
        currentMessageSequence = { host.currentTransientState().messageSequence },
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
        onPauseLocalAudio = {
            if (host.playerController.state.value.isPlaying) {
                host.playerController.togglePlayPause(smartRewindEnabled = false)
            }
        },
        hydrateVideoRequest = { request -> hydrateSmartTubeVideoRequest(host, request) },
    )

private suspend fun hydrateSmartTubeVideoRequest(
    host: MainViewModel,
    request: SmartTubeVideoRequest,
): SmartTubeVideoRequest {
    val entryId = request.entryId?.takeIf { it.isNotBlank() } ?: return request
    val entry =
        host.peekCachedEntry(entryId)
            ?: host.repository.inbox.loadInboxEntry(entryId)
            ?: return request.copy(entryId = null)
    val bundle =
        if (entry.linkedCount > 0 || entry.hasLinkedAudio || entry.hasLinkedVideo) {
            runSuspendCatching { host.repository.simulcast.loadReaderSimulcastBundle(entry.id) }
                .getOrNull()
        } else {
            null
        }
    val resolvedDuration =
        request.durationSeconds
            ?: parseDurationToSecondsLong(entry.duration)
            ?: parseDurationToSecondsLong(bundle?.videoEntry?.duration)
    val resolvedProgress =
        bundle?.groupProgress
            ?: if (request.readProgress > 0.0) request.readProgress else entry.readProgress
    val resolvedChannel =
        request.channel?.takeIf { it.isNotBlank() }
            ?: entry.feedTitle.takeIf { it.isNotBlank() }
            ?: entry.author?.takeIf { it.isNotBlank() }
    return request.copy(
        channel = resolvedChannel,
        readProgress = resolvedProgress,
        durationSeconds = resolvedDuration,
    )
}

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

internal suspend fun cleanupRemovedEntriesForHost(
    host: MainViewModel,
    removedIds: Set<String>,
    evictFromAudioQueue: Boolean = true,
    closeUiForIds: Set<String> = removedIds,
) {
    if (removedIds.isEmpty()) return
    if (evictFromAudioQueue) {
        evictRemovedEntriesFromAudioQueue(host, removedIds)
    }
    if (closeUiForIds.isEmpty()) return
    val clearingActivePlayer = host.playerController.state.value.currentEntryId in closeUiForIds
    if (clearingActivePlayer) {
        host.playerController.stopAndClear()
    }
    host.readerFeature.clearRemovedEntries(closeUiForIds)
    host.navController.clearRemovedEntries(closeUiForIds, clearingActivePlayer)
    host.updateActiveModal { modal ->
        modal.clearForRemovedEntries(closeUiForIds, clearingActivePlayer)
    }
}

private suspend fun evictRemovedEntriesFromAudioQueue(
    host: MainViewModel,
    removedIds: Set<String>,
) {
    val currentQueue = host.repository.audioQueue.getQueueEntryIds()
    val toRemove = removedIds.filter { it in currentQueue }
    if (toRemove.isEmpty()) return
    for (removedId in toRemove) {
        host.repository.audioQueue.remove(removedId)
    }
    host.playbackOrchestrator.syncActivePlayerQueueState(host.playerController)
}

internal fun shouldCancelFeedScopeFilterFallback(action: MainAction.Ui): Boolean =
    when (action) {
        is MainAction.SelectTab,
        is MainAction.OpenSettingsSubpage,
        is MainAction.SelectFilter,
        is MainAction.FilterByFeed,
        is MainAction.FilterByTag,
        MainAction.NavigateBackFromScope,
        is MainAction.OpenCatalogCollection,
        is MainAction.OpenWantQueue -> true
        else -> false
    }

private fun shouldApplyFeedScopeAllFallback(host: MainViewModel, feedId: String): Boolean {
    if (host.navController.current().selectedFeedId != feedId) return false
    val state = host.transientState.value
    return state.scopedFeedFilter == null &&
        state.effectiveInboxFilter(feedId) == InboxFilter.UNREAD
}

internal fun launchFeedScopeFilterFallbackForHost(host: MainViewModel, feedId: String): Job? {
    val current = host.transientState.value
    if (
        current.scopedFeedFilter != null ||
            current.effectiveInboxFilter(feedId) != InboxFilter.UNREAD
    ) {
        return null
    }
    return host.viewModelScope.launch {
        val hasUnread =
            host.repository.domainStreams.dao
                .getFeedScopedInboxIds(
                    feedId = feedId,
                    statusMode = InboxFilter.UNREAD.toSqlStatusMode(),
                    formatMode = InboxFormatFilter.ALL.toSqlFormatMode(),
                    limit = 1,
                )
                .isNotEmpty()
        if (!hasUnread && shouldApplyFeedScopeAllFallback(host, feedId)) {
            host.transientState.update { it.copy(scopedFeedFilter = InboxFilter.ALL) }
        }
    }
}

private val READABLE_DRAW_KINDS =
    setOf(
        EntryKind.ARTICLE,
        EntryKind.PAPER,
        EntryKind.VIDEO,
        EntryKind.PODCAST_EPISODE,
    )

internal fun launchCollectionDrawForHost(
    host: MainViewModel,
    action: MainAction.LaunchCollectionDraw,
) {
    val draw = action.draw
    val cachedReadable = draw.entryId.isNotBlank() && host.peekCachedEntry(draw.entryId) != null
    when {
        draw.kind == EntryKind.PODCAST && draw.entryId.isNotBlank() ->
            host.viewModelScope.launch {
                val isSubscribed = host.repository.domainStreams.dao.feedExists(draw.entryId)
                dispatchCollectionDrawLaunch(
                    host = host,
                    action = action,
                    readableIds = emptySet(),
                    subscribedFeedIds = if (isSubscribed) setOf(draw.entryId) else emptySet(),
                )
            }
        cachedReadable || draw.kind !in READABLE_DRAW_KINDS ->
            dispatchCollectionDrawLaunch(
                host = host,
                action = action,
                readableIds = if (cachedReadable) setOf(draw.entryId) else emptySet(),
                subscribedFeedIds = emptySet(),
            )
        else ->
            host.viewModelScope.launch {
                val isReadable = host.repository.inbox.isLiveReaderEntry(draw.entryId)
                dispatchCollectionDrawLaunch(
                    host = host,
                    action = action,
                    readableIds = if (isReadable) setOf(draw.entryId) else emptySet(),
                    subscribedFeedIds = emptySet(),
                )
            }
    }
}

private fun dispatchCollectionDrawLaunch(
    host: MainViewModel,
    action: MainAction.LaunchCollectionDraw,
    readableIds: Set<String>,
    subscribedFeedIds: Set<String>,
) {
    val draw = action.draw
    val drawUrl = draw.primaryExternalUrl
    if (
        shouldCastVideoToSmartTube(
            isSmartTubeConnected = host.smartTubeState.value.isConnected,
            url = drawUrl,
            entryKind = draw.kind,
        ) && !drawUrl.isNullOrBlank()
    ) {
        host.dispatch(
            MainAction.OpenVideo(
                entryId = draw.entryId.takeIf { it in readableIds },
                url = drawUrl,
                title = draw.title,
                channel = draw.creator.takeIf { it.isNotBlank() },
            )
        )
        return
    }
    host.drawLauncherFeature.launchCollectionDraw(
        draw = draw,
        readableEntryIds = readableIds,
        onOpenReader = { entryId -> host.dispatch(MainAction.OpenReader(entryId)) },
        onOpenList = { colId -> host.dispatch(MainAction.OpenCatalogCollection(colId)) },
        subscribedFeedIds = subscribedFeedIds,
        onOpenFeed = { feedId -> host.dispatch(MainAction.FilterByFeed(feedId)) },
    )
}
