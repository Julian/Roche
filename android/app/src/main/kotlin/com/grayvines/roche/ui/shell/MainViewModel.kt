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
import com.grayvines.roche.model.inferContentType
import com.grayvines.roche.playback.AudioPlayerBackend
import com.grayvines.roche.playback.NoOpAudioPlayerBackend
import com.grayvines.roche.playback.PodcastPlaybackOrchestrator
import com.grayvines.roche.playback.PodcastPlayerController
import com.grayvines.roche.playback.PodcastPlayerState
import com.grayvines.roche.playback.cast.CastSessionManager
import com.grayvines.roche.playback.cast.ChromecastUiState
import com.grayvines.roche.playback.createManagedPlayerController
import com.grayvines.roche.playback.parseMetadataJsonChapters
import com.grayvines.roche.playback.smarttube.SmartTubeController
import com.grayvines.roche.playback.smarttube.SmartTubeUiState
import com.grayvines.roche.ui.boards.BoardsDestinationController
import com.grayvines.roche.ui.boards.BoardsUiState
import com.grayvines.roche.ui.boards.observeSettledBoardDismissNarrow
import com.grayvines.roche.ui.catalog.CatalogCollectionFeatureModel
import com.grayvines.roche.ui.catalog.CatalogDetailDestinationController
import com.grayvines.roche.ui.catalog.CatalogDetailFeatureModel
import com.grayvines.roche.ui.catalog.CatalogDetailUiState
import com.grayvines.roche.ui.catalog.CollectionDrawLauncherFeatureModel
import com.grayvines.roche.ui.catalog.ListsDestinationController
import com.grayvines.roche.ui.catalog.MusicLaunchEffect
import com.grayvines.roche.ui.diary.DiaryDestinationController
import com.grayvines.roche.ui.diary.DiaryFeatureModel
import com.grayvines.roche.ui.feeds.FeedsDestinationController
import com.grayvines.roche.ui.feeds.OfflineDestinationController
import com.grayvines.roche.ui.home.HomeDestinationController
import com.grayvines.roche.ui.inbox.InboxDestinationController
import com.grayvines.roche.ui.inbox.InboxFeedsFeatureModel
import com.grayvines.roche.ui.player.VideoLaunchEffect
import com.grayvines.roche.ui.queue.QueueDestinationController
import com.grayvines.roche.ui.queue.StarredDestinationController
import com.grayvines.roche.ui.ranking.ActiveRankSessionUiState
import com.grayvines.roche.ui.ranking.RankSessionAction
import com.grayvines.roche.ui.ranking.RankSessionFeatureModel
import com.grayvines.roche.ui.reader.ReaderDestinationController
import com.grayvines.roche.ui.reader.ReaderFeatureModel
import com.grayvines.roche.ui.reader.ReaderFeatureState
import com.grayvines.roche.ui.reader.ReaderUiState
import com.grayvines.roche.ui.reader.pickLongerReaderText
import com.grayvines.roche.ui.search.SearchDestinationController
import com.grayvines.roche.ui.search.SearchFeatureModel
import com.grayvines.roche.ui.search.SearchFeatureState
import com.grayvines.roche.ui.search.SearchUiState
import com.grayvines.roche.ui.settings.SettingsDestinationController
import com.grayvines.roche.ui.settings.SettingsUiState
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Lean shell coordinator owning app-wide Navigation 3 state, playback/cast controllers, sync
 * lifecycle, global snackbar/modals, and delegating per-destination state & narrow queries to
 * focused destination controllers.
 */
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
    private val castConnectConflictListener = createCastConnectConflictListener(this)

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

    private val catalogActionMutex = Mutex()
    internal val locallyDeletingFeedIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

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
    internal val drawLauncherFeature =
        CollectionDrawLauncherFeatureModel(
            scope = viewModelScope,
            resolveStreaming = repository::resolveCollectionDrawStreaming,
        )
    private var feedScopeFilterJob: Job? = null
    private var readerOpenJob: Job? = null
    internal val diaryFeature =
        DiaryFeatureModel(
            catalog = repository.catalog,
            beforeDiaryLoad = repository.domainStreams.beforeDomainLoad,
            computationDispatcher = repository.dispatchers.default,
        )
    private val catalogCollectionFeature =
        CatalogCollectionFeatureModel(
            catalog = repository.catalog,
            computationDispatcher = repository.dispatchers.default,
        )
    internal val catalogDetailFeature =
        CatalogDetailFeatureModel(
            catalog = repository.catalog,
            computationDispatcher = repository.dispatchers.default,
        )
    internal val searchFeature =
        SearchFeatureModel(
            scope = viewModelScope,
            inbox = repository.inbox,
            catalog = repository.catalog,
            isFeedsLoaded = { repository.domainStreams.latestSearch?.feedsLoaded == true },
            initialState =
                restoredNavState?.toInitialSearchState(restoredBackStack) ?: SearchFeatureState(),
        )
    private val autoEnrichAttemptedIds = LinkedHashSet<String>()
    private val rankSessionFeature =
        RankSessionFeatureModel(
            scope = viewModelScope,
            catalog = repository.catalog,
            settingsRepository = settingsRepository,
            onShowStatusMessage = ::showStatusMessage,
            onSessionOpened = {
                updateActiveModal { modal ->
                    modal.clearCatalogEntryContext().clearBoardContext()
                }
            },
            runSerialized = { block -> catalogActionMutex.withLock { block() } },
            metadataEnricher = createRankSessionMetadataEnricher(this, autoEnrichAttemptedIds),
            entriesStampFlow =
                repository.domainStreams.liveEntryExistenceStamp
                    .map { it.first }
                    .distinctUntilChanged(),
        )
    val rankSessionState: StateFlow<ActiveRankSessionUiState?> = rankSessionFeature.session
    internal val boardsFeature =
        createBoardsFeatureForHost(
            host = this,
            scope = viewModelScope,
            restoredNavState = restoredNavState,
            restoredBackStack = restoredBackStack,
            onOpenRankSession = { collectionIdOrSlug, focusEntryId ->
                rankSessionFeature.openSession(collectionIdOrSlug, focusEntryId)
            },
        )
    private val queueFeature = createQueueFeatureForHost(this)
    private val settingsFeature = createSettingsFeatureForHost(this)
    private val antennaPodImport = createAntennaPodCoordinatorForHost(this)
    internal val playbackController =
        createPlaybackControllerForHost(this, sharedCastSessionManager)
    private val castController =
        createCastControllerForHost(this, sharedCastSessionManager, sharedSmartTubeController)

    val musicLaunchEffects: Flow<MusicLaunchEffect> = drawLauncherFeature.musicLaunchEffects

    val videoLaunchEffects: Flow<VideoLaunchEffect> = castController.videoLaunchEffects

    private val destinationEnv =
        DestinationUiEnv(
            scope = viewModelScope,
            repository = repository,
            settingsRepository = settingsRepository,
            navBackStack = navController.backStack,
            transientState = transientState,
            inboxFeedsFeature = inboxFeedsFeature,
            stopTimeoutMillis = sliceStopTimeoutMillis,
            computationDispatcher = repository.dispatchers.default,
        )

    private val homeController = HomeDestinationController(destinationEnv, drawLauncherFeature)
    internal val inboxController = InboxDestinationController(destinationEnv)
    private val boardsController = BoardsDestinationController(destinationEnv, boardsFeature)
    private val listsController =
        ListsDestinationController(destinationEnv, catalogCollectionFeature, drawLauncherFeature)
    private val diaryController = DiaryDestinationController(destinationEnv, diaryFeature)
    private val queueController =
        QueueDestinationController(destinationEnv, catalogCollectionFeature)
    private val starredController =
        StarredDestinationController(destinationEnv, catalogCollectionFeature)
    private val feedsController = FeedsDestinationController(destinationEnv)
    private val offlineController = OfflineDestinationController(destinationEnv)
    private val readerController =
        ReaderDestinationController(destinationEnv, readerFeature, playerState)
    private val searchController =
        SearchDestinationController(destinationEnv, searchFeature, catalogCollectionFeature)
    private val settingsController = SettingsDestinationController(destinationEnv)
    private val modalController =
        ShellModalController(
            env = destinationEnv,
            boardsFeature = boardsFeature,
            diaryFeature = diaryFeature,
            catalogCollectionFeature = catalogCollectionFeature,
            catalogDetailFeature = catalogDetailFeature,
            searchFeature = searchFeature,
        )
    private val catalogDetailController =
        CatalogDetailDestinationController(
            env = destinationEnv,
            diaryFeature = diaryFeature,
            catalogCollectionFeature = catalogCollectionFeature,
            catalogDetailFeature = catalogDetailFeature,
            searchFeature = searchFeature,
            drawLauncherFeature = drawLauncherFeature,
        )

    val shellState: StateFlow<ShellUiState> =
        buildNarrowShellStateFlow(destinationEnv, rankSessionFeature)
    val homeState: StateFlow<HomeUiState> = homeController.state
    val inboxState: StateFlow<InboxUiState> = inboxController.state
    val boardsState: StateFlow<BoardsUiState> = boardsController.state
    val listsState: StateFlow<ListsUiState> = listsController.state
    val diaryState: StateFlow<DiaryScreenUiState> = diaryController.state
    val queueState: StateFlow<QueueUiState> = queueController.state
    val starredState: StateFlow<StarredUiState> = starredController.state
    val feedsState: StateFlow<FeedsUiState> = feedsController.state
    val offlineState: StateFlow<OfflineUiState> = offlineController.state
    val readerState: StateFlow<ReaderUiState> = readerController.state
    val searchState: StateFlow<SearchUiState> = searchController.state
    val settingsState: StateFlow<SettingsUiState> = settingsController.state
    val modalState: StateFlow<ModalUiState> = modalController.state
    val catalogDetailState: StateFlow<CatalogDetailUiState> = catalogDetailController.state

    internal val inboxReaderDelegate =
        MainInboxReaderDelegate(
            host = this,
            queueFeature = queueFeature,
            readerFeature = readerFeature,
            searchFeature = searchFeature,
            boardsFeature = boardsFeature,
        )
    internal val syncFeedDelegate =
        MainSyncFeedDelegate(
            host = this,
            settingsFeature = settingsFeature,
            antennaPodImport = antennaPodImport,
        )
    internal val catalogActionsDelegate =
        MainCatalogActionsDelegate(
            host = this,
            rankSessionFeature = rankSessionFeature,
            catalogActionMutex = catalogActionMutex,
            autoEnrichAttemptedIds = autoEnrichAttemptedIds,
        )

    init {
        savedStateHandle?.setSavedStateProvider(SAVED_NAV_STATE_KEY) {
            encodeToSavedState(
                SavedNavigationUiState.serializer(),
                currentSavedNavigationState(),
            )
        }
        playerController.setUiErrorListener(uiErrorListener)
        playerController.setCastConnectConflictListener(castConnectConflictListener)
        if (settingsRepository.latestSettings != null) {
            playbackOrchestrator.syncPlayerFromLatestSettings(playerController)
        }
        if (!playerController.hasBackgroundObserver) {
            playbackOrchestrator.startBackgroundObservers(
                scope = viewModelScope,
                playerController = playerController,
            )
        }
        observeActiveEpisodeNotes()
        observeActiveCollectionDraws()
        observeSettledStars()
        observeSettledArchives()
        observeSettledBoards()
        observeRemovedActiveReader()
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
            observeSettledOptimisticEntriesNarrow(
                transientState = transientState,
                domainStreams = repository.domainStreams,
                finishTick = inboxReaderDelegate.starSettlementTick,
                hasOptimisticEntries = { it.optimisticFavorites.isNotEmpty() },
                onCheckSettlement = inboxReaderDelegate::reconcileOptimisticStars,
            )
        }
    }

    private fun observeSettledArchives() {
        viewModelScope.launch {
            observeSettledOptimisticEntriesNarrow(
                transientState = transientState,
                domainStreams = repository.domainStreams,
                finishTick = inboxReaderDelegate.archiveSettlementTick,
                hasOptimisticEntries = { it.optimisticArchives.isNotEmpty() },
                onCheckSettlement = inboxReaderDelegate::reconcileOptimisticArchives,
            )
        }
    }

    private fun observeSettledBoards() {
        viewModelScope.launch {
            observeSettledBoardDismissNarrow(
                boardsState = boardsFeature.state,
                domainStreams = repository.domainStreams,
                finishTick = boardsFeature.dismissSettlementTick,
                onCheckSettlement = boardsFeature::reconcileOptimisticDismiss,
            )
        }
    }

    private fun observeRemovedActiveReader() {
        viewModelScope.launch { observeRemovedActiveReaderNarrow(this@MainViewModel) }
        viewModelScope.launch { observeRemovedScopedFeedNarrow(this@MainViewModel) }
        viewModelScope.launch { observeRemovedFeedContextModalNarrow(this@MainViewModel) }
        viewModelScope.launch { observeCatalogDetailLifecycleNarrow(this@MainViewModel) }
    }

    private fun observeActiveCollectionDraws() {
        viewModelScope.launch {
            repository.domainStreams.enabledAlbumDraws.collect { draws ->
                draws.forEach { draw -> repository.prewarmCollectionDraw(draw) }
            }
        }
    }

    internal suspend fun readSavedBearerToken(): String = settingsRepository.readBearerToken()

    internal suspend fun awaitBackgroundUiWorkForTest() {
        searchFeature.awaitSearchForTest()
    }

    override fun onCleared() {
        antennaPodImport.cleanupStagedFile()
        inboxReaderDelegate.cancelAddSheetSubmission()
        searchFeature.cancelSearch()
        drawLauncherFeature.cancelPendingResolve()
        feedScopeFilterJob?.cancel()
        boardsFeature.cancelBoardReaderLoad()
        playerController.clearUiErrorListener(uiErrorListener)
        playerController.clearCastConnectConflictListener(castConnectConflictListener)
        if (ownsPlayerController) {
            playerController.releaseController()
        }
    }

    private fun observeActiveEpisodeNotes() {
        viewModelScope.launch { observeActiveEpisodeNotesForHost(this@MainViewModel) }
    }

    private fun refreshActivePlayerChapters(entryId: String, content: ReaderItemContent) {
        val base = peekCachedEntry(entryId)
        if (parseMetadataJsonChapters(base?.metadataJson).isNotEmpty()) return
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
        if (action is MainAction.OpenReader && !action.forceArticleView && !action.exactEdition) {
            val existing = peekCachedEntry(action.entryId)
            if (existing?.contentType == ContentType.AUDIO && !existing.hasLinkedVideo) {
                cancelReaderOpenJob()
                readerOpenJob = viewModelScope.launch {
                    openCanonicalAudioOrReaderForHost(
                        this@MainViewModel,
                        action.entryId,
                        action.push,
                    )
                }
                return
            }
        }
        val previousTab = navController.current().activeTab
        val wasFeedScoped = navController.current().selectedFeedId != null
        if (shouldCancelFeedScopeFilterFallback(action)) {
            feedScopeFilterJob?.cancel()
            feedScopeFilterJob = null
        }
        applyFeatureUiTransitions(action)
        val prevModal = transientState.value.activeModal
        transientState.update {
            reduceUiAction(
                state = it,
                action = action,
                currentTab = previousTab,
                isFeedScoped = wasFeedScoped,
            )
        }
        dispatchNavigationTransition(
            action = action,
            navController = navController,
            activeAudioEntryId = playerController.state.value.currentEntryId,
        )
        handleReplacedModalCleanup(
            prevModal = prevModal,
            nextModal = transientState.value.activeModal,
            onCleanupAntennaPod = antennaPodImport::cleanupStagedFile,
            onCancelAddSheet = inboxReaderDelegate::cancelAddSheetSubmission,
        )
        handleUiSideEffects(action)
    }

    private fun applyFeatureUiTransitions(action: MainAction.Ui) {
        applyInboxPaginationAndRankTransition(action, inboxController, rankSessionFeature)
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
            is MainAction.OpenReader ->
                launchReaderOpenSideEffects(action.entryId, action.exactEdition)
            MainAction.CloseReader -> handleCloseReaderSideEffectsForHost(this)
            is MainAction.OpenBoardReader -> cancelReaderOpenJob()
            is MainAction.OpenCatalogDetail -> reconcileUnwoundReadersForHost(this)
            is MainAction.FilterByFeed ->
                action.feedId?.let { feedId ->
                    feedScopeFilterJob = launchFeedScopeFilterFallbackForHost(this, feedId)
                }
            MainAction.LoadMoreCatalogSearch -> loadMoreCatalogSearch()
            is MainAction.LaunchCollectionDraw -> launchCollectionDrawForHost(this, action)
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

    internal fun clearReaderOpenJobRef() {
        readerOpenJob = null
    }

    internal fun cancelReaderOpenJob() {
        readerOpenJob?.cancel()
        readerOpenJob = null
    }

    private fun launchReaderOpenSideEffects(entryId: String, exactEdition: Boolean) {
        cancelReaderOpenJob()
        if (exactEdition) {
            readerFeature.hydrateEntryIfNeeded(entryId)
            viewModelScope.launch { repository.inbox.setReadState(entryId, true) }
            return
        }
        readerOpenJob = viewModelScope.launch {
            openCanonicalReaderEditionForHost(this@MainViewModel, entryId)
        }
    }

    private fun restoreNavigationSideEffects(restored: SavedNavigationUiState) {
        restoreNavigationSideEffectsForHost(this, restored, restoredBackStack)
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
        dismissSheetImmediatelyForMutation(this, action)
        val optimisticOp = prepareOptimisticMutationForHost(this, action)
        if (optimisticOp != null) {
            viewModelScope.launch { optimisticOp() }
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

    internal fun resolveCurrentFavoriteState(entryId: String): Boolean? =
        transientState.value.optimisticFavorites[entryId] ?: peekCachedEntry(entryId)?.isFavorite

    internal fun peekCachedEntry(entryId: String): InboxEntry? =
        repository.domainStreams.recentEntries.get(entryId)

    internal suspend fun awaitPendingArchiveWrites() {
        inboxReaderDelegate.awaitPendingArchiveWrites()
    }

    internal suspend fun cleanupRemovedEntries(
        removedIds: Set<String>,
        evictFromAudioQueue: Boolean = true,
        evictFromRecentCache: Boolean = true,
        closeUiForIds: Set<String> = removedIds,
        closeCatalogDetail: Boolean = false,
    ) {
        if (evictFromRecentCache) {
            repository.domainStreams.recentEntries.removeAll(removedIds)
            searchFeature.removeWorkspaceSearchEntries(removedIds)
            inboxController.removeRetainedEntries(removedIds)
        }
        cleanupRemovedEntriesForHost(
            host = this,
            removedIds = removedIds,
            evictFromAudioQueue = evictFromAudioQueue,
            closeUiForIds = closeUiForIds,
            closeCatalogDetail = closeCatalogDetail,
        )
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

internal suspend fun openCanonicalAudioOrReaderForHost(
    host: MainViewModel,
    entryId: String,
    push: Boolean = false,
) {
    val targetId = host.repository.rebroadcast.resolveCanonicalLatestEditionId(entryId)
    if (targetId == entryId) {
        host.playbackController.playAudioEntry(entryId = targetId, openFullscreen = true)
        return
    }
    val resolved = host.repository.inbox.loadInboxEntry(targetId)
    if (canLaunchAudioFullscreenDirectly(resolved)) {
        host.playbackController.playAudioEntry(entryId = targetId, openFullscreen = true)
    } else {
        host.clearReaderOpenJobRef()
        host.dispatch(
            MainAction.OpenReader(
                entryId = targetId,
                forceArticleView = true,
                exactEdition = true,
                push = push,
            )
        )
    }
}

internal suspend fun openCanonicalReaderEditionForHost(host: MainViewModel, entryId: String) {
    val resolvedId = host.repository.rebroadcast.resolveCanonicalLatestEditionId(entryId)
    val targetId =
        if (resolvedId != entryId) {
            if (host.navController.redirectReaderToCanonicalEdition(entryId, resolvedId)) {
                host.readerFeature.redirectReader(entryId, resolvedId)
                resolvedId
            } else {
                host.readerFeature.clearHydrating(entryId)
                return
            }
        } else {
            if (host.navController.current().selectedReaderEntryId != entryId) {
                host.readerFeature.clearHydrating(entryId)
                return
            }
            entryId
        }
    host.readerFeature.hydrateEntryIfNeeded(targetId)
    host.repository.inbox.setReadState(targetId, true)
}

internal fun applyInboxPaginationAndRankTransition(
    action: MainAction.Ui,
    inboxController: InboxDestinationController,
    rankSessionFeature: RankSessionFeatureModel,
) {
    if (action is MainAction.FilterByFeed && action.feedId != null) {
        rankSessionFeature.closeSession()
    }
    when (action) {
        MainAction.LoadMoreInbox -> inboxController.loadMore()
        is MainAction.SelectFilter,
        is MainAction.SelectInboxFormatFilter,
        is MainAction.FilterByFeed,
        is MainAction.FilterByTag -> inboxController.resetPagination()
        else -> Unit
    }
}

internal fun handleReplacedModalCleanup(
    prevModal: ActiveModalSheet?,
    nextModal: ActiveModalSheet?,
    onCleanupAntennaPod: () -> Unit,
    onCancelAddSheet: () -> Unit,
) {
    if (
        prevModal is ActiveModalSheet.AntennaPodImport &&
            nextModal !is ActiveModalSheet.AntennaPodImport
    ) {
        onCleanupAntennaPod()
    }
    if (
        prevModal is ActiveModalSheet.AddUrlOrFeed &&
            nextModal.addUrlOrFeed?.instanceId != prevModal.instanceId
    ) {
        onCancelAddSheet()
    }
}

internal fun canLaunchAudioFullscreenDirectly(entry: InboxEntry?): Boolean {
    if (entry == null || entry.hasLinkedVideo || entry.contentType != ContentType.AUDIO) {
        return false
    }
    val hasExplicitStream =
        entry.isCachedOffline ||
            !entry.audioUrl.isNullOrBlank() ||
            entry.isPodcastEpisode && !entry.videoUrl.isNullOrBlank() ||
            inferContentType(entry.url) == ContentType.AUDIO
    return entry.isPlayableAudio && hasExplicitStream
}
