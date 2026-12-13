package com.grayvines.roche.ui.shell

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.savedstate.serialization.encodeToSavedState
import com.grayvines.roche.data.ReaderItemContent
import com.grayvines.roche.data.RocheRepository
import com.grayvines.roche.data.migrateAudioQueueToUpNext
import com.grayvines.roche.data.migrateLegacyNonAudioQueue
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.PodcastFeedSettings
import com.grayvines.roche.playback.AudioPlayerBackend
import com.grayvines.roche.playback.NoOpAudioPlayerBackend
import com.grayvines.roche.playback.PodcastPlaybackOrchestrator
import com.grayvines.roche.playback.PodcastPlayerController
import com.grayvines.roche.playback.PodcastPlayerState
import com.grayvines.roche.playback.cast.CastSessionManager
import com.grayvines.roche.playback.cast.ChromecastUiState
import com.grayvines.roche.playback.createManagedPlayerController
import com.grayvines.roche.playback.smarttube.SmartTubeController
import com.grayvines.roche.playback.smarttube.SmartTubeUiState
import com.grayvines.roche.ui.boards.BoardsFeatureModel
import com.grayvines.roche.ui.boards.BoardsFeatureState
import com.grayvines.roche.ui.catalog.CatalogCollectionFeatureModel
import com.grayvines.roche.ui.catalog.CatalogDetailFeatureModel
import com.grayvines.roche.ui.catalog.CollectionDrawLauncherFeatureModel
import com.grayvines.roche.ui.catalog.MusicLaunchEffect
import com.grayvines.roche.ui.diary.DiaryFeatureModel
import com.grayvines.roche.ui.inbox.InboxFeedsFeatureModel
import com.grayvines.roche.ui.queue.QueueFeatureModel
import com.grayvines.roche.ui.ranking.RankSessionFeatureModel
import com.grayvines.roche.ui.reader.ReaderFeatureModel
import com.grayvines.roche.ui.reader.ReaderFeatureState
import com.grayvines.roche.ui.search.SearchFeatureModel
import com.grayvines.roche.ui.search.SearchFeatureState
import com.grayvines.roche.ui.settings.SettingsFeatureModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

@Suppress("TooManyFunctions", "LongParameterList")
class MainViewModel(
    internal val repository: RocheRepository,
    internal val settingsRepository: SettingsRepository,
    playerBackend: AudioPlayerBackend = NoOpAudioPlayerBackend(),
    sharedPlayerController: PodcastPlayerController? = null,
    private val savedStateHandle: SavedStateHandle? = null,
    sharedPlaybackOrchestrator: PodcastPlaybackOrchestrator? = null,
    private val sliceStopTimeoutMillis: Long = SLICE_STOP_TIMEOUT_MS,
    sharedCastSessionManager: CastSessionManager? = null,
    sharedSmartTubeController: SmartTubeController? = null,
) : ViewModel() {

    private val ownsPlayerController: Boolean = sharedPlayerController == null
    private val restoredNavState: SavedNavigationUiState? =
        savedStateHandle?.let(::restoreSavedNavigationState)
    private val restoredBackStack: List<RocheNavKey> =
        restoredNavState?.resolveInitialBackStack() ?: listOf(RocheNavKey.Tab(AppTab.HOME))

    internal val navController = RocheNavController(restoredBackStack)
    val navBackStack: StateFlow<List<RocheNavKey>> = navController.backStack

    internal val playbackOrchestrator: PodcastPlaybackOrchestrator =
        sharedPlaybackOrchestrator
            ?: PodcastPlaybackOrchestrator(
                repository = repository,
                settingsRepository = settingsRepository,
            )

    internal val transientState =
        MutableStateFlow(
            restoredNavState?.toInitialTransientUiState(repository.currentNetworkTier())
                ?: TransientUiState(localNetworkTier = repository.currentNetworkTier())
        )

    private val uiErrorListener: (String) -> Unit = { message -> showStatusMessage(message) }

    internal val playerController: PodcastPlayerController =
        sharedPlayerController
            ?: createManagedPlayerController(
                scope = viewModelScope,
                repository = repository,
                settingsRepository = settingsRepository,
                orchestrator = playbackOrchestrator,
                playerBackend = playerBackend,
                observerScope = null,
            )

    val playerState: StateFlow<PodcastPlayerState> = playerController.state

    val castState: StateFlow<ChromecastUiState> =
        sharedCastSessionManager?.state ?: MutableStateFlow(ChromecastUiState())

    val smartTubeState: StateFlow<SmartTubeUiState> =
        sharedSmartTubeController?.state ?: MutableStateFlow(SmartTubeUiState())

    private val sharedSnapshotFlow =
        repository.snapshot.shareIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(),
            replay = 1,
        )

    private val settingsFeature = SettingsFeatureModel(settingsRepository)
    private val inboxFeedsFeature =
        InboxFeedsFeatureModel(
            scope = viewModelScope,
            inbox = repository.inbox,
            sync = repository.sync,
        )
    internal val readerFeature =
        ReaderFeatureModel(
            scope = viewModelScope,
            inbox = repository.inbox,
            activePlayerIdProvider = { playerController.state.value.currentEntryId },
            onActivePlayerNotesUpdated = ::refreshActivePlayerChapters,
            onActivePlayerCleared = ::handleActivePlayerCleared,
            initialState =
                restoredNavState?.toInitialReaderState(restoredBackStack) ?: ReaderFeatureState(),
        )
    private val drawLauncherFeature =
        CollectionDrawLauncherFeatureModel(
            scope = viewModelScope,
            resolveStreaming = repository::resolveCollectionDrawStreaming,
        )
    private val diaryFeature = DiaryFeatureModel(viewModelScope, repository.catalog)
    private val catalogCollectionFeature =
        CatalogCollectionFeatureModel(viewModelScope, repository.catalog)
    private val catalogDetailFeature = CatalogDetailFeatureModel(viewModelScope, repository.catalog)
    internal val searchFeature =
        SearchFeatureModel(
            scope = viewModelScope,
            inbox = repository.inbox,
            catalog = repository.catalog,
            initialState =
                restoredNavState?.toInitialSearchState(restoredBackStack) ?: SearchFeatureState(),
        )
    private val rankSessionFeature =
        RankSessionFeatureModel(
            catalog = repository.catalog,
            settingsRepository = settingsRepository,
            onShowStatusMessage = ::showStatusMessage,
            onSessionOpened = {
                updateActiveModal { it.closeCatalogDetail().clearCatalogEntryContext() }
            },
        )
    internal val boardsFeature =
        BoardsFeatureModel(
            scope = viewModelScope,
            boardRepository = repository.boards,
            catalog = repository.catalog,
            latestSnapshot = { repository.latestSnapshot },
            onCloseBoardContext = { bId, extId ->
                updateActiveModal { it.clearBoardContextIfMatching(bId, extId) }
            },
            onCloseDeletedBoardModals = { bId ->
                updateActiveModal { it.clearForDeletedBoard(bId) }
            },
            onCloseAddBoardSheet = { updateActiveModal { it.clearAddBoard() } },
            onCloseEditBoardSheetIfMatching = { bId ->
                updateActiveModal { it.clearEditBoardIfMatching(bId) }
            },
            onCloseBoardReader = navController::closeBoardReader,
            onCloseBoardReaderIfBoardMatches = navController::closeBoardReaderIfMatches,
            onShowStatusMessage = ::showStatusMessage,
            onShowUndoAction = ::showUndoAction,
            onOpenRankSession = rankSessionFeature::openSession,
            initialState =
                restoredNavState?.toInitialBoardsState(restoredBackStack) ?: BoardsFeatureState(),
        )
    private val queueFeature =
        QueueFeatureModel(
            inbox = repository.inbox,
            audioQueue = repository.audioQueue,
            playerController = playerController,
            playbackOrchestrator = playbackOrchestrator,
            latestEntries = ::latestEntries,
            onCloseContextSheet = { updateActiveModal { it.clearEntryContext() } },
            onShowStatusMessage = ::showStatusMessage,
            onShowUndoAction = ::showUndoAction,
            onRefreshOfflineSizes = ::refreshOfflineSizes,
        )

    private val castDelegate =
        MainCastDelegate(
            castSessionManager = sharedCastSessionManager,
            smartTubeController = sharedSmartTubeController,
            showStatusMessage = ::showStatusMessage,
            onCloseContextSheet = { updateActiveModal { it.clearEntryContext() } },
        )

    val musicLaunchEffects: Flow<MusicLaunchEffect> = drawLauncherFeature.musicLaunchEffects

    val videoLaunchEffects: Flow<VideoLaunchEffect> = castDelegate.videoLaunchEffects

    private val sliceStore =
        MainUiSliceStore(
            MainUiSliceDeps(
                scope = viewModelScope,
                sharedSnapshotFlow = sharedSnapshotFlow,
                latestSnapshot = { repository.latestSnapshot },
                latestSettings = { settingsRepository.latestSettings },
                settingsFeature = settingsFeature,
                navBackStack = navController.backStack,
                transientState = transientState,
                inboxFeedsFeature = inboxFeedsFeature,
                readerFeature = readerFeature,
                searchFeature = searchFeature,
                boardsFeature = boardsFeature,
                rankSessionFeature = rankSessionFeature,
                drawLauncherFeature = drawLauncherFeature,
                diaryFeature = diaryFeature,
                catalogCollectionFeature = catalogCollectionFeature,
                catalogDetailFeature = catalogDetailFeature,
                stopTimeoutMillis = sliceStopTimeoutMillis,
            )
        )

    val shellState: StateFlow<ShellUiState> = sliceStore.shellState
    val homeState: StateFlow<HomeUiState> = sliceStore.homeState
    val inboxState: StateFlow<InboxUiState> = sliceStore.inboxState
    val boardsState: StateFlow<BoardsUiState> = sliceStore.boardsState
    val listsState: StateFlow<ListsUiState> = sliceStore.listsState
    val diaryState: StateFlow<DiaryScreenUiState> = sliceStore.diaryState
    val queueState: StateFlow<QueueUiState> = sliceStore.queueState
    val starredState: StateFlow<StarredUiState> = sliceStore.starredState
    val feedsState: StateFlow<FeedsUiState> = sliceStore.feedsState
    val offlineState: StateFlow<OfflineUiState> = sliceStore.offlineState
    val readerState: StateFlow<ReaderUiState> = sliceStore.readerState
    val searchState: StateFlow<SearchUiState> = sliceStore.searchState
    val settingsState: StateFlow<SettingsUiState> = sliceStore.settingsState
    val modalState: StateFlow<ModalUiState> = sliceStore.modalState
    val uiState: StateFlow<MainUiState> = sliceStore.uiState

    private val delegateHost = MainViewModelHost(this)
    private val inboxReaderDelegate =
        MainInboxReaderDelegate(
            host = delegateHost,
            queueFeature = queueFeature,
            readerFeature = readerFeature,
            searchFeature = searchFeature,
            boardsFeature = boardsFeature,
        )
    private val syncFeedDelegate = MainSyncFeedDelegate(delegateHost)
    private val catalogActionsDelegate =
        MainCatalogActionsDelegate(delegateHost, rankSessionFeature)

    init {
        savedStateHandle?.setSavedStateProvider(SAVED_NAV_STATE_KEY) {
            encodeToSavedState(
                SavedNavigationUiState.serializer(),
                currentSavedNavigationState(),
            )
        }
        playerController.setUiErrorListener(uiErrorListener)
        if (settingsRepository.latestSettings != null) {
            playbackOrchestrator.syncPlayerFromLatestSettings(playerController)
        }
        inboxFeedsFeature.startObservingOfflineSizes(sharedSnapshotFlow)
        if (!playerController.hasBackgroundObserver) {
            playbackOrchestrator.startBackgroundObservers(
                scope = viewModelScope,
                playerController = playerController,
                snapshotFlow = sharedSnapshotFlow,
            )
        }
        observeActiveEpisodeNotes()
        observeActiveCollectionDraws()
        observeSettledStars()
        observeRemovedActiveReader()
        diaryFeature.startObserving(
            snapshotFlow = sharedSnapshotFlow,
            detailEntryIdFlow = transientState.map { it.catalogDetailEntryId },
        )
        catalogCollectionFeature.startObserving(
            snapshotFlow = sharedSnapshotFlow,
            navBackStackFlow = navController.backStack,
            transientFlow = transientState,
            searchFlow = searchFeature.state,
        )
        catalogDetailFeature.startObserving(
            snapshotFlow = sharedSnapshotFlow,
            detailStackFlow = transientState.map { it.catalogDetailStack },
            editingEntryIdFlow = transientState.map { it.editingCatalogEntryId },
            contextEntryIdFlow = transientState.map { it.catalogEntryContextEntryId },
        )
        viewModelScope.launch {
            migrateLegacyNonAudioQueue(
                repository = repository,
                settingsRepository = settingsRepository,
                snapshotFlow = sharedSnapshotFlow,
                onQueueMigrated = {
                    playbackOrchestrator.syncActivePlayerQueueState(playerController)
                },
            )
            migrateAudioQueueToUpNext(
                repository = repository,
                settingsRepository = settingsRepository,
                snapshotFlow = sharedSnapshotFlow,
                onQueueMigrated = {
                    playbackOrchestrator.syncActivePlayerQueueState(playerController)
                },
            )
        }
        restoredNavState?.let(::restoreNavigationSideEffects)
    }

    private fun updateActiveModal(transform: (ActiveModalSheet?) -> ActiveModalSheet?) {
        transientState.update { current ->
            val nextModal = transform(current.activeModal)
            if (nextModal !== current.activeModal) {
                current.copy(activeModal = nextModal)
            } else {
                current
            }
        }
    }

    private fun handleActivePlayerCleared() {
        navController.closeFullscreenPlayer()
        transientState.update { current ->
            val nextModal = current.activeModal.clearIfPlayerSheet()
            if (nextModal !== current.activeModal) {
                current.copy(activeModal = nextModal)
            } else {
                current
            }
        }
    }

    private fun currentSavedNavigationState(): SavedNavigationUiState =
        toSavedNavigationUiState(
            navBackStack = navController.current(),
            local = transientState.value,
            search = searchFeature.state.value,
            boards = boardsFeature.state.value,
        )

    private fun observeSettledStars() {
        viewModelScope.launch {
            observeSettledStarEntries(
                sharedSnapshotFlow,
                inboxReaderDelegate::reconcileOptimisticStars,
            )
        }
    }

    private fun observeRemovedActiveReader() {
        viewModelScope.launch {
            sharedSnapshotFlow.collect { snapshot ->
                val openReaderId = navController.current().selectedReaderEntryId
                if (openReaderId != null && snapshot.entries.none { it.id == openReaderId }) {
                    readerFeature.pruneMissingReader(openReaderId)
                    navController.closeReaderIfMatches(openReaderId)
                }
            }
        }
    }

    private fun observeActiveCollectionDraws() {
        viewModelScope.launch {
            prewarmAlbumDraws(sharedSnapshotFlow, repository::prewarmCollectionDraw)
        }
    }

    internal suspend fun readSavedBearerToken(): String = settingsFeature.readSavedBearerToken()

    internal suspend fun awaitBackgroundUiWorkForTest() {
        searchFeature.awaitSearchForTest()
    }

    override fun onCleared() {
        searchFeature.cancelSearch()
        drawLauncherFeature.cancelPendingResolve()
        boardsFeature.cancelBoardReaderLoad()
        playerController.clearUiErrorListener(uiErrorListener)
        if (ownsPlayerController) {
            playerController.releaseController()
        }
    }

    private fun observeActiveEpisodeNotes() {
        viewModelScope.launch {
            playerController.state
                .map { it.currentEntryId }
                .distinctUntilChanged()
                .collectLatest { entryId ->
                    if (entryId != null) {
                        navController.syncFullscreenPlayerEntry(entryId)
                    }
                    readerFeature.refreshActiveEpisodeNotes(entryId)
                }
        }
    }

    private fun refreshActivePlayerChapters(entryId: String, content: ReaderItemContent) {
        val base = peekLatestEntries().firstOrNull { it.id == entryId }
        playerController.refreshChaptersFromNotes(
            entryId = entryId,
            pickLongerReaderText(content.contentHtml, base?.contentHtml),
            pickLongerReaderText(content.contentText, base?.contentText),
            base?.summary,
        )
    }

    fun dispatch(action: MainAction) {
        when (action) {
            is MainAction.Ui -> handleUiAction(action)
            is MainAction.Mutation -> handleMutationAction(action)
        }
    }

    private fun handleUiAction(action: MainAction.Ui) {
        if (
            action is MainAction.OpenFullscreenPlayer &&
                !playerController.state.value.hasActiveEpisode
        ) {
            return
        }
        if (action is MainAction.OpenReader && !action.forceArticleView) {
            val existing = peekLatestEntries().firstOrNull { it.id == action.entryId }
            if (existing?.contentType == ContentType.AUDIO) {
                viewModelScope.launch {
                    inboxReaderDelegate.performPlayAudioEntry(
                        entryId = action.entryId,
                        openFullscreen = true,
                    )
                }
                return
            }
        }
        val previousTab = navController.current().activeTab
        applyFeatureUiTransitions(action)
        dispatchNavigationTransition(
            action = action,
            navController = navController,
            activeAudioEntryId = playerController.state.value.currentEntryId,
        )
        transientState.update { reduceUiAction(it, action, currentTab = previousTab) }
        handleUiSideEffects(action)
    }

    private fun applyFeatureUiTransitions(action: MainAction.Ui) {
        dispatchFeatureUiTransition(
            action = action,
            boardsFeature = boardsFeature,
            readerFeature = readerFeature,
            searchFeature = searchFeature,
            rankSessionFeature = rankSessionFeature,
            catalogCollectionFeature = catalogCollectionFeature,
        )
    }

    private fun handleUiSideEffects(action: MainAction.Ui) {
        if (
            diaryFeature.handleUiAction(action) || catalogCollectionFeature.handleUiAction(action)
        ) {
            return
        }
        when (action) {
            is MainAction.OpenReader -> launchReaderOpenSideEffects(action.entryId)
            MainAction.LoadMoreCatalogSearch -> loadMoreCatalogSearch()
            is MainAction.LaunchCollectionDraw ->
                drawLauncherFeature.launchCollectionDraw(
                    draw = action.draw,
                    readableEntryIds = uiState.value.readableEntryIds,
                    onOpenReader = { entryId -> dispatch(MainAction.OpenReader(entryId)) },
                    onOpenList = { colId -> dispatch(MainAction.OpenCatalogCollection(colId)) },
                )
            is MainAction.EnrichAndLaunchMusicDraw ->
                drawLauncherFeature.enrichAndLaunchMusicDraw(action.draw)
            is MainAction.PlayMusicTrack -> drawLauncherFeature.launchMusicTrack(action.track)
            else -> Unit
        }
    }

    private fun loadMoreCatalogSearch() {
        val cleanQuery = searchFeature.state.value.searchQuery.trim().trimStart('#').trim()
        if (cleanQuery.isEmpty()) {
            catalogCollectionFeature.loadMoreBrowseCatalog()
        } else {
            searchFeature.loadMoreCatalogSearch()
        }
    }

    private fun launchReaderOpenSideEffects(entryId: String) {
        readerFeature.hydrateEntryIfNeeded(entryId)
        viewModelScope.launch { repository.setReadState(entryId, true) }
    }

    private fun restoreNavigationSideEffects(restored: SavedNavigationUiState) {
        val stack = restoredBackStack
        stack.selectedReaderEntryId?.let(readerFeature::hydrateEntryIfNeeded)
        val boardReader = stack.selectedBoardReader
        if (boardReader != null) {
            boardsFeature.loadBoardReader(boardReader.boardId, boardReader.externalId, null)
        }
        if (stack.isSearchOpen && restored.searchQuery.isNotBlank()) {
            searchFeature.scheduleWorkspaceSearch(restored.searchQuery)
        }
        if (hasRestoredSelection(restored, stack)) {
            viewModelScope.launch { reconcileRestoredSelection(restored) }
        }
    }

    private fun hasRestoredSelection(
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

    private suspend fun reconcileRestoredSelection(restored: SavedNavigationUiState) {
        val missing = findMissingRestoredSelection(restored, sharedSnapshotFlow.first())
        navController.pruneMissing(missing.readerId, missing.feedId, missing.boardReaderId)
        readerFeature.pruneMissingReader(missing.readerId)
        if (missing.boardId != null || missing.boardReaderId != null) {
            boardsFeature.pruneMissingBoardSelection(missing.boardId, missing.boardReaderId)
        }
    }

    internal fun exportSavedNavigationJson(): String =
        Json.encodeToString(
            SavedNavigationUiState.serializer(),
            currentSavedNavigationState(),
        )

    internal fun isManualRefreshing(): Boolean = inboxFeedsFeature.isManualRefreshing.value

    internal fun setManualRefreshing(refreshing: Boolean) {
        inboxFeedsFeature.setManualRefreshing(refreshing)
    }

    internal suspend fun awaitSyncFinished() {
        transientState.first { !it.isSyncing }
    }

    internal fun refreshOfflineSizes() {
        inboxFeedsFeature.refreshOfflineSizes()
    }

    private fun handleMutationAction(action: MainAction.Mutation) {
        val optimisticStarOp =
            when (action) {
                is MainAction.ToggleStar ->
                    resolveCurrentFavoriteState(action.entryId)?.let { currentFav ->
                        inboxReaderDelegate.prepareOptimisticToggleStar(action.entryId, currentFav)
                    }
                is MainAction.UndoLastArchive -> inboxReaderDelegate.prepareOptimisticStarUndo()
                else -> null
            }
        if (optimisticStarOp != null) {
            viewModelScope.launch { optimisticStarOp() }
            return
        }
        viewModelScope.launch { executeMutation(action) }
    }

    private suspend fun executeMutation(action: MainAction.Mutation) {
        when (action) {
            is MainAction.InboxReaderMutation -> inboxReaderDelegate.execute(action)
            is MainAction.SyncFeedMutation -> syncFeedDelegate.execute(action)
            is MainAction.CatalogMutation -> catalogActionsDelegate.execute(action)
            is MainAction.BoardMutation -> boardsFeature.execute(action)
            is MainAction.CastMutation -> castDelegate.execute(action)
        }
    }

    private fun resolveCurrentFavoriteState(entryId: String): Boolean? =
        transientState.value.optimisticFavorites[entryId]
            ?: peekLatestEntries().firstOrNull { it.id == entryId }?.isFavorite

    internal suspend fun latestEntries(): List<InboxEntry> =
        repository.latestSnapshot?.entries ?: repository.snapshot.first().entries

    internal fun peekLatestEntries(): List<InboxEntry> =
        repository.latestSnapshot?.entries ?: uiState.value.allEntries

    internal suspend fun cleanupRemovedEntries(removedIds: Set<String>) {
        if (removedIds.isEmpty()) return
        val currentQueue = repository.audioQueue.getQueueEntryIds()
        if (currentQueue.any { it in removedIds }) {
            for (removedId in removedIds) {
                if (removedId in currentQueue) {
                    repository.audioQueue.remove(removedId)
                }
            }
            playbackOrchestrator.syncActivePlayerQueueState(playerController)
        }
        val clearingActivePlayer = playerController.state.value.currentEntryId in removedIds
        if (clearingActivePlayer) {
            playerController.stopAndClear()
        }
        readerFeature.clearRemovedEntries(removedIds)
        navController.clearRemovedEntries(removedIds, clearingActivePlayer)
        transientState.update { current ->
            current.copy(
                activeModal =
                    current.activeModal.clearForRemovedEntries(removedIds, clearingActivePlayer)
            )
        }
    }

    internal suspend fun exportOpmlXml(): Result<String> = repository.exportOpml()

    internal suspend fun performImportOpml(opmlXml: String) {
        syncFeedDelegate.performImportOpml(opmlXml)
    }

    internal fun showStatusMessage(message: String) {
        transientState.update {
            it.copy(
                undoEvent = null,
                statusBanner = message,
                messageSequence = it.messageSequence + 1,
            )
        }
    }

    internal fun showUndoAction(event: UndoActionEvent) {
        transientState.update {
            it.copy(
                undoEvent = event,
                statusBanner = null,
                messageSequence = it.messageSequence + 1,
            )
        }
    }

    fun triggerStartupSyncIfConfigured() {
        dispatch(MainAction.StartupSyncIfConfigured)
    }

    fun cancelPendingMusicLaunch() {
        drawLauncherFeature.cancelPendingResolve()
    }

    internal fun refreshLocalNetworkTier() {
        val tier = repository.currentNetworkTier()
        transientState.update { it.copy(localNetworkTier = tier) }
    }

    internal fun tryAcquireSyncLock(): Boolean {
        var acquired = false
        transientState.update { current ->
            if (current.isSyncing) {
                acquired = false
                current
            } else {
                acquired = true
                current.copy(isSyncing = true)
            }
        }
        return acquired
    }

    class Factory(
        private val repository: RocheRepository,
        private val settings: SettingsRepository,
        private val sharedPlayerController: PodcastPlayerController? = null,
        private val sharedPlaybackOrchestrator: PodcastPlaybackOrchestrator? = null,
        private val sharedCastSessionManager: CastSessionManager? = null,
        private val sharedSmartTubeController: SmartTubeController? = null,
    ) : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            create(modelClass, CreationExtras.Empty)

        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(
            modelClass: Class<T>,
            extras: CreationExtras,
        ): T {
            val savedStateHandle = runCatching { extras.createSavedStateHandle() }.getOrNull()
            return MainViewModel(
                repository = repository,
                settingsRepository = settings,
                sharedPlayerController = sharedPlayerController,
                savedStateHandle = savedStateHandle,
                sharedPlaybackOrchestrator = sharedPlaybackOrchestrator,
                sharedCastSessionManager = sharedCastSessionManager,
                sharedSmartTubeController = sharedSmartTubeController,
            )
                as T
        }
    }

    internal companion object {
        internal const val SAVED_NAV_STATE_KEY = "roche_saved_navigation_state"
        internal const val SAVED_NAV_JSON_KEY = "roche_saved_navigation_json"
    }
}

@Suppress("TooManyFunctions")
private class MainViewModelHost(private val vm: MainViewModel) : InboxReaderHost, SyncFeedHost {
    override val repository: RocheRepository
        get() = vm.repository

    override val settingsRepository: SettingsRepository
        get() = vm.settingsRepository

    override val navController: RocheNavController
        get() = vm.navController

    override val playerController: PodcastPlayerController
        get() = vm.playerController

    override val playbackOrchestrator: PodcastPlaybackOrchestrator
        get() = vm.playbackOrchestrator

    override fun currentTransientState(): TransientUiState = vm.transientState.value

    override fun updateTransient(transform: (TransientUiState) -> TransientUiState) {
        vm.transientState.update(transform)
    }

    override fun showStatusMessage(message: String) {
        vm.showStatusMessage(message)
    }

    override fun showUndoAction(event: UndoActionEvent) {
        vm.showUndoAction(event)
    }

    override suspend fun latestEntries(): List<InboxEntry> = vm.latestEntries()

    override suspend fun cleanupRemovedEntries(removedIds: Set<String>) {
        vm.cleanupRemovedEntries(removedIds)
    }

    override fun refreshOfflineSizes() {
        vm.refreshOfflineSizes()
    }

    override fun tryAcquireSyncLock(): Boolean = vm.tryAcquireSyncLock()

    override fun isManualRefreshing(): Boolean = vm.isManualRefreshing()

    override fun setManualRefreshing(refreshing: Boolean) {
        vm.setManualRefreshing(refreshing)
    }

    override suspend fun awaitSyncFinished() {
        vm.awaitSyncFinished()
    }

    override fun refreshLocalNetworkTier() {
        vm.refreshLocalNetworkTier()
    }

    override suspend fun awaitInitialLoad() {
        vm.shellState.first { !it.isInitialLoading }
    }

    override suspend fun syncActiveFeedPlayback(feedId: String, settings: PodcastFeedSettings) {
        vm.playbackOrchestrator.syncActiveFeedPlaybackSettings(
            playerController = vm.playerController,
            feedId = feedId,
            settings = settings,
        )
    }
}
