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
import com.grayvines.roche.ui.boards.BoardsUiState
import com.grayvines.roche.ui.catalog.CatalogCollectionFeatureModel
import com.grayvines.roche.ui.catalog.CatalogDetailFeatureModel
import com.grayvines.roche.ui.catalog.CollectionDrawLauncherFeatureModel
import com.grayvines.roche.ui.catalog.MusicLaunchEffect
import com.grayvines.roche.ui.diary.DiaryFeatureModel
import com.grayvines.roche.ui.inbox.InboxFeedsFeatureModel
import com.grayvines.roche.ui.player.VideoLaunchEffect
import com.grayvines.roche.ui.ranking.ActiveRankSessionUiState
import com.grayvines.roche.ui.ranking.RankSessionAction
import com.grayvines.roche.ui.ranking.RankSessionFeatureModel
import com.grayvines.roche.ui.reader.ReaderFeatureModel
import com.grayvines.roche.ui.reader.ReaderFeatureState
import com.grayvines.roche.ui.reader.ReaderUiState
import com.grayvines.roche.ui.reader.pickLongerReaderText
import com.grayvines.roche.ui.search.SearchFeatureModel
import com.grayvines.roche.ui.search.SearchFeatureState
import com.grayvines.roche.ui.search.SearchUiState
import com.grayvines.roche.ui.settings.SettingsUiState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class MainViewModel
internal constructor(
    internal val repository: RocheRepository,
    internal val settingsRepository: SettingsRepository,
    playerBackend: AudioPlayerBackend = NoOpAudioPlayerBackend(),
    sharedPlayerController: PodcastPlayerController? = null,
    private val savedStateHandle: SavedStateHandle? = null,
    sharedPlaybackOrchestrator: PodcastPlaybackOrchestrator? = null,
    sharedCastSessionManager: CastSessionManager? = null,
    sharedSmartTubeController: SmartTubeController? = null,
    sliceStopTimeoutMillis: Long = SLICE_STOP_TIMEOUT_MS,
    initialSavedNavigationState: SavedNavigationUiState? = null,
) : ViewModel() {

    private val ownsPlayerController: Boolean = sharedPlayerController == null
    private val restoredNavState: SavedNavigationUiState? =
        initialSavedNavigationState ?: savedStateHandle?.let(::restoreSavedNavigationState)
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
            restoredNavState?.toInitialTransientUiState(repository.sync.currentNetworkTier())
                ?: TransientUiState(localNetworkTier = repository.sync.currentNetworkTier())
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

    private val catalogActionMutex = Mutex()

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
            scope = viewModelScope,
            catalog = repository.catalog,
            settingsRepository = settingsRepository,
            onShowStatusMessage = ::showStatusMessage,
            onSessionOpened = {
                updateActiveModal { modal ->
                    modal.closeCatalogDetail().clearCatalogEntryContext().clearBoardContext()
                }
            },
            runSerialized = { block -> catalogActionMutex.withLock { block() } },
        )
    val rankSessionState: StateFlow<ActiveRankSessionUiState?> = rankSessionFeature.session
    internal val boardsFeature =
        createBoardsFeatureForHost(
            host = this,
            scope = viewModelScope,
            restoredNavState = restoredNavState,
            restoredBackStack = restoredBackStack,
            onOpenRankSession = rankSessionFeature::openSession,
        )
    private val queueFeature = createQueueFeatureForHost(this)
    private val settingsFeature = createSettingsFeatureForHost(this)
    private val antennaPodImport = createAntennaPodCoordinatorForHost(this)
    private val playbackController = createPlaybackControllerForHost(this)
    private val castController =
        createCastControllerForHost(this, sharedCastSessionManager, sharedSmartTubeController)

    val musicLaunchEffects: Flow<MusicLaunchEffect> = drawLauncherFeature.musicLaunchEffects

    val videoLaunchEffects: Flow<VideoLaunchEffect> = castController.videoLaunchEffects

    private val sliceStore =
        MainUiSliceStore(
            MainUiSliceDeps(
                scope = viewModelScope,
                sharedSnapshotFlow = sharedSnapshotFlow,
                latestSnapshot = { repository.latestSnapshot },
                settingsRepository = settingsRepository,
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

    private val inboxReaderDelegate =
        MainInboxReaderDelegate(
            host = this,
            queueFeature = queueFeature,
            readerFeature = readerFeature,
            searchFeature = searchFeature,
            boardsFeature = boardsFeature,
        )
    private val syncFeedDelegate =
        MainSyncFeedDelegate(
            host = this,
            settingsFeature = settingsFeature,
            antennaPodImport = antennaPodImport,
        )
    private val catalogActionsDelegate =
        MainCatalogActionsDelegate(
            host = this,
            rankSessionFeature = rankSessionFeature,
            catalogActionMutex = catalogActionMutex,
        )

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
        restoredNavState?.let(::restoreNavigationSideEffects)
    }

    internal fun updateActiveModal(transform: (ActiveModalSheet?) -> ActiveModalSheet?) {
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

    internal fun currentSavedNavigationState(): SavedNavigationUiState =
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
            observeRemovedActiveReaderForHost(sharedSnapshotFlow, this@MainViewModel)
        }
    }

    private fun observeActiveCollectionDraws() {
        viewModelScope.launch {
            prewarmAlbumDraws(sharedSnapshotFlow, repository::prewarmCollectionDraw)
        }
    }

    internal suspend fun readSavedBearerToken(): String = settingsRepository.readBearerToken()

    internal suspend fun awaitBackgroundUiWorkForTest() {
        searchFeature.awaitSearchForTest()
    }

    override fun onCleared() {
        antennaPodImport.cleanupStagedFile()
        searchFeature.cancelSearch()
        drawLauncherFeature.cancelPendingResolve()
        boardsFeature.cancelBoardReaderLoad()
        playerController.clearUiErrorListener(uiErrorListener)
        if (ownsPlayerController) {
            playerController.releaseController()
        }
    }

    private fun observeActiveEpisodeNotes() {
        viewModelScope.launch { observeActiveEpisodeNotesForHost(this@MainViewModel) }
    }

    private fun refreshActivePlayerChapters(entryId: String, content: ReaderItemContent) {
        val base = peekLatestEntries().firstOrNull { it.id == entryId }
        playerController.refreshChaptersFromNotes(
            entryId = entryId,
            pickLongerReaderText(content.contentHtml, base?.contentHtml),
            pickLongerReaderText(content.contentText, base?.contentText),
            pickLongerReaderText(content.summary, base?.summary),
        )
    }

    fun dispatch(action: MainAction) {
        when (action) {
            is MainAction.Ui -> handleUiAction(action)
            MainAction.CancelSync -> syncFeedDelegate.cancelForegroundSync()
            is MainAction.Mutation -> handleMutationAction(action)
        }
    }

    fun dispatchRank(action: RankSessionAction) {
        rankSessionFeature.dispatch(action)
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
                    playbackController.playAudioEntry(
                        entryId = action.entryId,
                        openFullscreen = true,
                    )
                }
                return
            }
        }
        val previousTab = navController.current().activeTab
        applyFeatureUiTransitions(action)
        val prevModal = transientState.value.activeModal
        transientState.update { reduceUiAction(it, action, currentTab = previousTab) }
        dispatchNavigationTransition(
            action = action,
            navController = navController,
            activeAudioEntryId = playerController.state.value.currentEntryId,
        )
        if (
            prevModal is ActiveModalSheet.AntennaPodImport &&
                transientState.value.activeModal !is ActiveModalSheet.AntennaPodImport
        ) {
            antennaPodImport.cleanupStagedFile()
        }
        handleUiSideEffects(action)
    }

    private fun applyFeatureUiTransitions(action: MainAction.Ui) {
        dispatchFeatureUiTransition(
            action = action,
            boardsFeature = boardsFeature,
            readerFeature = readerFeature,
            searchFeature = searchFeature,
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
                    readableEntryIds = peekLatestEntries().mapTo(HashSet()) { it.id },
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
        viewModelScope.launch { repository.inbox.setReadState(entryId, true) }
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

    private suspend fun reconcileRestoredSelection(restored: SavedNavigationUiState) {
        val missing = findMissingRestoredSelection(restored, sharedSnapshotFlow.first())
        navController.pruneMissing(missing.readerId, missing.feedId, missing.boardReaderId)
        readerFeature.pruneMissingReader(missing.readerId)
        if (missing.boardId != null || missing.boardReaderId != null) {
            boardsFeature.pruneMissingBoardSelection(missing.boardId, missing.boardReaderId)
        }
    }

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
            is MainAction.PlaybackMutation -> playbackController.execute(action)
            is MainAction.EntryMutation -> inboxReaderDelegate.executeEntryMutation(action)
            is MainAction.QueueFeedAudioMutation ->
                inboxReaderDelegate.executeQueueFeedAudioMutation(action)
            is MainAction.SettingsServerAction -> settingsFeature.execute(action)
            is MainAction.FeedSyncAction -> syncFeedDelegate.execute(action)
            is MainAction.CatalogMutation -> catalogActionsDelegate.execute(action)
            is MainAction.BoardMutation -> boardsFeature.execute(action)
            is MainAction.CastMutation -> castController.execute(action)
        }
    }

    private fun resolveCurrentFavoriteState(entryId: String): Boolean? =
        transientState.value.optimisticFavorites[entryId]
            ?: peekLatestEntries().firstOrNull { it.id == entryId }?.isFavorite

    internal suspend fun latestEntries(): List<InboxEntry> =
        repository.latestSnapshot?.entries ?: repository.snapshot.first().entries

    internal fun peekLatestEntries(): List<InboxEntry> =
        repository.latestSnapshot?.entries
            ?: sharedSnapshotFlow.replayCache.lastOrNull()?.entries.orEmpty()

    internal suspend fun cleanupRemovedEntries(removedIds: Set<String>) {
        cleanupRemovedEntriesForHost(this, removedIds)
    }

    internal suspend fun exportOpmlXml(): Result<String> = repository.feeds.exportOpml()

    internal suspend fun performImportOpml(opmlXml: String) {
        syncFeedDelegate.performImportOpml(opmlXml)
    }

    internal fun showStatusMessage(message: String) {
        transientState.update { current ->
            current.copy(
                undoEvent = null,
                statusBanner = message,
                messageSequence = current.messageSequence + 1,
            )
        }
    }

    internal fun showUndoAction(event: UndoActionEvent) {
        transientState.update { current ->
            current.copy(
                undoEvent = event,
                statusBanner = null,
                messageSequence = current.messageSequence + 1,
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
        val tier = repository.sync.currentNetworkTier()
        transientState.update { it.copy(localNetworkTier = tier) }
    }

    internal fun currentTransientState(): TransientUiState = transientState.value

    internal fun updateTransient(transform: (TransientUiState) -> TransientUiState) {
        transientState.update(transform)
    }

    internal suspend fun awaitInitialLoad() {
        shellState.first { !it.isInitialLoading }
    }

    internal suspend fun syncActiveFeedPlayback(feedId: String, settings: PodcastFeedSettings) {
        playbackOrchestrator.syncActiveFeedPlaybackSettings(
            playerController = playerController,
            feedId = feedId,
            settings = settings,
        )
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
    }
}
