package com.grayvines.roche.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.savedstate.serialization.encodeToSavedState
import com.grayvines.roche.data.ReaderItemContent
import com.grayvines.roche.data.RocheRepository
import com.grayvines.roche.data.migrateLegacyNonAudioQueue
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.playback.AudioPlayerBackend
import com.grayvines.roche.playback.NoOpAudioPlayerBackend
import com.grayvines.roche.playback.PodcastPlaybackOrchestrator
import com.grayvines.roche.playback.PodcastPlayerController
import com.grayvines.roche.playback.PodcastPlayerState
import com.grayvines.roche.playback.createManagedPlayerController
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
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
) : ViewModel() {

    private val ownsPlayerController: Boolean = sharedPlayerController == null
    private val restoredNavState: SavedNavigationUiState? =
        savedStateHandle?.let(::restoreSavedNavigationState)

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
            initialState = restoredNavState?.toInitialReaderState() ?: ReaderFeatureState(),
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
            initialState = restoredNavState?.toInitialSearchState() ?: SearchFeatureState(),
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
            onShowStatusMessage = ::showStatusMessage,
            onShowUndoAction = ::showUndoAction,
            initialState = restoredNavState?.toInitialBoardsState() ?: BoardsFeatureState(),
        )
    private val rankSessionFeature =
        RankSessionFeatureModel(
            catalog = repository.catalog,
            settingsRepository = settingsRepository,
            onShowStatusMessage = ::showStatusMessage,
            onSessionOpened = { updateActiveModal { it.closeCatalogDetail() } },
        )
    private val queueFeature =
        QueueFeatureModel(
            inbox = repository.inbox,
            settingsRepository = settingsRepository,
            playerController = playerController,
            playbackOrchestrator = playbackOrchestrator,
            latestEntries = ::latestEntries,
            onCloseContextSheet = { updateActiveModal { it.clearEntryContext() } },
            onShowStatusMessage = ::showStatusMessage,
            onShowUndoAction = ::showUndoAction,
            onRefreshOfflineSizes = ::refreshOfflineSizes,
        )

    val drawLaunchEffects: Flow<CollectionDrawLaunchEffect> = drawLauncherFeature.drawLaunchEffects

    private val onDemandCatalogMetaFlow =
        combine(
            diaryFeature.diaryState,
            diaryFeature.detailLogsState,
            catalogCollectionFeature.activeCollectionState,
            catalogCollectionFeature.starredCollectionState,
            catalogCollectionFeature.activeWantQueueState,
        ) { _, _, _, _, _ ->
            currentOnDemandCatalogUiState()
        }

    private val catalogDetailAuxFlow =
        combine(
            catalogDetailFeature.loadedState,
            catalogDetailFeature.editingEntryState,
            catalogCollectionFeature.catalogBrowseState,
        ) { _, _, _ ->
            Unit
        }

    private val featureSlicesFlow =
        combine(
            readerFeature.state,
            searchFeature.state,
            boardsFeature.state,
            rankSessionFeature.session,
        ) { _, _, _, _ ->
            currentFeatureSlices()
        }

    private val auxUiMetaFlow =
        combine(
            drawLauncherFeature.resolvingMusicEntryId,
            settingsFeature.settingsHubResetTick,
            onDemandCatalogMetaFlow,
            catalogDetailAuxFlow,
            featureSlicesFlow,
        ) { _, _, _, _, _ ->
            currentAuxUiMeta()
        }

    private val baseUiStateFlow =
        combine(
                sharedSnapshotFlow,
                settingsFeature.settingsForUi,
                transientState,
                inboxFeedsFeature.syncAndOfflineMetaFlow,
                auxUiMetaFlow,
            ) { snapshot, settings, _, _, _ ->
                // Sample live in-memory StateFlows rather than combine()'s channel-buffered copies
                // so a background Room/DataStore emission cannot pair with a superseded transient
                // state (for example, an UndoLastArchive restore arriving before transientState's
                // undoEvent = null event drains from combine's internal channel).
                RootUiStateInput(
                    snapshot = snapshot,
                    settings = settings,
                    local = transientState.value,
                    features = currentFeatureSlices(),
                    syncMeta = inboxFeedsFeature.currentSyncAndOfflineMeta(),
                    auxMeta = currentAuxUiMeta(),
                )
            }
            .scan<RootUiStateInput, DerivedUiStateSlice?>(null, ::reduceDerivedUiStateSlice)
            .filterNotNull()
            .map { it.uiState }

    val uiState: StateFlow<MainUiState> =
        baseUiStateFlow.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            initialValue = buildInitialUiState(),
        )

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
        diaryFeature.startObserving(
            snapshotFlow = sharedSnapshotFlow,
            detailEntryIdFlow = transientState.map { it.catalogDetailEntryId },
        )
        catalogCollectionFeature.startObserving(
            snapshotFlow = sharedSnapshotFlow,
            transientFlow = transientState,
            searchFlow = searchFeature.state,
        )
        catalogDetailFeature.startObserving(
            snapshotFlow = sharedSnapshotFlow,
            detailStackFlow = transientState.map { it.catalogDetailStack },
            editingEntryIdFlow = transientState.map { it.editingCatalogEntryId },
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
        transientState.update { current ->
            val nextModal = current.activeModal.clearIfPlayerSheet()
            if (current.isPlayerFullscreenOpen || nextModal !== current.activeModal) {
                current.copy(isPlayerFullscreenOpen = false, activeModal = nextModal)
            } else {
                current
            }
        }
    }

    private fun currentSavedNavigationState(): SavedNavigationUiState =
        toSavedNavigationUiState(
            local = transientState.value,
            search = searchFeature.state.value,
            reader = readerFeature.state.value,
            boards = boardsFeature.state.value,
        )

    private fun currentFeatureSlices(): FeatureUiSlices =
        FeatureUiSlices(
            reader = readerFeature.state.value,
            search = searchFeature.state.value,
            boards = boardsFeature.state.value,
            rankSession = rankSessionFeature.session.value,
        )

    private fun currentOnDemandCatalogUiState(): OnDemandCatalogUiState {
        val loadedDetail = catalogDetailFeature.loadedState.value
        return OnDemandCatalogUiState(
            diary = diaryFeature.diaryState.value,
            catalogDetailLogs = diaryFeature.detailLogsState.value,
            activeCollection = catalogCollectionFeature.activeCollectionState.value,
            starredCollection = catalogCollectionFeature.starredCollectionState.value,
            activeWantQueue = catalogCollectionFeature.activeWantQueueState.value,
            catalogDetail = loadedDetail.detail,
            catalogDetailParsedMetadata = loadedDetail.parsedMetadata,
            editingCatalogEntry = catalogDetailFeature.editingEntryState.value,
            catalogBrowseSearch = catalogCollectionFeature.catalogBrowseState.value,
        )
    }

    private fun currentAuxUiMeta(): AuxUiMeta =
        AuxUiMeta(
            resolvingMusicEntryId = drawLauncherFeature.resolvingMusicEntryId.value,
            settingsHubResetTick = settingsFeature.settingsHubResetTick.value,
            onDemandCatalog = currentOnDemandCatalogUiState(),
        )

    private fun observeSettledStars() {
        viewModelScope.launch {
            observeSettledStarEntries(
                sharedSnapshotFlow,
                inboxReaderDelegate::reconcileOptimisticStars,
            )
        }
    }

    private fun observeActiveCollectionDraws() {
        viewModelScope.launch {
            prewarmAlbumDraws(sharedSnapshotFlow, repository::prewarmCollectionDraw)
        }
    }

    private fun buildInitialUiState(): MainUiState =
        buildInitialMainUiState(
            local = transientState.value,
            features = currentFeatureSlices(),
            cachedSettings = settingsRepository.latestSettings,
            cachedSnapshot = repository.latestSnapshot,
            syncStatus = repository.syncStatus.value,
        )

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
                .collectLatest(readerFeature::refreshActiveEpisodeNotes)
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
        applyFeatureUiTransitions(action)
        transientState.update { reduceUiAction(it, action) }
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
            MainAction.ResetSettingsToHub -> settingsFeature.requestResetToHub()
            is MainAction.LaunchCollectionDraw ->
                drawLauncherFeature.launchCollectionDraw(
                    draw = action.draw,
                    readableEntryIds = uiState.value.readableEntryIds,
                    onOpenReader = { entryId -> dispatch(MainAction.OpenReader(entryId)) },
                    onOpenList = { colId ->
                        dispatch(MainAction.OpenCompanionSection(CompanionSubTab.LISTS, colId))
                    },
                )
            is MainAction.EnrichAndLaunchMusicDraw ->
                drawLauncherFeature.enrichAndLaunchMusicDraw(action.draw)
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
        restored.selectedReaderEntryId?.let(readerFeature::hydrateEntryIfNeeded)
        val restoredBoardId = restored.selectedBoardReaderBoardId
        val restoredBoardExtId = restored.selectedBoardReaderExternalId
        if (restoredBoardId != null && restoredBoardExtId != null) {
            boardsFeature.loadBoardReader(restoredBoardId, restoredBoardExtId, null)
        }
        if (restored.isSearchOpen && restored.searchQuery.isNotBlank()) {
            searchFeature.scheduleWorkspaceSearch(restored.searchQuery)
        }
        if (hasRestoredSelection(restored)) {
            viewModelScope.launch { reconcileRestoredSelection(restored) }
        }
    }

    private fun hasRestoredSelection(restored: SavedNavigationUiState): Boolean =
        listOfNotNull(
                restored.selectedReaderEntryId,
                restored.selectedFeedId,
                restored.selectedBoardId,
                restored.selectedBoardReaderBoardId,
            )
            .isNotEmpty()

    private suspend fun reconcileRestoredSelection(restored: SavedNavigationUiState) {
        val missing = findMissingRestoredSelection(restored, sharedSnapshotFlow.first())
        readerFeature.pruneMissingReader(missing.readerId)
        if (missing.boardId != null || missing.boardReaderId != null) {
            boardsFeature.pruneMissingBoardSelection(missing.boardId, missing.boardReaderId)
        }
        if (missing.feedId != null) {
            transientState.update { current -> pruneMissingRestoredFeed(current, missing.feedId) }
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
        if (action is MainAction.ToggleStar) {
            val currentFav = resolveCurrentFavoriteState(action.entryId)
            if (currentFav != null) {
                val targetFav = !currentFav
                val inFlight = inboxReaderDelegate.inFlightStarCounts
                synchronized(inFlight) {
                    inFlight[action.entryId] = (inFlight[action.entryId] ?: 0) + 1
                }
                transientState.update { current ->
                    current.copy(
                        optimisticFavorites =
                            current.optimisticFavorites + (action.entryId to targetFav),
                        undoEvent = null,
                        statusBanner = if (targetFav) "Starred" else "Removed star",
                        messageSequence = current.messageSequence + 1,
                    )
                }
                viewModelScope.launch {
                    inboxReaderDelegate.performToggleStar(
                        entryId = action.entryId,
                        targetFavorite = targetFav,
                        bannerAlreadyShown = true,
                    )
                }
                return
            }
        }
        viewModelScope.launch { executeMutation(action) }
    }

    private suspend fun executeMutation(action: MainAction.Mutation) {
        when (action) {
            is MainAction.InboxReaderMutation -> inboxReaderDelegate.execute(action)
            is MainAction.SyncFeedMutation -> syncFeedDelegate.execute(action)
            is MainAction.CatalogMutation -> catalogActionsDelegate.execute(action)
            is MainAction.BoardMutation -> boardsFeature.execute(action)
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
        val currentQueue =
            (settingsRepository.latestSettings ?: settingsRepository.settings.first()).queueItemIds
        if (currentQueue.any { it in removedIds }) {
            settingsRepository.update { current ->
                current.copy(queueItemIds = current.queueItemIds.filterNot { it in removedIds })
            }
            playbackOrchestrator.syncActivePlayerQueueState(playerController)
        }
        val clearingActivePlayer = playerController.state.value.currentEntryId in removedIds
        if (clearingActivePlayer) {
            playerController.stopAndClear()
        }
        readerFeature.clearRemovedEntries(removedIds)
        transientState.update { current ->
            current.copy(
                activeModal =
                    current.activeModal.clearForRemovedEntries(removedIds, clearingActivePlayer),
                isPlayerFullscreenOpen =
                    if (clearingActivePlayer) false else current.isPlayerFullscreenOpen,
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
            )
                as T
        }
    }

    internal companion object {
        private const val STOP_TIMEOUT_MS = 5_000L
        internal const val SAVED_NAV_STATE_KEY = "roche_saved_navigation_state"
        internal const val SAVED_NAV_JSON_KEY = "roche_saved_navigation_json"
    }
}

private data class AuxUiMeta(
    val resolvingMusicEntryId: String?,
    val settingsHubResetTick: Int,
    val onDemandCatalog: OnDemandCatalogUiState,
)

private data class RootUiStateInput(
    val snapshot: com.grayvines.roche.data.RepositorySnapshot,
    val settings: Settings,
    val local: TransientUiState,
    val features: FeatureUiSlices,
    val syncMeta: SyncAndOfflineMeta,
    val auxMeta: AuxUiMeta,
)

private data class DerivedUiStateSlice(
    val rawEntries: List<InboxEntry>,
    val optimisticFavorites: Map<String, Boolean>,
    val activeFilter: com.grayvines.roche.model.InboxFilter,
    val queueItemIds: List<String>,
    val rawFeeds: List<com.grayvines.roche.model.FeedItem>,
    val rawCatalog: com.grayvines.roche.data.catalog.CatalogSnapshot,
    val normalizedQuery: String,
    val deepSearchQuery: String,
    val workspaceSearch: com.grayvines.roche.data.WorkspaceSearchResult,
    val entryProjections: EntryProjections,
    val scopeBuckets: InboxScopeBuckets,
    val queueEntries: List<InboxEntry>,
    val feedProjections: FeedProjections,
    val catalogProjections: CatalogProjections,
    val inProgressItems: List<InProgressItem>,
    val searchProjection: SearchProjection,
    val uiState: MainUiState,
)

private fun reduceDerivedUiStateSlice(
    prev: DerivedUiStateSlice?,
    input: RootUiStateInput,
): DerivedUiStateSlice {
    val entriesChanged = hasEntriesInputChanged(prev, input)
    val entryProj = resolveEntryProjectionsSlice(prev, input, entriesChanged)
    val buckets = resolveScopeBucketsSlice(prev, input, entryProj.entries, entriesChanged)
    val queue = resolveQueueSlice(prev, input, entryProj.entries, entriesChanged)
    val feedProj = resolveFeedProjectionsSlice(prev, input)
    val (catalogProj, inProgress) =
        resolveCatalogInProgress(prev, input, entryProj.entries, entriesChanged)
    val normQuery = input.features.search.searchQuery.trim().lowercase()
    val searchProj = resolveSearchSlice(prev, input, entryProj.entries, normQuery, entriesChanged)
    val inboxDerived = buildInboxDerivedState(entryProj, buckets, queue, feedProj, input.syncMeta)
    val uiState =
        assembleMainUiState(
            snapshot = input.snapshot,
            inboxDerived = inboxDerived,
            catalogProjections = catalogProj,
            searchProjection = searchProj,
            settings = input.settings,
            local = input.local,
            features = input.features,
            resolvingMusicEntryId = input.auxMeta.resolvingMusicEntryId,
            settingsHubResetTick = input.auxMeta.settingsHubResetTick,
            onDemandCatalog = input.auxMeta.onDemandCatalog,
            inProgressItems = inProgress,
        )
    return DerivedUiStateSlice(
        rawEntries = input.snapshot.entries,
        optimisticFavorites = input.local.optimisticFavorites,
        activeFilter = input.local.activeFilter,
        queueItemIds = input.settings.queueItemIds,
        rawFeeds = input.snapshot.feeds,
        rawCatalog = input.snapshot.catalog,
        normalizedQuery = normQuery,
        deepSearchQuery = input.features.search.deepSearchQuery,
        workspaceSearch = input.features.search.workspaceSearch,
        entryProjections = entryProj,
        scopeBuckets = buckets,
        queueEntries = queue,
        feedProjections = feedProj,
        catalogProjections = catalogProj,
        inProgressItems = inProgress,
        searchProjection = searchProj,
        uiState = uiState,
    )
}

private fun resolveFeedProjectionsSlice(
    prev: DerivedUiStateSlice?,
    input: RootUiStateInput,
): FeedProjections =
    if (prev == null || input.snapshot.feeds !== prev.rawFeeds) {
        buildFeedProjections(input.snapshot.feeds)
    } else {
        prev.feedProjections
    }

private fun resolveCatalogInProgress(
    prev: DerivedUiStateSlice?,
    input: RootUiStateInput,
    effectiveEntries: List<InboxEntry>,
    entriesChanged: Boolean,
): Pair<CatalogProjections, List<InProgressItem>> {
    val catalogChanged = prev == null || input.snapshot.catalog !== prev.rawCatalog
    val catalogProj =
        if (catalogChanged) {
            buildCatalogProjections(input.snapshot.catalog)
        } else {
            prev.catalogProjections
        }
    val inProgress =
        if (entriesChanged || catalogChanged) {
            computeInProgressItems(
                allEntries = effectiveEntries,
                activeStartedEntries = catalogProj.catalog.activeStartedEntries,
            )
        } else {
            prev.inProgressItems
        }
    return catalogProj to inProgress
}

private fun buildInboxDerivedState(
    entryProj: EntryProjections,
    buckets: InboxScopeBuckets,
    queue: List<InboxEntry>,
    feedProj: FeedProjections,
    syncMeta: SyncAndOfflineMeta,
): InboxFeedsDerivedState =
    InboxFeedsDerivedState(
        entryProjections = entryProj,
        scopeBuckets = buckets,
        queueEntries = queue,
        feedProjections = feedProj,
        offlineSizes = syncMeta.offlineSizes,
        syncStatus = syncMeta.syncStatus,
        isManualRefreshing = syncMeta.isManualRefreshing,
        isSyncActive = syncMeta.isSyncActive,
        inFlightOfflineEntryIds = syncMeta.inFlightOfflineEntryIds,
    )

private fun hasEntriesInputChanged(
    prev: DerivedUiStateSlice?,
    input: RootUiStateInput,
): Boolean =
    prev == null ||
        input.snapshot.entries !== prev.rawEntries ||
        input.local.optimisticFavorites != prev.optimisticFavorites

private fun resolveEntryProjectionsSlice(
    prev: DerivedUiStateSlice?,
    input: RootUiStateInput,
    entriesChanged: Boolean,
): EntryProjections =
    if (entriesChanged || prev == null) {
        buildEntryProjections(
            applyOptimisticFavorites(input.snapshot.entries, input.local.optimisticFavorites)
        )
    } else {
        prev.entryProjections
    }

private fun resolveScopeBucketsSlice(
    prev: DerivedUiStateSlice?,
    input: RootUiStateInput,
    effectiveEntries: List<InboxEntry>,
    entriesChanged: Boolean,
): InboxScopeBuckets =
    if (entriesChanged || prev == null || input.local.activeFilter != prev.activeFilter) {
        buildInboxScopeBuckets(effectiveEntries, input.local.activeFilter)
    } else {
        prev.scopeBuckets
    }

private fun resolveQueueSlice(
    prev: DerivedUiStateSlice?,
    input: RootUiStateInput,
    effectiveEntries: List<InboxEntry>,
    entriesChanged: Boolean,
): List<InboxEntry> =
    if (entriesChanged || prev == null || input.settings.queueItemIds != prev.queueItemIds) {
        computeQueueEntries(effectiveEntries, input.settings.queueItemIds)
    } else {
        prev.queueEntries
    }

private fun resolveSearchSlice(
    prev: DerivedUiStateSlice?,
    input: RootUiStateInput,
    effectiveEntries: List<InboxEntry>,
    normQuery: String,
    entriesChanged: Boolean,
): SearchProjection {
    val search = input.features.search
    val queryChanged =
        prev == null ||
            normQuery != prev.normalizedQuery ||
            search.deepSearchQuery != prev.deepSearchQuery
    val deepChanged = prev == null || search.workspaceSearch !== prev.workspaceSearch
    return if (entriesChanged || queryChanged || deepChanged) {
        buildSearchProjection(
            entries = effectiveEntries,
            normalizedQuery = normQuery,
            deepSearchQuery = search.deepSearchQuery,
            workspaceSearch = search.workspaceSearch,
        )
    } else {
        prev.searchProjection
    }
}

@Suppress("TooManyFunctions")
private class MainViewModelHost(private val vm: MainViewModel) : InboxReaderHost, SyncFeedHost {
    override val repository: RocheRepository
        get() = vm.repository

    override val settingsRepository: SettingsRepository
        get() = vm.settingsRepository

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
        vm.uiState.first { !it.isInitialLoading }
    }
}
