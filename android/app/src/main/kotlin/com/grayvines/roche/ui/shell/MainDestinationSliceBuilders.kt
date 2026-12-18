package com.grayvines.roche.ui.shell

import com.grayvines.roche.data.RepositorySnapshot
import com.grayvines.roche.data.SyncStatusState
import com.grayvines.roche.data.WorkspaceSearchResult
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardSummary
import com.grayvines.roche.data.catalog.CatalogSearchPageResult
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.catalog.CollectionGeneratorState
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.PeerNodeDto
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.settings.redactedForUi
import com.grayvines.roche.data.sync.SyncProgressState
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.TagItem
import com.grayvines.roche.ui.boards.BoardReaderUiState
import com.grayvines.roche.ui.boards.BoardsFeatureState
import com.grayvines.roche.ui.boards.BoardsUiState
import com.grayvines.roche.ui.boards.hasEphemeralItems
import com.grayvines.roche.ui.boards.reconcileBoardPaginationMap
import com.grayvines.roche.ui.boards.snapshotRetainedBoardReader
import com.grayvines.roche.ui.inbox.EntryProjections
import com.grayvines.roche.ui.reader.ReaderFeatureState
import com.grayvines.roche.ui.reader.ReaderUiState
import com.grayvines.roche.ui.reader.mergeReaderContent
import com.grayvines.roche.ui.search.SearchFeatureState
import com.grayvines.roche.ui.search.SearchProjection
import com.grayvines.roche.ui.search.SearchUiState
import com.grayvines.roche.ui.search.buildSearchProjection
import com.grayvines.roche.ui.settings.SettingsUiState
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private data class BoardsSnapshotKey(
    val isInitialLoading: Boolean,
    val boards: List<BoardSummary>,
    val boardItems: Map<String, List<BoardItemView>>,
    val ephemeralSnapshot: RepositorySnapshot?,
)

private data class ReaderCoreKey(
    val entryById: Map<String, InboxEntry> = emptyMap(),
    val feeds: List<FeedItem> = emptyList(),
    val audioQueueEntryIds: List<String> = emptyList(),
    val queueEntries: List<InboxEntry> = emptyList(),
)

private data class ReaderNavKey(
    val activeTab: AppTab,
    val selectedFeedId: String?,
    val selectedTag: String?,
    val selectedReaderEntryId: String?,
    val isSearchOpen: Boolean,
)

private data class SearchCoreKey(
    val entryProjections: EntryProjections,
    val catalog: CatalogSnapshot,
    val tags: List<TagItem>,
    val audioQueueEntryIds: List<String>,
)

private data class SearchSliceInput(
    val coreKey: SearchCoreKey?,
    val search: SearchFeatureState,
    val catalogBrowse: CatalogSearchPageResult,
    val inFlightOfflineEntryIds: Set<String>,
    val settings: Settings,
)

private data class SearchSliceMemo(
    val input: SearchSliceInput,
    val rawEntries: List<InboxEntry>,
    val normalizedQuery: String,
    val deepSearchQuery: String,
    val workspaceSearch: WorkspaceSearchResult,
    val projection: SearchProjection,
    val uiState: SearchUiState,
)

private data class SettingsSnapshotKey(
    val activePeers: List<PeerNodeDto> = emptyList(),
    val feeds: List<FeedItem> = emptyList(),
    val activeFeeds: List<FeedItem> = emptyList(),
    val boards: List<BoardSummary> = emptyList(),
    val enabledGenerators: List<CollectionGeneratorState> = emptyList(),
    val consumedCount: Int = 0,
    val wantItemCount: Int = 0,
    val totalStarredCount: Int = 0,
    val inProgressCount: Int = 0,
    val offlineEntryCount: Int = 0,
)

private data class SettingsSyncRuntime(
    val syncStatus: SyncStatusState,
    val syncProgress: SyncProgressState,
    val isSyncActive: Boolean,
)

internal fun SavedNavigationUiState.toInitialBoardsState(
    stack: List<RocheNavKey> = resolveInitialBackStack()
): BoardsFeatureState {
    val boardReader = stack.selectedBoardReader
    return BoardsFeatureState(
        selectedBoardId = selectedBoardId,
        streamFilter = boardStreamFilter,
        selectedReaderBoardId = boardReader?.boardId,
        selectedReaderExternalId = boardReader?.externalId,
        readerState =
            boardReader?.let { key ->
                BoardReaderUiState(
                    boardId = key.boardId,
                    externalId = key.externalId,
                    isLoading = true,
                )
            },
    )
}

internal fun SavedNavigationUiState.toInitialReaderState(
    stack: List<RocheNavKey> = resolveInitialBackStack()
): ReaderFeatureState {
    val readerId = stack.selectedReaderEntryId
    return ReaderFeatureState(
        selectedReaderEntryId = readerId,
        hydratingEntryIds = setOfNotNull(readerId),
    )
}

internal fun SavedNavigationUiState.toInitialSearchState(
    stack: List<RocheNavKey> = resolveInitialBackStack()
): SearchFeatureState =
    SearchFeatureState(isSearchOpen = stack.isSearchOpen, searchQuery = searchQuery)

private fun RepositorySnapshot?.toBoardsSnapshotKey(includeSnapshot: Boolean): BoardsSnapshotKey =
    if (this == null) {
        BoardsSnapshotKey(
            isInitialLoading = true,
            boards = emptyList(),
            boardItems = emptyMap(),
            ephemeralSnapshot = null,
        )
    } else {
        BoardsSnapshotKey(
            isInitialLoading = false,
            boards = boards,
            boardItems = boardItems,
            ephemeralSnapshot = if (includeSnapshot) this else null,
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

private fun assembleBoardsUiState(
    snapKey: BoardsSnapshotKey,
    settings: Settings,
    boards: BoardsFeatureState,
    boardReader: RocheNavKey.BoardReader?,
    isManualRefreshing: Boolean,
): BoardsUiState {
    val boardExists =
        snapKey.isInitialLoading ||
            boardReader == null ||
            snapKey.boards.any { it.id == boardReader.boardId }
    val effectiveBoardReader = boardReader?.takeIf { boardExists }
    val activeReader =
        boards.readerState?.takeIf { reader ->
            effectiveBoardReader != null &&
                reader.boardId == effectiveBoardReader.boardId &&
                reader.externalId == effectiveBoardReader.externalId
        }
    val effectiveRetained =
        if (isDisappearingActiveBoardReader(boardReader, boardExists, boards.readerState)) {
            snapshotRetainedBoardReader(boards, snapKey.ephemeralSnapshot)
                ?: boards.retainedBoardReader
        } else {
            boards.retainedBoardReader
        }
    val reconciledPagination =
        snapKey.ephemeralSnapshot?.let { snapshot ->
            reconcileBoardPaginationMap(boards.paginationByBoardId, snapshot)
        } ?: boards.paginationByBoardId
    return BoardsUiState(
        isInitialLoading = snapKey.isInitialLoading,
        boards = snapKey.boards,
        boardItemsByBoardId = snapKey.boardItems,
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

internal fun buildBoardsStateFlow(deps: MainUiSliceDeps): StateFlow<BoardsUiState> {
    val boardsSnapshotFlow =
        combine(
                deps.liveSnapshotForUi,
                deps.boardsFeature.state.map { it.hasEphemeralItems() }.distinctUntilChanged(),
            ) { snapshot, hasEphemeral ->
                snapshot.toBoardsSnapshotKey(hasEphemeral)
            }
            .distinctUntilChanged()
    return combine(
            boardsSnapshotFlow,
            deps.redactedSettingsForUi,
            deps.boardsFeature.state,
            deps.navBackStack.map { it.selectedBoardReader }.distinctUntilChanged(),
            deps.inboxFeedsFeature.isManualRefreshing,
            ::assembleBoardsUiState,
        )
        .distinctUntilChanged()
        .stateInRefreshingSlice(deps.scope, deps.stopTimeoutMillis) {
            val boards = deps.boardsFeature.state.value
            assembleBoardsUiState(
                snapKey =
                    deps.currentLiveSnapshot().toBoardsSnapshotKey(boards.hasEphemeralItems()),
                settings = deps.currentRedactedSettings(),
                boards = boards,
                boardReader = deps.navBackStack.value.selectedBoardReader,
                isManualRefreshing = deps.inboxFeedsFeature.isManualRefreshing.value,
            )
        }
}

private fun List<RocheNavKey>.toReaderNavKey(): ReaderNavKey =
    ReaderNavKey(
        activeTab = activeTab,
        selectedFeedId = selectedFeedId,
        selectedTag = selectedTag,
        selectedReaderEntryId = selectedReaderEntryId,
        isSearchOpen = isSearchOpen,
    )

private fun CoreEntriesDerived?.toReaderCoreKey(): ReaderCoreKey =
    if (this == null) {
        ReaderCoreKey()
    } else {
        ReaderCoreKey(
            entryById = entryProjections.entryById,
            feeds = snapshot.feeds,
            audioQueueEntryIds = queueItemIds,
            queueEntries = queueEntries,
        )
    }

private fun assembleReaderUiState(
    coreKey: ReaderCoreKey,
    settings: Settings,
    reader: ReaderFeatureState,
    nav: ReaderNavKey,
    inFlightOfflineEntryIds: Set<String>,
): ReaderUiState {
    val selectedId = nav.selectedReaderEntryId
    val activeEntry = selectedId?.let { id ->
        coreKey.entryById[id]?.let { base ->
            val full =
                reader.readerContent?.takeIf { it.itemId == base.id }
                    ?: reader.activePlayerNotesContent?.takeIf { it.itemId == base.id }
            base.mergeReaderContent(full)
        }
    }
    return ReaderUiState(
        selectedReaderEntryId = selectedId,
        activeReaderEntry = activeEntry,
        entryById = coreKey.entryById,
        readerContent = reader.readerContent,
        activePlayerNotesContent = reader.activePlayerNotesContent,
        feeds = coreKey.feeds,
        audioQueueEntryIds = coreKey.audioQueueEntryIds,
        queueEntries = coreKey.queueEntries,
        isReaderHydrating = selectedId != null && selectedId in reader.activeHydratingIds,
        readerContentResetSeq = reader.contentResetSeq,
        inFlightOfflineEntryIds = inFlightOfflineEntryIds,
        activeTab = nav.activeTab,
        isSearchOpen = nav.isSearchOpen,
        selectedFeedId = nav.selectedFeedId,
        selectedFeedTitle = coreKey.feeds.firstOrNull { it.id == nav.selectedFeedId }?.title,
        selectedTag = nav.selectedTag,
        settings = settings,
    )
}

internal fun buildReaderStateFlow(
    deps: MainUiSliceDeps,
    coreEntries: CoreEntriesSource,
): StateFlow<ReaderUiState> =
    combine(
            coreEntries.flow.map { it.core.toReaderCoreKey() }.distinctUntilChanged(),
            deps.redactedSettingsForUi,
            deps.readerFeature.state,
            deps.navBackStack.map { it.toReaderNavKey() }.distinctUntilChanged(),
            deps.inboxFeedsFeature.inFlightOfflineEntryIds,
            ::assembleReaderUiState,
        )
        .distinctUntilChanged()
        .stateInRefreshingSlice(deps.scope, deps.stopTimeoutMillis) {
            assembleReaderUiState(
                coreKey = coreEntries.current().core.toReaderCoreKey(),
                settings = deps.currentRedactedSettings(),
                reader = deps.readerFeature.state.value,
                nav = deps.navBackStack.value.toReaderNavKey(),
                inFlightOfflineEntryIds = deps.inboxFeedsFeature.inFlightOfflineEntryIds.value,
            )
        }

private fun CoreEntriesDerived?.toSearchCoreKey(): SearchCoreKey? =
    this?.let { core ->
        SearchCoreKey(
            entryProjections = core.entryProjections,
            catalog = core.catalogProjections.catalog,
            tags = core.snapshot.tags,
            audioQueueEntryIds = core.queueItemIds,
        )
    }

private fun buildCurrentSearchInput(
    deps: MainUiSliceDeps,
    coreEntries: CoreEntriesSource,
): SearchSliceInput =
    SearchSliceInput(
        coreKey = coreEntries.current().core.toSearchCoreKey(),
        search =
            deps.searchFeature.state.value.copy(
                isSearchOpen = deps.navBackStack.value.isSearchOpen
            ),
        catalogBrowse = deps.catalogCollectionFeature.catalogBrowseState.value,
        inFlightOfflineEntryIds = deps.inboxFeedsFeature.inFlightOfflineEntryIds.value,
        settings = deps.currentRedactedSettings(),
    )

internal fun buildSearchStateFlow(
    deps: MainUiSliceDeps,
    coreEntries: CoreEntriesSource,
): StateFlow<SearchUiState> {
    val memoLock = Any()
    var cachedMemo: SearchSliceMemo? = null
    fun resolveUiState(input: SearchSliceInput): SearchUiState =
        synchronized(memoLock) {
            val prev = cachedMemo
            val next =
                if (prev != null && prev.input == input) {
                    prev
                } else {
                    reduceSearchSliceMemo(prev, input).also { cachedMemo = it }
                }
            next.uiState
        }
    val searchWithOpenFlow =
        combine(
                deps.searchFeature.state,
                deps.navBackStack.map { it.isSearchOpen }.distinctUntilChanged(),
            ) { searchState, isOpen ->
                searchState.copy(isSearchOpen = isOpen)
            }
            .distinctUntilChanged()
    return combine(
            coreEntries.flow.map { it.core.toSearchCoreKey() }.distinctUntilChanged(),
            deps.redactedSettingsForUi,
            searchWithOpenFlow,
            deps.catalogCollectionFeature.catalogBrowseState,
            deps.inboxFeedsFeature.inFlightOfflineEntryIds,
        ) { coreKey, settings, search, catalogBrowse, inFlight ->
            resolveUiState(
                SearchSliceInput(
                    coreKey = coreKey,
                    search = search,
                    catalogBrowse = catalogBrowse,
                    inFlightOfflineEntryIds = inFlight,
                    settings = settings,
                )
            )
        }
        .distinctUntilChanged()
        .stateInRefreshingSlice(deps.scope, deps.stopTimeoutMillis) {
            resolveUiState(buildCurrentSearchInput(deps, coreEntries))
        }
}

private fun reduceSearchSliceMemo(
    prev: SearchSliceMemo?,
    input: SearchSliceInput,
): SearchSliceMemo {
    val coreKey = input.coreKey ?: return emptySearchSliceMemo(input)
    val normQuery = input.search.searchQuery.trim().lowercase()
    val projection =
        resolveSearchProjectionMemo(prev, coreKey.entryProjections.entries, normQuery, input.search)
    val uiState =
        SearchUiState(
            isSearchOpen = input.search.isSearchOpen,
            searchQuery = input.search.searchQuery,
            searchResults = projection.results,
            workspaceSearch = projection.workspaceResult,
            catalogBrowseSearch = input.catalogBrowse,
            catalog = coreKey.catalog,
            allEntries = coreKey.entryProjections.entries,
            entryById = coreKey.entryProjections.entryById,
            readableEntryIds = coreKey.entryProjections.readableEntryIds,
            tags = coreKey.tags,
            audioQueueEntryIds = coreKey.audioQueueEntryIds,
            inFlightOfflineEntryIds = input.inFlightOfflineEntryIds,
            settings = input.settings,
        )
    return SearchSliceMemo(
        input = input,
        rawEntries = coreKey.entryProjections.entries,
        normalizedQuery = normQuery,
        deepSearchQuery = input.search.deepSearchQuery,
        workspaceSearch = input.search.workspaceSearch,
        projection = projection,
        uiState = uiState,
    )
}

private fun emptySearchSliceMemo(input: SearchSliceInput): SearchSliceMemo =
    SearchSliceMemo(
        input = input,
        rawEntries = emptyList(),
        normalizedQuery = "",
        deepSearchQuery = "",
        workspaceSearch = WorkspaceSearchResult(),
        projection = SearchProjection(),
        uiState =
            SearchUiState(
                isSearchOpen = input.search.isSearchOpen,
                searchQuery = input.search.searchQuery,
                catalogBrowseSearch = input.catalogBrowse,
                inFlightOfflineEntryIds = input.inFlightOfflineEntryIds,
                settings = input.settings,
            ),
    )

private fun resolveSearchProjectionMemo(
    prev: SearchSliceMemo?,
    entries: List<InboxEntry>,
    normQuery: String,
    search: SearchFeatureState,
): SearchProjection {
    val entriesChanged = prev == null || entries !== prev.rawEntries
    val queryChanged =
        prev == null ||
            normQuery != prev.normalizedQuery ||
            search.deepSearchQuery != prev.deepSearchQuery
    val deepChanged = prev == null || search.workspaceSearch !== prev.workspaceSearch
    return if (entriesChanged || queryChanged || deepChanged) {
        buildSearchProjection(
            entries = entries,
            normalizedQuery = normQuery,
            deepSearchQuery = search.deepSearchQuery,
            workspaceSearch = search.workspaceSearch,
        )
    } else {
        prev.projection
    }
}

private fun RepositorySnapshot?.toSettingsSnapshotKey(): SettingsSnapshotKey {
    if (this == null) return SettingsSnapshotKey()
    val starredIds = HashSet<String>(catalog.starredEntryIds)
    var offlineCount = 0
    val inProgressIds = HashSet<String>()
    for (entry in entries) {
        if (entry.isFavorite) {
            starredIds.add(entry.id)
        }
        if (entry.isCachedOffline) {
            offlineCount++
        }
        if (entry.isInProgress) {
            inProgressIds.add(entry.id)
        }
    }
    for (started in catalog.activeStartedEntries) {
        inProgressIds.add(started.entryId)
    }
    return SettingsSnapshotKey(
        activePeers = activePeers,
        feeds = feeds,
        activeFeeds = computeActiveFeeds(feeds),
        boards = boards,
        enabledGenerators = catalog.generators.filter { it.enabled },
        consumedCount = catalog.consumedCount,
        wantItemCount = catalog.wantItemCount,
        totalStarredCount = starredIds.size,
        inProgressCount = inProgressIds.size,
        offlineEntryCount = offlineCount,
    )
}

private fun assembleSettingsUiState(
    rawSettings: Settings,
    snapKey: SettingsSnapshotKey,
    transientSyncTier: Pair<Boolean, NetworkTier>,
    activeSubpage: SettingsNavKey?,
    syncRuntime: SettingsSyncRuntime,
): SettingsUiState =
    SettingsUiState(
        settings = rawSettings.redactedForUi(),
        hasBearerToken = rawSettings.bearerToken.isNotBlank(),
        syncStatus = syncRuntime.syncStatus,
        syncProgress = syncRuntime.syncProgress,
        isSyncing =
            transientSyncTier.first ||
                syncRuntime.isSyncActive ||
                syncRuntime.syncProgress.isActive,
        localNetworkTier = transientSyncTier.second,
        activePeers = snapKey.activePeers,
        feeds = snapKey.feeds,
        activeFeeds = snapKey.activeFeeds,
        boards = snapKey.boards,
        enabledGenerators = snapKey.enabledGenerators,
        consumedCount = snapKey.consumedCount,
        wantItemCount = snapKey.wantItemCount,
        totalStarredCount = snapKey.totalStarredCount,
        inProgressCount = snapKey.inProgressCount,
        offlineEntryCount = snapKey.offlineEntryCount,
        activeSubpage = activeSubpage,
    )

internal fun buildSettingsStateFlow(deps: MainUiSliceDeps): StateFlow<SettingsUiState> =
    combine(
            deps.settingsForUi,
            deps.liveSnapshotForUi.map { it.toSettingsSnapshotKey() }.distinctUntilChanged(),
            deps.transientState.map { it.isSyncing to it.localNetworkTier }.distinctUntilChanged(),
            deps.navBackStack.map { it.activeSettingsSubpage }.distinctUntilChanged(),
            combine(
                    deps.inboxFeedsFeature.syncStatus,
                    deps.inboxFeedsFeature.syncProgress,
                    deps.inboxFeedsFeature.isSyncActive,
                    ::SettingsSyncRuntime,
                )
                .distinctUntilChanged(),
            ::assembleSettingsUiState,
        )
        .distinctUntilChanged()
        .stateInRefreshingSlice(deps.scope, deps.stopTimeoutMillis) {
            val local = deps.transientState.value
            assembleSettingsUiState(
                rawSettings = deps.currentRawSettings(),
                snapKey = deps.currentLiveSnapshot().toSettingsSnapshotKey(),
                transientSyncTier = local.isSyncing to local.localNetworkTier,
                activeSubpage = deps.navBackStack.value.activeSettingsSubpage,
                syncRuntime =
                    SettingsSyncRuntime(
                        syncStatus = deps.inboxFeedsFeature.syncStatus.value,
                        syncProgress = deps.inboxFeedsFeature.syncProgress.value,
                        isSyncActive = deps.inboxFeedsFeature.isSyncActive.value,
                    ),
            )
        }
