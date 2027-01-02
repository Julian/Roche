package com.grayvines.roche.ui.shell

import android.os.Bundle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.savedstate.serialization.decodeFromSavedState
import com.grayvines.roche.core.isLocalEpubUrl
import com.grayvines.roche.core.parseDurationToSecondsLong
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.RocheRepository
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.followMergedIdInDao
import com.grayvines.roche.data.toSqlFormatMode
import com.grayvines.roche.data.toSqlStatusMode
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.InboxFormatFilter
import com.grayvines.roche.playback.cast.CastBridgeCommand
import com.grayvines.roche.playback.cast.CastHandoffLogic
import com.grayvines.roche.playback.cast.CastRemoteMediaState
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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal fun applyFeedStatusFeedbackToTransientState(
    current: TransientUiState,
    feedId: String,
    message: String,
    isError: Boolean = false,
    draftSettlement: Pair<FeedDraftField, FeedDraftSettlementKind>? = null,
): TransientUiState {
    val openFeedModal = current.activeModal as? ActiveModalSheet.FeedContext
    val nextSeq = current.messageSequence + 1
    return if (openFeedModal != null && openFeedModal.feedId == feedId) {
        current.copy(
            activeModal =
                openFeedModal.copy(
                    feedback =
                        FeedSheetFeedback(
                            message = message,
                            isError = isError,
                            sequence = nextSeq,
                        ),
                    draftSettlement =
                        draftSettlement?.let { (field, kind) ->
                            FeedDraftSettlement(field = field, kind = kind, sequence = nextSeq)
                        } ?: openFeedModal.draftSettlement,
                ),
            messageSequence = nextSeq,
        )
    } else {
        current.copy(
            undoEvent = null,
            statusBanner = message,
            messageSequence = nextSeq,
        )
    }
}

internal fun MainViewModel.showFeedStatusFeedback(
    feedId: String,
    message: String,
    isError: Boolean = false,
    draftSettlement: Pair<FeedDraftField, FeedDraftSettlementKind>? = null,
) {
    updateTransient { current ->
        applyFeedStatusFeedbackToTransientState(
            current = current,
            feedId = feedId,
            message = message,
            isError = isError,
            draftSettlement = draftSettlement,
        )
    }
}

internal fun applyFeedLinksFeedbackToTransientState(
    current: TransientUiState,
    message: String,
    isError: Boolean = false,
): TransientUiState {
    val openLinksModal = current.activeModal as? ActiveModalSheet.FeedLinks
    val nextSeq = current.messageSequence + 1
    return if (openLinksModal != null) {
        current.copy(
            activeModal =
                openLinksModal.copy(
                    feedback =
                        FeedSheetFeedback(
                            message = message,
                            isError = isError,
                            sequence = nextSeq,
                        )
                ),
            messageSequence = nextSeq,
        )
    } else {
        current.copy(
            undoEvent = null,
            statusBanner = message,
            messageSequence = nextSeq,
        )
    }
}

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
            navController.openReader(
                entryId = action.entryId,
                exactEdition = action.exactEdition,
                push = action.push,
            )
        MainAction.CloseReader -> navController.closeReader()
        is MainAction.OpenBoardReader ->
            navController.openBoardReader(action.boardId, action.externalId)
        MainAction.CloseBoardReader -> navController.closeBoardReader()
        is MainAction.OpenCatalogDetail -> navController.openCatalogDetail(action.entryId)
        MainAction.PopCatalogDetail -> navController.popCatalogDetail()
        MainAction.CloseCatalogDetail -> navController.closeCatalogDetail()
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
        is MainAction.OpenReader ->
            openInboxReader(action.entryId, action.push, readerFeature, boardsFeature)
        MainAction.CloseReader -> Unit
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
    push: Boolean,
    readerFeature: ReaderFeatureModel,
    boardsFeature: BoardsFeatureModel,
) {
    if (!push) {
        boardsFeature.cancelBoardReaderLoad()
        boardsFeature.clearBoardReaderState()
    }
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

internal suspend fun findMissingRestoredSelectionNarrow(
    restored: SavedNavigationUiState,
    repository: RocheRepository,
): MissingRestoredSelection {
    val dao = repository.domainStreams.dao
    repository.catalog.ensureSystemSeeded()
    val stack = restored.resolveInitialBackStack()
    val boardReader = stack.selectedBoardReader
    val stackedReaderIds =
        stack.filterIsInstance<RocheNavKey.Reader>().map { it.entryId }.distinct()
    val liveReaderIds =
        if (stackedReaderIds.isEmpty()) {
            emptySet()
        } else {
            dao.getLiveInboxEntryIdsIn(stackedReaderIds).toHashSet()
        }
    val stackedDetailIds = stack.catalogDetailStack.distinct()
    val (missingDetailIds, detailRedirects) = resolveRestoredCatalogDetailIds(dao, stackedDetailIds)
    return MissingRestoredSelection(
        missingReaderIds = stackedReaderIds.filterNot { it in liveReaderIds }.toSet(),
        missingCatalogDetailIds = missingDetailIds,
        catalogDetailRedirects = detailRedirects,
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

private suspend fun resolveRestoredCatalogDetailIds(
    dao: RocheDao,
    stackedDetailIds: List<String>,
): Pair<Set<String>, Map<String, String>> {
    if (stackedDetailIds.isEmpty()) return emptySet<String>() to emptyMap()
    val rowsById = dao.getEntriesByIds(stackedDetailIds).associateBy { it.id }
    val missingIds = LinkedHashSet<String>()
    val redirects = LinkedHashMap<String, String>()
    for (id in stackedDetailIds) {
        val row = rowsById[id]
        if (row != null && row.mergedIntoId.isNullOrBlank()) continue
        val resolvedId = followMergedIdInDao(dao, id)
        val resolvedRow = resolvedId?.let { targetId ->
            rowsById[targetId] ?: dao.getEntryById(targetId)
        }
        if (resolvedRow != null && resolvedRow.mergedIntoId.isNullOrBlank()) {
            if (resolvedRow.id != id) {
                redirects[id] = resolvedRow.id
            }
        } else {
            missingIds.add(id)
        }
    }
    return missingIds to redirects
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

internal fun createCastConnectConflictListener(
    host: MainViewModel
): (String, CastRemoteMediaState) -> Unit = { deviceName, remoteMedia ->
    val currentState = host.playerController.state.value
    val activeId = currentState.currentEntryId
    if (!activeId.isNullOrBlank()) {
        val title = currentState.currentEpisodeTitle.ifBlank { "Podcast Episode" }
        host.updateActiveModal {
            ActiveModalSheet.CastAudioConflict(
                deviceName = deviceName,
                remoteMedia = remoteMedia,
                requestedEntryId = activeId,
                requestedTitle = title,
                openFullscreenOnConfirm = false,
            )
        }
    }
}

internal fun createPlaybackControllerForHost(
    host: MainViewModel,
    castSessionManager: CastSessionManager? = null,
): PlaybackFeatureController =
    PlaybackFeatureController(
        playerController = host.playerController,
        playbackOrchestrator = host.playbackOrchestrator,
        settingsRepository = host.settingsRepository,
        feedsRepository = host.repository.feeds,
        castSessionManager = castSessionManager,
        resolveEntryTitle = { entryId ->
            host.peekCachedEntry(entryId)?.title
                ?: host.repository.inbox.loadInboxEntry(entryId)?.title
        },
        resolveEntryRemoteAudioUrl = { entryId ->
            val entry =
                host.peekCachedEntry(entryId) ?: host.repository.inbox.loadInboxEntry(entryId)
            entry?.let { host.repository.inbox.resolveRemoteAudioUrl(it) }
        },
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
                onOpenCastAudioConflict = { deviceName, remoteMedia, reqId, reqTitle, fullscreen ->
                    host.updateActiveModal {
                        ActiveModalSheet.CastAudioConflict(
                            deviceName = deviceName,
                            remoteMedia = remoteMedia,
                            requestedEntryId = reqId,
                            requestedTitle = reqTitle,
                            openFullscreenOnConfirm = fullscreen,
                        )
                    }
                },
                onCloseCastAudioConflict = {
                    host.updateActiveModal { it.clearCastAudioConflict() }
                },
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
        onPrepareDetachCastKeepPlaying = {
            host.playerController.sendCastBridgeCommand(
                CastBridgeCommand.PREPARE_DETACH_KEEP_PLAYING
            )
        },
        onPrepareStopCastRemote = {
            val playerState = host.playerController.state.value
            val remoteMedia = castSessionManager?.state?.value?.remoteMedia
            val localMatchesCast =
                playerState.currentEntryId != null &&
                    CastHandoffLogic.matchesLocalAudio(
                        localMediaId = playerState.currentEntryId,
                        localRemoteAudioUrl = host.playerController.activeRemoteAudioUrl,
                        remoteMediaId = remoteMedia?.mediaId,
                        remoteContentId = remoteMedia?.contentId,
                        remoteHasActiveMedia = remoteMedia?.isActive == true,
                    )
            host.playerController.sendCastBridgeCommand(CastBridgeCommand.PREPARE_CAST_STOP)
            if (localMatchesCast) {
                host.updateActiveModal { it.clearIfPlayerSheet() }
                host.playerController.flushCurrentProgressIfNeeded()
                host.playerController.stopAndClear()
                host.navController.closeFullscreenPlayer()
            }
        },
        hydrateVideoRequest = { request -> hydrateSmartTubeVideoRequest(host, request) },
        onOpenSmartTubeConflict = { deviceName, currentPlayback, requested ->
            host.updateActiveModal {
                ActiveModalSheet.SmartTubeCastConflict(
                    deviceName = deviceName,
                    currentPlayback = currentPlayback,
                    requested = requested,
                )
            }
        },
        onCloseSmartTubeConflict = {
            host.updateActiveModal { it.clearSmartTubeCastConflict() }
        },
        onOpenSmartTubeRemote = { host.updateActiveModal { ActiveModalSheet.SmartTubeRemote } },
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

internal fun restoreNavigationSideEffectsForHost(
    host: MainViewModel,
    restored: SavedNavigationUiState,
    stack: List<RocheNavKey>,
) {
    stack.selectedReaderEntryId?.let(host.readerFeature::hydrateEntryIfNeeded)
    val boardReader = stack.selectedBoardReader
    if (boardReader != null) {
        host.boardsFeature.loadBoardReader(boardReader.boardId, boardReader.externalId, null)
    }
    if (stack.isSearchOpen && restored.searchQuery.isNotBlank()) {
        host.searchFeature.scheduleWorkspaceSearch(restored.searchQuery)
    }
    if (hasRestoredSelection(restored, stack)) {
        host.viewModelScope.launch { reconcileRestoredSelectionForHost(host, restored) }
    }
}

private suspend fun reconcileRestoredSelectionForHost(
    host: MainViewModel,
    restored: SavedNavigationUiState,
) {
    val missing = findMissingRestoredSelectionNarrow(restored, host.repository)
    host.navController.pruneMissing(
        feedId = missing.feedId,
        boardReaderId = missing.boardReaderId,
        missingReaderIds = missing.missingReaderIds,
        missingCatalogDetailIds = missing.missingCatalogDetailIds,
        catalogDetailRedirects = missing.catalogDetailRedirects,
    )
    if (missing.missingReaderIds.isNotEmpty()) {
        host.readerFeature.clearRemovedEntries(missing.missingReaderIds)
        syncReaderFeatureWithBackStackForHost(host)
    }
    if (missing.boardId != null || missing.boardReaderId != null) {
        host.boardsFeature.pruneMissingBoardSelection(missing.boardId, missing.boardReaderId)
    }
}

internal fun hasRestoredSelection(
    restored: SavedNavigationUiState,
    stack: List<RocheNavKey>,
): Boolean =
    listOfNotNull(
            stack.selectedReaderEntryId,
            stack.selectedCatalogDetailEntryId,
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
                val wasActiveReader =
                    host.navController.current().selectedReaderEntryId == openReaderId
                host.readerFeature.pruneMissingReader(openReaderId)
                host.navController.closeReaderIfMatches(openReaderId)
                if (wasActiveReader) {
                    syncReaderFeatureWithBackStackForHost(host)
                }
            }
        }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun observeRemovedActivePlayerNarrow(host: MainViewModel) {
    host.playerController.state
        .map { it.currentEntryId }
        .distinctUntilChanged()
        .flatMapLatest { activeEntryId ->
            if (activeEntryId == null) {
                emptyFlow()
            } else {
                host.repository.domainStreams.liveEntryExistenceStamp.conflate().map {
                    activeEntryId to host.repository.inbox.isLiveReaderEntry(activeEntryId)
                }
            }
        }
        .collect { (activeEntryId, stillExists) ->
            if (!stillExists && host.playerController.state.value.currentEntryId == activeEntryId) {
                host.updateActiveModal { it.clearIfPlayerSheet() }
                host.playerController.stopAndClear()
                if (host.navController.current().isPlayerFullscreenOpen) {
                    host.navController.closeFullscreenPlayer()
                }
            }
        }
}

private const val FEED_REMOVED_REMOTELY_MESSAGE = "Feed was removed on another device"

@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun observeRemovedScopedFeedNarrow(host: MainViewModel) {
    observeRemoteFeedDeletion(
        host = host,
        watchedFeedIdFlow = host.navController.backStack.map { it.selectedFeedId },
    ) { scopedFeedId ->
        if (host.navController.current().selectedFeedId == scopedFeedId) {
            host.updateTransient { current ->
                current.copy(
                    activeModal = current.activeModal.clearFeedContextIfMatching(scopedFeedId),
                    feedBackfillCursors = current.feedBackfillCursors - scopedFeedId,
                    scopedFeedFilter = null,
                    scopedFeedFormatFilter = null,
                    undoEvent = null,
                    statusBanner = FEED_REMOVED_REMOTELY_MESSAGE,
                    messageSequence = current.messageSequence + 1,
                )
            }
            host.navController.clearDeletedFeedScope(scopedFeedId)
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun observeRemovedFeedContextModalNarrow(host: MainViewModel) {
    observeRemoteFeedDeletion(
        host = host,
        watchedFeedIdFlow = host.transientState.map { it.activeModal.feedContextId },
    ) { modalFeedId ->
        if (
            host.currentTransientState().activeModal.feedContextId == modalFeedId &&
                host.navController.current().selectedFeedId != modalFeedId
        ) {
            host.updateTransient { current ->
                if (current.activeModal.feedContextId != modalFeedId) {
                    current
                } else {
                    current.copy(
                        activeModal = current.activeModal.clearFeedContextIfMatching(modalFeedId),
                        feedBackfillCursors = current.feedBackfillCursors - modalFeedId,
                        statusBanner = FEED_REMOVED_REMOTELY_MESSAGE,
                        messageSequence = current.messageSequence + 1,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun observeRemoteFeedDeletion(
    host: MainViewModel,
    watchedFeedIdFlow: Flow<String?>,
    onRemoved: (String) -> Unit,
) {
    watchedFeedIdFlow
        .distinctUntilChanged()
        .flatMapLatest { watchedFeedId ->
            if (watchedFeedId == null) {
                emptyFlow()
            } else {
                var seenExisting = false
                host.repository.domainStreams.liveFeedExistenceStamp.conflate().map {
                    val exists = host.repository.domainStreams.dao.feedExists(watchedFeedId)
                    if (exists) {
                        seenExisting = true
                    }
                    Triple(watchedFeedId, seenExisting, exists)
                }
            }
        }
        .collect { (watchedFeedId, seenExisting, stillExists) ->
            if (seenExisting && !stillExists && watchedFeedId !in host.locallyDeletingFeedIds) {
                onRemoved(watchedFeedId)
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

internal fun reconcileUnwoundReadersForHost(host: MainViewModel) {
    val stack = host.navController.current()
    val expectedReaderId = stack.selectedReaderEntryId
    if (host.readerFeature.state.value.selectedReaderEntryId != expectedReaderId) {
        syncReaderFeatureWithBackStackForHost(host)
    }
    val expectedBoard = stack.selectedBoardReader
    val activeBoard = host.boardsFeature.state.value.readerState
    val boardMismatch =
        activeBoard != null &&
            (expectedBoard == null ||
                activeBoard.boardId != expectedBoard.boardId ||
                activeBoard.externalId != expectedBoard.externalId)
    if (boardMismatch) {
        host.boardsFeature.cancelBoardReaderLoad()
        host.boardsFeature.clearBoardReaderState()
    }
}

internal suspend fun observeCatalogDetailLifecycleNarrow(host: MainViewModel) {
    host.catalogDetailFeature.loadedState.collect { loaded ->
        val requestedId = loaded.requestedEntryId
        val topId = host.navController.current().selectedCatalogDetailEntryId
        if (requestedId != null && requestedId == topId) {
            val canonicalId = loaded.detail?.entry?.id
            when {
                loaded.isResolvedMissing ->
                    host.navController.popCatalogDetailIfMatches(requestedId)
                canonicalId != null && canonicalId != requestedId ->
                    host.navController.redirectCatalogDetailToCanonical(requestedId, canonicalId)
            }
        }
    }
}

internal suspend fun cleanupRemovedEntriesForHost(
    host: MainViewModel,
    removedIds: Set<String>,
    evictFromAudioQueue: Boolean = true,
    closeUiForIds: Set<String> = removedIds,
    closeCatalogDetail: Boolean = false,
) {
    if (removedIds.isEmpty()) return
    if (evictFromAudioQueue) {
        evictRemovedEntriesFromAudioQueue(host, removedIds)
    }
    if (closeUiForIds.isEmpty()) return
    val clearingActivePlayer = host.playerController.state.value.currentEntryId in closeUiForIds
    host.updateActiveModal { modal ->
        modal.clearForRemovedEntries(closeUiForIds, clearingActivePlayer)
    }
    if (clearingActivePlayer) {
        host.playerController.stopAndClear()
    }
    val affectedActiveReader = host.navController.current().selectedReaderEntryId in closeUiForIds
    host.readerFeature.clearRemovedEntries(closeUiForIds)
    host.navController.clearRemovedEntries(
        removedIds = closeUiForIds,
        clearingActivePlayer = clearingActivePlayer,
        pruneCatalogDetail = closeCatalogDetail,
    )
    if (affectedActiveReader) {
        syncReaderFeatureWithBackStackForHost(host)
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

private fun mayHaveLiveReaderEntry(draw: CollectionDrawSnapshot): Boolean =
    when {
        draw.kind in READABLE_DRAW_KINDS -> {
            true
        }
        draw.kind == EntryKind.BOOK -> {
            val rawUrl = draw.url?.trim().orEmpty()
            val cleanPath = rawUrl.substringBefore('?').substringBefore('#')
            rawUrl.isEmpty() ||
                isLocalEpubUrl(rawUrl) ||
                cleanPath.endsWith(".epub", ignoreCase = true)
        }
        else -> {
            false
        }
    }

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
        cachedReadable || !mayHaveLiveReaderEntry(draw) ->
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
