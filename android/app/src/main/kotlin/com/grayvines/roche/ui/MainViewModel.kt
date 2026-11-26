package com.grayvines.roche.ui

import android.os.Bundle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.savedstate.serialization.decodeFromSavedState
import androidx.savedstate.serialization.encodeToSavedState
import com.grayvines.roche.core.coreJson
import com.grayvines.roche.data.ReaderItemContent
import com.grayvines.roche.data.RocheRepository
import com.grayvines.roche.data.catalog.EntryKind
import com.grayvines.roche.data.migrateLegacyNonAudioQueue
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.data.settings.redactedForUi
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
            repository = repository,
        )
    private val readerFeature =
        ReaderFeatureModel(
            scope = viewModelScope,
            repository = repository,
            transientState = transientState,
            activePlayerIdProvider = { playerController.state.value.currentEntryId },
            onActivePlayerNotesUpdated = ::refreshActivePlayerChapters,
        )
    private val catalogRankFeature =
        CatalogRankFeatureModel(
            scope = viewModelScope,
            repository = repository,
        )
    private val diaryFeature =
        DiaryFeatureModel(
            scope = viewModelScope,
            repository = repository,
        )
    private val catalogCollectionFeature =
        CatalogCollectionFeatureModel(
            scope = viewModelScope,
            repository = repository,
        )
    private val catalogDetailFeature =
        CatalogDetailFeatureModel(
            scope = viewModelScope,
            repository = repository,
        )
    private val searchFeature =
        SearchFeatureModel(
            scope = viewModelScope,
            repository = repository,
            transientState = transientState,
        )

    val drawLaunchEffects: Flow<CollectionDrawLaunchEffect> = catalogRankFeature.drawLaunchEffects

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
            catalogDetailFeature.detailState,
            catalogDetailFeature.editingEntryState,
            catalogCollectionFeature.catalogBrowseState,
        ) { _, _, _ ->
            Unit
        }

    private val auxUiMetaFlow =
        combine(
            catalogRankFeature.resolvingMusicEntryId,
            settingsFeature.settingsHubResetTick,
            onDemandCatalogMetaFlow,
            catalogDetailAuxFlow,
        ) { _, _, _, _ ->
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
    private val inboxReaderDelegate = MainInboxReaderDelegate(delegateHost)
    private val syncFeedDelegate = MainSyncFeedDelegate(delegateHost)
    private val catalogActionsDelegate = MainCatalogActionsDelegate(delegateHost)
    private val boardsDelegate = MainBoardsDelegate(delegateHost, viewModelScope)

    init {
        savedStateHandle?.setSavedStateProvider(SAVED_NAV_STATE_KEY) {
            encodeToSavedState(
                SavedNavigationUiState.serializer(),
                transientState.value.toSavedNavigationUiState(),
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
        )
        catalogDetailFeature.startObserving(
            snapshotFlow = sharedSnapshotFlow,
            transientFlow = transientState,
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

    private fun currentOnDemandCatalogUiState(): OnDemandCatalogUiState =
        OnDemandCatalogUiState(
            diary = diaryFeature.diaryState.value,
            catalogDetailLogs = diaryFeature.detailLogsState.value,
            activeCollection = catalogCollectionFeature.activeCollectionState.value,
            starredCollection = catalogCollectionFeature.starredCollectionState.value,
            activeWantQueue = catalogCollectionFeature.activeWantQueueState.value,
            catalogDetail = catalogDetailFeature.detailState.value,
            editingCatalogEntry = catalogDetailFeature.editingEntryState.value,
            catalogBrowseSearch = catalogCollectionFeature.catalogBrowseState.value,
        )

    private fun currentAuxUiMeta(): AuxUiMeta =
        AuxUiMeta(
            resolvingMusicEntryId = catalogRankFeature.resolvingMusicEntryId.value,
            settingsHubResetTick = settingsFeature.settingsHubResetTick.value,
            onDemandCatalog = currentOnDemandCatalogUiState(),
        )

    private fun observeSettledStars() {
        viewModelScope.launch {
            sharedSnapshotFlow
                .map { snap -> snap.entries.associate { it.id to it.isFavorite } }
                .distinctUntilChanged()
                .collect { persistedById ->
                    inboxReaderDelegate.reconcileOptimisticStars(persistedById)
                }
        }
    }

    private fun observeActiveCollectionDraws() {
        viewModelScope.launch {
            sharedSnapshotFlow
                .map { snap ->
                    snap.catalog.generators
                        .filter { it.enabled }
                        .mapNotNull { it.currentDraw }
                        .filter { it.kind == EntryKind.ALBUM }
                }
                .distinctUntilChanged()
                .collect { draws ->
                    draws.forEach { draw -> repository.prewarmCollectionDraw(draw) }
                }
        }
    }

    private fun buildInitialUiState(): MainUiState {
        val local = transientState.value
        val cachedSettings = settingsRepository.latestSettings
        val cachedSnapshot =
            repository.latestSnapshot
                ?: return MainUiState(
                    activeTab = local.activeTab,
                    activeFilter = local.activeFilter,
                    isSearchOpen = local.isSearchOpen,
                    searchQuery = local.searchQuery,
                    selectedTag = local.selectedTag,
                    selectedFeedId = local.selectedFeedId,
                    scopeOriginTab = local.scopeOriginTab,
                    selectedReaderEntryId = local.selectedReaderEntryId,
                    hydratingEntryIds = local.hydratingEntryIds,
                    syncStatus = repository.syncStatus.value,
                    companionSubTab = local.companionSubTab,
                    selectedCatalogCollectionId = local.selectedCatalogCollectionId,
                    selectedWantCollectionId = local.selectedWantCollectionId,
                    selectedBoardId = local.selectedBoardId,
                    boardStreamFilter = local.boardStreamFilter,
                    selectedBoardReaderBoardId = local.selectedBoardReaderBoardId,
                    selectedBoardReaderExternalId = local.selectedBoardReaderExternalId,
                    boardReaderState = local.boardReaderState,
                    isPlayerFullscreenOpen = local.isPlayerFullscreenOpen,
                    isPlayerSpeedSheetOpen = local.isPlayerSpeedSheetOpen,
                    activePlayerDrawerTab = local.activePlayerDrawerTab,
                    localNetworkTier = local.localNetworkTier,
                    settings = (cachedSettings ?: Settings()).redactedForUi(),
                    hasBearerToken = cachedSettings?.bearerToken?.isNotBlank() == true,
                    isInitialLoading = true,
                )
        return buildMainUiState(
            snapshot = cachedSnapshot,
            settings = cachedSettings ?: Settings(),
            local = local,
            localNetworkTier = local.localNetworkTier,
            syncStatus = repository.syncStatus.value,
        )
    }

    internal suspend fun readSavedBearerToken(): String = settingsFeature.readSavedBearerToken()

    internal suspend fun awaitBackgroundUiWorkForTest() {
        searchFeature.awaitSearchForTest()
    }

    override fun onCleared() {
        searchFeature.cancelSearch()
        catalogRankFeature.cancelPendingResolve()
        boardsDelegate.cancelBoardReaderLoad()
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
        transientState.update { reduceUiAction(it, action) }
        handleUiSideEffects(action)
    }

    private fun handleUiSideEffects(action: MainAction.Ui) {
        if (
            diaryFeature.handleUiAction(action) || catalogCollectionFeature.handleUiAction(action)
        ) {
            return
        }
        when (action) {
            is MainAction.OpenReader -> openReaderAndCancelBoardLoad(action.entryId)
            is MainAction.OpenBoardReader ->
                boardsDelegate.loadBoardReader(action.boardId, action.externalId, action.item)
            MainAction.CloseBoardReader -> boardsDelegate.cancelBoardReaderLoad()
            is MainAction.UpdateSearchQuery -> handleUpdateSearchQuery(action.query)
            MainAction.LoadMoreCatalogSearch -> loadMoreCatalogSearch()
            MainAction.ResetSettingsToHub -> settingsFeature.requestResetToHub()
            is MainAction.LaunchCollectionDraw ->
                catalogRankFeature.launchCollectionDraw(
                    draw = action.draw,
                    readableEntryIds = uiState.value.readableEntryIds,
                    onOpenReader = { entryId -> dispatch(MainAction.OpenReader(entryId)) },
                    onOpenList = { colId ->
                        dispatch(MainAction.OpenCompanionSection(CompanionSubTab.LISTS, colId))
                    },
                )
            is MainAction.EnrichAndLaunchMusicDraw ->
                catalogRankFeature.enrichAndLaunchMusicDraw(action.draw)
            MainAction.CloseSearch -> handleCloseSearch()
            is MainAction.SelectTab,
            is MainAction.FilterByTag,
            is MainAction.FilterByFeed,
            is MainAction.OpenCompanionSection -> cancelSearchAndBoardReader()
            else -> Unit
        }
    }

    private fun loadMoreCatalogSearch() {
        val cleanQuery = transientState.value.searchQuery.trim().trimStart('#').trim()
        if (cleanQuery.isEmpty()) {
            catalogCollectionFeature.loadMoreBrowseCatalog()
        } else {
            searchFeature.loadMoreCatalogSearch()
        }
    }

    private fun handleUpdateSearchQuery(query: String) {
        catalogCollectionFeature.resetBrowseCatalogLimit()
        searchFeature.scheduleWorkspaceSearch(query)
    }

    private fun handleCloseSearch() {
        catalogCollectionFeature.resetBrowseCatalogLimit()
        searchFeature.cancelSearch()
    }

    private fun openReaderAndCancelBoardLoad(entryId: String) {
        boardsDelegate.cancelBoardReaderLoad()
        launchReaderOpenSideEffects(entryId)
    }

    private fun cancelSearchAndBoardReader() {
        searchFeature.cancelSearch()
        boardsDelegate.cancelBoardReaderLoad()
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
            boardsDelegate.loadBoardReader(restoredBoardId, restoredBoardExtId, null)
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
        val snapshot = sharedSnapshotFlow.first()
        val missingReaderId =
            restored.selectedReaderEntryId?.takeIf { targetId ->
                snapshot.entries.none { it.id == targetId }
            }
        val missingFeedId =
            restored.selectedFeedId?.takeIf { targetFeedId ->
                snapshot.feeds.none { it.id == targetFeedId } &&
                    snapshot.entries.none { it.feedId == targetFeedId }
            }
        val missingBoardId =
            restored.selectedBoardId?.takeIf { targetBoardId ->
                snapshot.boards.none { it.id == targetBoardId }
            }
        val missingBoardReaderId =
            restored.selectedBoardReaderBoardId?.takeIf { targetBoardId ->
                snapshot.boards.none { it.id == targetBoardId }
            }
        val hasMissing =
            listOfNotNull(missingReaderId, missingFeedId, missingBoardId, missingBoardReaderId)
                .isNotEmpty()
        if (hasMissing) {
            if (missingBoardReaderId != null) {
                boardsDelegate.cancelBoardReaderLoad()
            }
            transientState.update { current ->
                pruneMissingRestoredState(
                    current = current,
                    missingReaderId = missingReaderId,
                    missingFeedId = missingFeedId,
                    missingBoardId = missingBoardId,
                    missingBoardReaderId = missingBoardReaderId,
                )
            }
        }
    }

    internal fun exportSavedNavigationJson(): String =
        Json.encodeToString(
            SavedNavigationUiState.serializer(),
            transientState.value.toSavedNavigationUiState(),
        )

    internal fun cancelDeepSearch() {
        searchFeature.cancelSearch()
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
            is MainAction.BoardMutation -> boardsDelegate.execute(action)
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
        clearRemovedTransientSelection(removedIds, clearingActivePlayer)
    }

    private fun clearRemovedTransientSelection(
        removedIds: Set<String>,
        clearingActivePlayer: Boolean,
    ) {
        transientState.update { current ->
            val nextReaderId = current.selectedReaderEntryId?.takeUnless { it in removedIds }
            val nextContent = nextReaderId?.let { current.readerContent }
            val nextPlayerNotes =
                current.activePlayerNotesContent?.takeUnless { it.itemId in removedIds }
            val nextSheetId = current.contextSheetEntryId?.takeUnless { it in removedIds }
            val nextEditId = current.editingCatalogEntryId?.takeUnless { it in removedIds }
            current.copy(
                selectedReaderEntryId = nextReaderId,
                readerContent = nextContent,
                activePlayerNotesContent = nextPlayerNotes,
                contextSheetEntryId = nextSheetId,
                editingCatalogEntryId = nextEditId,
                isPlayerFullscreenOpen =
                    if (clearingActivePlayer) false else current.isPlayerFullscreenOpen,
                isPlayerSpeedSheetOpen =
                    if (clearingActivePlayer) false else current.isPlayerSpeedSheetOpen,
                activePlayerDrawerTab =
                    if (clearingActivePlayer) null else current.activePlayerDrawerTab,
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

    internal fun applyReaderContentIfActive(entryId: String, content: ReaderItemContent) {
        readerFeature.applyReaderContentIfActive(entryId, content)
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
    val normQuery = input.local.searchQuery.trim().lowercase()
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
        deepSearchQuery = input.local.deepSearchQuery,
        workspaceSearch = input.local.workspaceSearch,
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
    val queryChanged =
        prev == null ||
            normQuery != prev.normalizedQuery ||
            input.local.deepSearchQuery != prev.deepSearchQuery
    val deepChanged = prev == null || input.local.workspaceSearch !== prev.workspaceSearch
    return if (entriesChanged || queryChanged || deepChanged) {
        buildSearchProjection(
            entries = effectiveEntries,
            normalizedQuery = normQuery,
            deepSearchQuery = input.local.deepSearchQuery,
            workspaceSearch = input.local.workspaceSearch,
        )
    } else {
        prev.searchProjection
    }
}

internal fun restoreSavedNavigationState(
    savedStateHandle: SavedStateHandle
): SavedNavigationUiState? {
    val savedBundle = savedStateHandle.remove<Bundle>(MainViewModel.SAVED_NAV_STATE_KEY)
    if (savedBundle != null) {
        runCatching { decodeFromSavedState(SavedNavigationUiState.serializer(), savedBundle) }
            .getOrNull()
            ?.let {
                return it
            }
    }
    val savedJson = savedStateHandle.remove<String>(MainViewModel.SAVED_NAV_JSON_KEY)
    return savedJson?.let { raw ->
        runCatching { coreJson.decodeFromString(SavedNavigationUiState.serializer(), raw) }
            .getOrNull()
    }
}

internal fun pruneMissingRestoredState(
    current: TransientUiState,
    missingReaderId: String?,
    missingFeedId: String?,
    missingBoardId: String? = null,
    missingBoardReaderId: String? = null,
): TransientUiState {
    val prunedFeed = pruneMissingReaderAndFeed(current, missingReaderId, missingFeedId)
    return pruneMissingBoardSelection(prunedFeed, missingBoardId, missingBoardReaderId)
}

private fun pruneMissingReaderAndFeed(
    current: TransientUiState,
    missingReaderId: String?,
    missingFeedId: String?,
): TransientUiState {
    val clearReader = missingReaderId != null && current.selectedReaderEntryId == missingReaderId
    val clearFeed = missingFeedId != null && current.selectedFeedId == missingFeedId
    return current.copy(
        selectedReaderEntryId = if (clearReader) null else current.selectedReaderEntryId,
        readerContent = if (clearReader) null else current.readerContent,
        selectedFeedId = if (clearFeed) null else current.selectedFeedId,
        scopeOriginTab =
            if (clearFeed && current.selectedTag == null) null else current.scopeOriginTab,
    )
}

private fun pruneMissingBoardSelection(
    current: TransientUiState,
    missingBoardId: String?,
    missingBoardReaderId: String?,
): TransientUiState {
    val clearBoard = missingBoardId != null && current.selectedBoardId == missingBoardId
    val clearBoardReader =
        missingBoardReaderId != null && current.selectedBoardReaderBoardId == missingBoardReaderId
    return current.copy(
        selectedBoardId = if (clearBoard) null else current.selectedBoardId,
        selectedBoardReaderBoardId =
            if (clearBoardReader) null else current.selectedBoardReaderBoardId,
        selectedBoardReaderExternalId =
            if (clearBoardReader) null else current.selectedBoardReaderExternalId,
        boardReaderState = if (clearBoardReader) null else current.boardReaderState,
    )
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

    override fun cancelDeepSearch() {
        vm.cancelDeepSearch()
    }

    override fun applyReaderContentIfActive(entryId: String, content: ReaderItemContent) {
        vm.applyReaderContentIfActive(entryId, content)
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
