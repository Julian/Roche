package com.grayvines.roche.ui.shell

import com.grayvines.roche.data.RepositorySnapshot
import com.grayvines.roche.data.WorkspaceSearchResult
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardSummary
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.catalog.CollectionGeneratorState
import com.grayvines.roche.data.remote.PeerNodeDto
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.settings.redactedForUi
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.HeadlineFont
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.InboxFormatFilter
import com.grayvines.roche.model.TagItem
import com.grayvines.roche.model.ThemeMode
import com.grayvines.roche.ui.boards.BoardPaginationState
import com.grayvines.roche.ui.boards.BoardsFeatureState
import com.grayvines.roche.ui.boards.reconcileBoardPaginationMap
import com.grayvines.roche.ui.home.computeInProgressItems
import com.grayvines.roche.ui.inbox.EntryProjections
import com.grayvines.roche.ui.inbox.FeedProjections
import com.grayvines.roche.ui.inbox.resolveVisible
import com.grayvines.roche.ui.search.SearchFeatureState
import com.grayvines.roche.ui.search.SearchProjection
import com.grayvines.roche.ui.search.buildSearchProjection
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.stateIn

private data class ShellSettingsKey(
    val themeMode: ThemeMode,
    val headlineFont: HeadlineFont,
    val readerFontScale: Float,
    val bottomNavTabs: List<AppTab>,
    val serverUrl: String,
)

private data class ShellTransientKey(
    val activeFilter: InboxFilter,
    val activeFormatFilter: InboxFormatFilter,
    val selectedCatalogCollectionId: String?,
    val selectedWantCollectionId: String?,
    val isSyncing: Boolean,
    val activeModal: ActiveModalSheet?,
    val undoEvent: UndoActionEvent?,
    val statusBanner: String?,
    val messageSequence: Long,
)

private data class ShellNavKey(
    val activeTab: AppTab,
    val selectedTag: String?,
    val selectedFeedId: String?,
    val scopeOriginTab: AppTab?,
    val activeSettingsSubpage: SettingsNavKey?,
    val isPlayerFullscreenOpen: Boolean,
)

private data class HomeCoreKey(
    val entryProjections: EntryProjections,
    val inProgressItems: List<InProgressItem>,
    val catalog: CatalogSnapshot,
)

private data class InboxNavScopeKey(
    val selectedTag: String?,
    val selectedFeedId: String?,
    val scopeOriginTab: AppTab?,
)

internal data class BoardsSnapshotKey(
    val isInitialLoading: Boolean,
    val boards: List<BoardSummary>,
    val boardItems: Map<String, List<BoardItemView>>,
    val ephemeralSnapshot: RepositorySnapshot?,
)

private data class QueueCoreKey(
    val queueEntries: List<InboxEntry>,
    val inProgressItems: List<InProgressItem>,
    val catalog: CatalogSnapshot,
    val readableEntryIds: Set<String>,
)

private data class FeedsCoreKey(
    val feeds: List<FeedItem>,
    val feedProjections: FeedProjections,
    val tags: List<TagItem>,
    val entries: List<InboxEntry>,
)

private data class ReaderScopeKey(
    val activeTab: AppTab,
    val selectedFeedId: String?,
    val selectedTag: String?,
)

private data class SearchSliceInput(
    val entryProjections: EntryProjections,
    val catalog: CatalogSnapshot,
    val search: SearchFeatureState,
    val settings: Settings,
)

private data class SearchSliceMemo(
    val rawEntries: List<InboxEntry>,
    val normalizedQuery: String,
    val deepSearchQuery: String,
    val workspaceSearch: WorkspaceSearchResult,
    val projection: SearchProjection,
    val uiState: SearchUiState,
)

internal data class SettingsSnapshotKey(
    val activePeers: List<PeerNodeDto>,
    val feeds: List<FeedItem>,
    val activeFeeds: List<FeedItem>,
    val boards: List<BoardSummary>,
    val enabledGenerators: List<CollectionGeneratorState>,
    val consumedCount: Int,
    val wantItemCount: Int,
    val totalStarredCount: Int,
    val inProgressCount: Int,
    val offlineEntryCount: Int,
)

internal data class ModalCoreKey(
    val tags: List<TagItem>,
    val feeds: List<FeedItem>,
    val boards: List<BoardSummary>,
    val boardItems: Map<String, List<BoardItemView>>,
    val catalog: CatalogSnapshot,
    val entryById: Map<String, InboxEntry>,
    val ephemeralSnapshot: RepositorySnapshot?,
)

private fun MainUiSliceDeps.initialRedactedSettings(): Settings =
    (latestSettings() ?: Settings()).redactedForUi()

private fun MainUiSliceDeps.hasEphemeralBoardItems(): Boolean =
    boardsFeature.state.value.paginationByBoardId.values.any { it.ephemeralItems.isNotEmpty() }

private fun MainUiSliceDeps.resolveSnapshotForEphemeral(
    explicit: RepositorySnapshot?
): RepositorySnapshot? = explicit ?: sharedSnapshotFlow.replayCache.lastOrNull() ?: latestSnapshot()

private fun MainUiSliceDeps.reconcileBoardsPagination(
    boards: BoardsFeatureState,
    explicitSnapshot: RepositorySnapshot?,
): Map<String, BoardPaginationState> {
    if (boards.paginationByBoardId.values.all { it.ephemeralItems.isEmpty() }) {
        return boards.paginationByBoardId
    }
    val liveSnap = resolveSnapshotForEphemeral(explicitSnapshot)
    return if (liveSnap != null) {
        reconcileBoardPaginationMap(boards.paginationByBoardId, liveSnap)
    } else {
        boards.paginationByBoardId
    }
}

private fun buildShellSettingsKey(settings: Settings): ShellSettingsKey =
    ShellSettingsKey(
        themeMode = settings.themeMode,
        headlineFont = settings.headlineFont,
        readerFontScale = settings.readerFontScale,
        bottomNavTabs = settings.bottomNavTabs,
        serverUrl = settings.serverUrl,
    )

private fun TransientUiState.toShellKey(): ShellTransientKey =
    ShellTransientKey(
        activeFilter = activeFilter,
        activeFormatFilter = activeFormatFilter,
        selectedCatalogCollectionId = selectedCatalogCollectionId,
        selectedWantCollectionId = selectedWantCollectionId,
        isSyncing = isSyncing,
        activeModal = activeModal,
        undoEvent = undoEvent,
        statusBanner = statusBanner,
        messageSequence = messageSequence,
    )

private fun List<RocheNavKey>.toShellNavKey(): ShellNavKey =
    ShellNavKey(
        activeTab = activeTab,
        selectedTag = selectedTag,
        selectedFeedId = selectedFeedId,
        scopeOriginTab = scopeOriginTab,
        activeSettingsSubpage = activeSettingsSubpage,
        isPlayerFullscreenOpen = isPlayerFullscreenOpen,
    )

private fun buildShellUiStateSnapshot(
    deps: MainUiSliceDeps,
    isLoading: Boolean,
    unreadCount: Int,
    sKey: ShellSettingsKey,
): ShellUiState {
    val local = deps.transientState.value
    val nav = deps.navBackStack.value
    return ShellUiState(
        activeTab = nav.activeTab,
        activeFilter = local.activeFilter,
        activeFormatFilter = local.activeFormatFilter,
        selectedTag = nav.selectedTag,
        selectedFeedId = nav.selectedFeedId,
        scopeOriginTab = nav.scopeOriginTab,
        selectedCatalogCollectionId = local.selectedCatalogCollectionId,
        selectedWantCollectionId = local.selectedWantCollectionId,
        activeSettingsSubpage = nav.activeSettingsSubpage,
        isInitialLoading = isLoading,
        isSyncing = local.isSyncing || deps.inboxFeedsFeature.isSyncActive.value,
        isPlayerFullscreenOpen = nav.isPlayerFullscreenOpen,
        activeModal = local.activeModal,
        hasActiveRankSession = deps.rankSessionFeature.session.value != null,
        undoEvent = local.undoEvent,
        statusBanner = local.statusBanner,
        messageSequence = local.messageSequence,
        themeMode = sKey.themeMode,
        headlineFont = sKey.headlineFont,
        readerFontScale = sKey.readerFontScale,
        bottomNavTabs = sKey.bottomNavTabs,
        serverUrl = sKey.serverUrl,
        inboxUnreadCount = unreadCount,
    )
}

internal fun buildShellStateFlow(
    deps: MainUiSliceDeps,
    redactedSettingsFlow: Flow<Settings>,
): StateFlow<ShellUiState> {
    val initSnap = deps.latestSnapshot()
    val initUnread = initSnap?.entries?.count { it.inFeedInbox && it.isNew } ?: 0
    val initSettingsKey = buildShellSettingsKey(deps.initialRedactedSettings())
    val snapshotHeaderFlow =
        deps.sharedSnapshotFlow
            .map { snap -> false to snap.entries.count { it.inFeedInbox && it.isNew } }
            .onStart {
                if (deps.sharedSnapshotFlow.replayCache.isEmpty()) {
                    val cached = deps.latestSnapshot()
                    val unread = cached?.entries?.count { it.inFeedInbox && it.isNew } ?: 0
                    emit((cached == null) to unread)
                }
            }
            .distinctUntilChanged()
    val settingsKeyFlow = redactedSettingsFlow.map(::buildShellSettingsKey).distinctUntilChanged()
    val shellTriggers =
        mergeStateTriggers(
            deps.navBackStack.map { it.toShellNavKey() }.distinctUntilChanged(),
            deps.transientState.map { it.toShellKey() }.distinctUntilChanged(),
            deps.inboxFeedsFeature.isSyncActive,
            deps.rankSessionFeature.session.map { it != null }.distinctUntilChanged(),
        )
    return combine(snapshotHeaderFlow, settingsKeyFlow, shellTriggers) {
            (isLoading, unreadCount),
            sKey,
            _ ->
            buildShellUiStateSnapshot(deps, isLoading, unreadCount, sKey)
        }
        .distinctUntilChanged()
        .stateIn(
            scope = deps.scope,
            started = SharingStarted.WhileSubscribed(deps.stopTimeoutMillis),
            initialValue =
                buildShellUiStateSnapshot(deps, initSnap == null, initUnread, initSettingsKey),
        )
}

internal fun buildHomeStateFlow(
    deps: MainUiSliceDeps,
    coreEntriesFlow: SharedFlow<CoreEntriesDerived>,
    redactedSettingsFlow: Flow<Settings>,
): StateFlow<HomeUiState> {
    val homeCoreFlow =
        coreEntriesFlow
            .map {
                HomeCoreKey(
                    entryProjections = it.entryProjections,
                    inProgressItems = it.inProgressItems,
                    catalog = it.catalogProjections.catalog,
                )
            }
            .distinctUntilChanged()
    val triggers =
        mergeStateTriggers(
            deps.drawLauncherFeature.resolvingMusicEntryId,
            deps.inboxFeedsFeature.isManualRefreshing,
        )
    return combine(homeCoreFlow, redactedSettingsFlow, triggers) { coreKey, settings, _ ->
            HomeUiState(
                allEntries = coreKey.entryProjections.entries,
                entryById = coreKey.entryProjections.entryById,
                readableEntryIds = coreKey.entryProjections.readableEntryIds,
                inProgressItems = coreKey.inProgressItems,
                catalog = coreKey.catalog,
                offlineEntryCount = coreKey.entryProjections.offlineEntries.size,
                resolvingMusicEntryId = deps.drawLauncherFeature.resolvingMusicEntryId.value,
                isManualRefreshing = deps.inboxFeedsFeature.isManualRefreshing.value,
                settings = settings,
            )
        }
        .distinctUntilChanged()
        .stateIn(
            scope = deps.scope,
            started = SharingStarted.WhileSubscribed(deps.stopTimeoutMillis),
            initialValue =
                HomeUiState(
                    resolvingMusicEntryId = deps.drawLauncherFeature.resolvingMusicEntryId.value,
                    isManualRefreshing = deps.inboxFeedsFeature.isManualRefreshing.value,
                    settings = deps.initialRedactedSettings(),
                ),
        )
}

internal fun buildInboxStateFlow(
    deps: MainUiSliceDeps,
    coreEntriesFlow: SharedFlow<CoreEntriesDerived>,
    redactedSettingsFlow: Flow<Settings>,
): StateFlow<InboxUiState> {
    val initLocal = deps.transientState.value
    val initNav = deps.navBackStack.value
    val triggers = buildInboxStateTriggers(deps)
    return combine(coreEntriesFlow, redactedSettingsFlow, triggers) { core, settings, _ ->
            val local = deps.transientState.value
            val nav = deps.navBackStack.value
            InboxUiState(
                isInitialLoading = false,
                activeFilter = core.activeFilter,
                activeFormatFilter = core.activeFormatFilter,
                selectedTag = nav.selectedTag,
                selectedFeedId = nav.selectedFeedId,
                scopeOriginTab = nav.scopeOriginTab,
                allEntries = core.entryProjections.entries,
                visibleEntries =
                    core.scopeBuckets.resolveVisible(nav.selectedFeedId, nav.selectedTag),
                unscopedInboxEntries = core.scopeBuckets.unscopedEntries,
                entriesByFeedId = core.scopeBuckets.entriesByFeedId,
                entriesByTag = core.scopeBuckets.entriesByTag,
                entryById = core.entryProjections.entryById,
                readableEntryIds = core.entryProjections.readableEntryIds,
                feeds = core.snapshot.feeds,
                tags = core.snapshot.tags,
                isManualRefreshing = deps.inboxFeedsFeature.isManualRefreshing.value,
                isSyncing = local.isSyncing || deps.inboxFeedsFeature.isSyncActive.value,
                inFlightOfflineEntryIds = deps.inboxFeedsFeature.inFlightOfflineEntryIds.value,
                refreshingFeedIds = local.refreshingFeedIds,
                backfillingFeedId = local.backfillingFeedId,
                feedBackfillCursors = local.feedBackfillCursors,
                settings = settings,
            )
        }
        .distinctUntilChanged()
        .stateIn(
            deps.scope,
            SharingStarted.WhileSubscribed(deps.stopTimeoutMillis),
            InboxUiState(
                isInitialLoading = true,
                activeFilter = initLocal.activeFilter,
                activeFormatFilter = initLocal.activeFormatFilter,
                selectedTag = initNav.selectedTag,
                selectedFeedId = initNav.selectedFeedId,
                scopeOriginTab = initNav.scopeOriginTab,
                isSyncing = initLocal.isSyncing || deps.inboxFeedsFeature.isSyncActive.value,
                settings = deps.initialRedactedSettings(),
            ),
        )
}

internal fun buildInboxStateTriggers(deps: MainUiSliceDeps): Flow<Unit> =
    mergeStateTriggers(
        deps.navBackStack
            .map { InboxNavScopeKey(it.selectedTag, it.selectedFeedId, it.scopeOriginTab) }
            .distinctUntilChanged(),
        deps.transientState
            .map {
                Triple(
                    it.refreshingFeedIds to it.isSyncing,
                    it.backfillingFeedId,
                    it.feedBackfillCursors,
                )
            }
            .distinctUntilChanged(),
        deps.inboxFeedsFeature.isManualRefreshing,
        deps.inboxFeedsFeature.isSyncActive,
        deps.inboxFeedsFeature.inFlightOfflineEntryIds,
    )

internal fun buildBoardsStateFlow(
    deps: MainUiSliceDeps,
    redactedSettingsFlow: Flow<Settings>,
): StateFlow<BoardsUiState> {
    val initSnap = deps.latestSnapshot()
    val initBoards = deps.boardsFeature.state.value
    val initBoardReader = deps.navBackStack.value.selectedBoardReader
    val initActiveReader =
        initBoards.readerState?.takeIf {
            initBoardReader != null &&
                it.boardId == initBoardReader.boardId &&
                it.externalId == initBoardReader.externalId
        }
    val snapshotBoardsFlow =
        deps.sharedSnapshotFlow
            .map { snap -> snap.toBoardsSnapshotKey(deps.hasEphemeralBoardItems()) }
            .onStart {
                if (deps.sharedSnapshotFlow.replayCache.isEmpty()) {
                    emit(deps.latestSnapshot().toBoardsSnapshotKey(deps.hasEphemeralBoardItems()))
                }
            }
            .distinctUntilChanged()
    val triggers =
        mergeStateTriggers(
            deps.boardsFeature.state,
            deps.navBackStack.map { it.selectedBoardReader }.distinctUntilChanged(),
            deps.inboxFeedsFeature.isManualRefreshing,
        )
    return combine(snapshotBoardsFlow, redactedSettingsFlow, triggers) { snapKey, settings, _ ->
            assembleBoardsUiState(deps, snapKey, settings)
        }
        .distinctUntilChanged()
        .stateIn(
            deps.scope,
            SharingStarted.WhileSubscribed(deps.stopTimeoutMillis),
            BoardsUiState(
                isInitialLoading = initSnap == null,
                boards = initSnap?.boards.orEmpty(),
                boardItemsByBoardId = initSnap?.boardItems.orEmpty(),
                selectedBoardId = initBoards.selectedBoardId,
                streamFilter = initBoards.streamFilter,
                filterQuery = initBoards.filterQuery,
                selectedReaderBoardId = initBoardReader?.boardId,
                selectedReaderExternalId = initBoardReader?.externalId,
                readerState = initActiveReader,
                retainedBoardReader = initBoards.retainedBoardReader,
                settings = deps.initialRedactedSettings(),
            ),
        )
}

internal fun assembleBoardsUiState(
    deps: MainUiSliceDeps,
    snapKey: BoardsSnapshotKey,
    settings: Settings,
): BoardsUiState {
    val boards = deps.boardsFeature.state.value
    val boardReader = deps.navBackStack.value.selectedBoardReader
    val activeReader =
        boards.readerState?.takeIf {
            boardReader != null &&
                it.boardId == boardReader.boardId &&
                it.externalId == boardReader.externalId
        }
    return BoardsUiState(
        isInitialLoading = snapKey.isInitialLoading,
        boards = snapKey.boards,
        boardItemsByBoardId = snapKey.boardItems,
        selectedBoardId = boards.selectedBoardId,
        streamFilter = boards.streamFilter,
        filterQuery = boards.filterQuery,
        creatingBoardKeys = boards.creatingBoardKeys,
        refreshingBoardIds = boards.refreshingBoardIds,
        paginationByBoardId = deps.reconcileBoardsPagination(boards, snapKey.ephemeralSnapshot),
        selectedReaderBoardId = boardReader?.boardId,
        selectedReaderExternalId = boardReader?.externalId,
        readerState = activeReader,
        retainedBoardReader = boards.retainedBoardReader,
        isManualRefreshing = deps.inboxFeedsFeature.isManualRefreshing.value,
        settings = settings,
    )
}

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

internal fun buildListsStateFlow(
    deps: MainUiSliceDeps,
    coreEntriesFlow: SharedFlow<CoreEntriesDerived>,
    redactedSettingsFlow: Flow<Settings>,
): StateFlow<ListsUiState> {
    val triggers =
        mergeStateTriggers(
            deps.transientState.map { it.selectedCatalogCollectionId }.distinctUntilChanged(),
            deps.catalogCollectionFeature.activeCollectionState,
            deps.drawLauncherFeature.resolvingMusicEntryId,
            deps.inboxFeedsFeature.isManualRefreshing,
        )
    return combine(
            coreEntriesFlow
                .map { it.catalogProjections.catalog to it.entryProjections.readableEntryIds }
                .distinctUntilChanged(),
            redactedSettingsFlow,
            triggers,
        ) { (catalog, readableIds), settings, _ ->
            ListsUiState(
                catalog = catalog,
                selectedCatalogCollectionId = deps.transientState.value.selectedCatalogCollectionId,
                activeCollection = deps.catalogCollectionFeature.activeCollectionState.value,
                readableEntryIds = readableIds,
                resolvingMusicEntryId = deps.drawLauncherFeature.resolvingMusicEntryId.value,
                isManualRefreshing = deps.inboxFeedsFeature.isManualRefreshing.value,
                settings = settings,
            )
        }
        .distinctUntilChanged()
        .stateIn(
            deps.scope,
            SharingStarted.WhileSubscribed(deps.stopTimeoutMillis),
            ListsUiState(
                selectedCatalogCollectionId = deps.transientState.value.selectedCatalogCollectionId,
                settings = deps.initialRedactedSettings(),
            ),
        )
}

internal fun buildDiaryStateFlow(
    deps: MainUiSliceDeps,
    coreEntriesFlow: SharedFlow<CoreEntriesDerived>,
    redactedSettingsFlow: Flow<Settings>,
): StateFlow<DiaryScreenUiState> {
    val triggers =
        mergeStateTriggers(deps.diaryFeature.diaryState, deps.inboxFeedsFeature.isManualRefreshing)
    return combine(
            coreEntriesFlow
                .map { it.catalogProjections.catalog to it.entryProjections.readableEntryIds }
                .distinctUntilChanged(),
            redactedSettingsFlow,
            triggers,
        ) { (catalog, readableIds), settings, _ ->
            DiaryScreenUiState(
                diary = deps.diaryFeature.diaryState.value,
                catalog = catalog,
                readableEntryIds = readableIds,
                isManualRefreshing = deps.inboxFeedsFeature.isManualRefreshing.value,
                settings = settings,
            )
        }
        .distinctUntilChanged()
        .stateIn(
            deps.scope,
            SharingStarted.WhileSubscribed(deps.stopTimeoutMillis),
            DiaryScreenUiState(settings = deps.initialRedactedSettings()),
        )
}

internal fun buildQueueStateFlow(
    deps: MainUiSliceDeps,
    coreEntriesFlow: SharedFlow<CoreEntriesDerived>,
    redactedSettingsFlow: Flow<Settings>,
): StateFlow<QueueUiState> {
    val triggers =
        mergeStateTriggers(
            deps.transientState.map { it.selectedWantCollectionId }.distinctUntilChanged(),
            deps.catalogCollectionFeature.activeWantQueueState,
            deps.inboxFeedsFeature.isManualRefreshing,
        )
    return combine(
            coreEntriesFlow
                .map {
                    QueueCoreKey(
                        queueEntries = it.queueEntries,
                        inProgressItems = it.inProgressItems,
                        catalog = it.catalogProjections.catalog,
                        readableEntryIds = it.entryProjections.readableEntryIds,
                    )
                }
                .distinctUntilChanged(),
            redactedSettingsFlow,
            triggers,
        ) { coreKey, settings, _ ->
            QueueUiState(
                queueEntries = coreKey.queueEntries,
                inProgressItems = coreKey.inProgressItems,
                catalog = coreKey.catalog,
                selectedWantCollectionId = deps.transientState.value.selectedWantCollectionId,
                activeWantQueue = deps.catalogCollectionFeature.activeWantQueueState.value,
                readableEntryIds = coreKey.readableEntryIds,
                isManualRefreshing = deps.inboxFeedsFeature.isManualRefreshing.value,
                settings = settings,
            )
        }
        .distinctUntilChanged()
        .stateIn(
            deps.scope,
            SharingStarted.WhileSubscribed(deps.stopTimeoutMillis),
            QueueUiState(
                selectedWantCollectionId = deps.transientState.value.selectedWantCollectionId,
                settings = deps.initialRedactedSettings(),
            ),
        )
}

internal fun buildStarredStateFlow(
    deps: MainUiSliceDeps,
    coreEntriesFlow: SharedFlow<CoreEntriesDerived>,
    redactedSettingsFlow: Flow<Settings>,
): StateFlow<StarredUiState> {
    val triggers =
        mergeStateTriggers(
            deps.catalogCollectionFeature.starredCollectionState,
            deps.inboxFeedsFeature.inFlightOfflineEntryIds,
            deps.inboxFeedsFeature.isManualRefreshing,
        )
    return combine(
            coreEntriesFlow
                .map {
                    Triple(
                        it.entryProjections.starredEntries,
                        it.entryProjections.readableEntryIds,
                        it.catalogProjections.catalog,
                    )
                }
                .distinctUntilChanged(),
            redactedSettingsFlow,
            triggers,
        ) { (starred, readableIds, catalog), settings, _ ->
            StarredUiState(
                starredEntries = starred,
                starredCollection = deps.catalogCollectionFeature.starredCollectionState.value,
                catalog = catalog,
                readableEntryIds = readableIds,
                inFlightOfflineEntryIds = deps.inboxFeedsFeature.inFlightOfflineEntryIds.value,
                isManualRefreshing = deps.inboxFeedsFeature.isManualRefreshing.value,
                settings = settings,
            )
        }
        .distinctUntilChanged()
        .stateIn(
            deps.scope,
            SharingStarted.WhileSubscribed(deps.stopTimeoutMillis),
            StarredUiState(settings = deps.initialRedactedSettings()),
        )
}

internal fun buildFeedsStateFlow(
    deps: MainUiSliceDeps,
    coreEntriesFlow: SharedFlow<CoreEntriesDerived>,
    redactedSettingsFlow: Flow<Settings>,
): StateFlow<FeedsUiState> {
    val feedsCoreFlow =
        coreEntriesFlow
            .map {
                FeedsCoreKey(
                    feeds = it.snapshot.feeds,
                    feedProjections = it.feedProjections,
                    tags = it.snapshot.tags,
                    entries = it.entryProjections.entries,
                )
            }
            .distinctUntilChanged()
    val triggers =
        mergeStateTriggers(
            deps.transientState.map { it.refreshingFeedIds to it.isSyncing }.distinctUntilChanged(),
            deps.inboxFeedsFeature.isManualRefreshing,
            deps.inboxFeedsFeature.isSyncActive,
            deps.inboxFeedsFeature.syncStatus,
        )
    return combine(feedsCoreFlow, redactedSettingsFlow, triggers) { coreKey, settings, _ ->
            val local = deps.transientState.value
            FeedsUiState(
                feeds = coreKey.feeds,
                activeFeeds = coreKey.feedProjections.activeFeeds,
                archivedFeeds = coreKey.feedProjections.archivedFeeds,
                tags = coreKey.tags,
                allEntries = coreKey.entries,
                refreshingFeedIds = local.refreshingFeedIds,
                isManualRefreshing = deps.inboxFeedsFeature.isManualRefreshing.value,
                isSyncing = local.isSyncing || deps.inboxFeedsFeature.isSyncActive.value,
                syncStatus = deps.inboxFeedsFeature.syncStatus.value,
                settings = settings,
            )
        }
        .distinctUntilChanged()
        .stateIn(
            deps.scope,
            SharingStarted.WhileSubscribed(deps.stopTimeoutMillis),
            FeedsUiState(
                isSyncing =
                    deps.transientState.value.isSyncing ||
                        deps.inboxFeedsFeature.isSyncActive.value,
                syncStatus = deps.inboxFeedsFeature.syncStatus.value,
                settings = deps.initialRedactedSettings(),
            ),
        )
}

internal fun buildOfflineStateFlow(
    deps: MainUiSliceDeps,
    coreEntriesFlow: SharedFlow<CoreEntriesDerived>,
    redactedSettingsFlow: Flow<Settings>,
): StateFlow<OfflineUiState> {
    val triggers =
        mergeStateTriggers(
            deps.inboxFeedsFeature.offlineSizes,
            deps.inboxFeedsFeature.inFlightOfflineEntryIds,
            deps.inboxFeedsFeature.isManualRefreshing,
        )
    return combine(
            coreEntriesFlow.map { it.entryProjections.offlineEntries }.distinctUntilChanged(),
            redactedSettingsFlow,
            triggers,
        ) { offlineEntries, settings, _ ->
            val sizes = deps.inboxFeedsFeature.offlineSizes.value
            OfflineUiState(
                offlineEntries = offlineEntries,
                offlineBytesByEntryId = sizes.bytesByEntryId,
                totalOfflineCacheBytes = sizes.totalBytes,
                inFlightOfflineEntryIds = deps.inboxFeedsFeature.inFlightOfflineEntryIds.value,
                isManualRefreshing = deps.inboxFeedsFeature.isManualRefreshing.value,
                settings = settings,
            )
        }
        .distinctUntilChanged()
        .stateIn(
            deps.scope,
            SharingStarted.WhileSubscribed(deps.stopTimeoutMillis),
            OfflineUiState(settings = deps.initialRedactedSettings()),
        )
}

internal fun buildReaderStateFlow(
    deps: MainUiSliceDeps,
    coreEntriesFlow: SharedFlow<CoreEntriesDerived>,
    redactedSettingsFlow: Flow<Settings>,
): StateFlow<ReaderUiState> {
    val initNav = deps.navBackStack.value
    val initReader = deps.readerFeature.state.value
    val initReaderId = initNav.selectedReaderEntryId
    val triggers =
        mergeStateTriggers(
            deps.readerFeature.state,
            deps.navBackStack
                .map {
                    Pair(
                        ReaderScopeKey(it.activeTab, it.selectedFeedId, it.selectedTag),
                        it.selectedReaderEntryId to it.isSearchOpen,
                    )
                }
                .distinctUntilChanged(),
            deps.inboxFeedsFeature.inFlightOfflineEntryIds,
        )
    return combine(
            coreEntriesFlow
                .map { it.entryProjections.entryById to it.snapshot.feeds }
                .distinctUntilChanged(),
            redactedSettingsFlow,
            triggers,
        ) { (entryById, feeds), settings, _ ->
            assembleReaderUiState(deps, entryById, feeds, settings)
        }
        .distinctUntilChanged()
        .stateIn(
            deps.scope,
            SharingStarted.WhileSubscribed(deps.stopTimeoutMillis),
            ReaderUiState(
                selectedReaderEntryId = initReaderId,
                isReaderHydrating =
                    initReaderId != null && initReaderId in initReader.activeHydratingIds,
                readerContentResetSeq = initReader.contentResetSeq,
                activeTab = initNav.activeTab,
                isSearchOpen = initNav.isSearchOpen,
                selectedFeedId = initNav.selectedFeedId,
                selectedTag = initNav.selectedTag,
                settings = deps.initialRedactedSettings(),
            ),
        )
}

internal fun assembleReaderUiState(
    deps: MainUiSliceDeps,
    entryById: Map<String, InboxEntry>,
    feeds: List<FeedItem>,
    settings: Settings,
): ReaderUiState {
    val reader = deps.readerFeature.state.value
    val nav = deps.navBackStack.value
    val selectedId = nav.selectedReaderEntryId
    val activeEntry = selectedId?.let { id ->
        entryById[id]?.let { base ->
            val full =
                reader.readerContent?.takeIf { it.itemId == base.id }
                    ?: reader.activePlayerNotesContent?.takeIf { it.itemId == base.id }
            base.mergeReaderContent(full)
        }
    }
    return ReaderUiState(
        selectedReaderEntryId = selectedId,
        activeReaderEntry = activeEntry,
        entryById = entryById,
        readerContent = reader.readerContent,
        activePlayerNotesContent = reader.activePlayerNotesContent,
        isReaderHydrating = selectedId != null && selectedId in reader.activeHydratingIds,
        readerContentResetSeq = reader.contentResetSeq,
        inFlightOfflineEntryIds = deps.inboxFeedsFeature.inFlightOfflineEntryIds.value,
        activeTab = nav.activeTab,
        isSearchOpen = nav.isSearchOpen,
        selectedFeedId = nav.selectedFeedId,
        selectedFeedTitle = feeds.firstOrNull { it.id == nav.selectedFeedId }?.title,
        selectedTag = nav.selectedTag,
        settings = settings,
    )
}

internal fun buildSearchStateFlow(
    deps: MainUiSliceDeps,
    coreEntriesFlow: SharedFlow<CoreEntriesDerived>,
    redactedSettingsFlow: Flow<Settings>,
): StateFlow<SearchUiState> {
    val initSearch = deps.searchFeature.state.value
    val triggers =
        mergeStateTriggers(
            deps.searchFeature.state,
            deps.navBackStack.map { it.isSearchOpen }.distinctUntilChanged(),
            deps.catalogCollectionFeature.catalogBrowseState,
            deps.inboxFeedsFeature.inFlightOfflineEntryIds,
        )
    return combine(
            coreEntriesFlow
                .map { it.entryProjections to it.catalogProjections.catalog }
                .distinctUntilChanged(),
            redactedSettingsFlow,
            triggers,
        ) { (entryProj, catalog), settings, _ ->
            SearchSliceInput(
                entryProjections = entryProj,
                catalog = catalog,
                search =
                    deps.searchFeature.state.value.copy(
                        isSearchOpen = deps.navBackStack.value.isSearchOpen
                    ),
                settings = settings,
            )
        }
        .scan<SearchSliceInput, SearchSliceMemo?>(null) { prev, input ->
            reduceSearchSliceMemo(prev, input, deps)
        }
        .filterNotNull()
        .map { it.uiState }
        .distinctUntilChanged()
        .stateIn(
            deps.scope,
            SharingStarted.WhileSubscribed(deps.stopTimeoutMillis),
            SearchUiState(
                isSearchOpen = deps.navBackStack.value.isSearchOpen,
                searchQuery = initSearch.searchQuery,
                settings = deps.initialRedactedSettings(),
            ),
        )
}

private fun reduceSearchSliceMemo(
    prev: SearchSliceMemo?,
    input: SearchSliceInput,
    deps: MainUiSliceDeps,
): SearchSliceMemo {
    val normQuery = input.search.searchQuery.trim().lowercase()
    val entriesChanged = prev == null || input.entryProjections.entries !== prev.rawEntries
    val queryChanged =
        prev == null ||
            normQuery != prev.normalizedQuery ||
            input.search.deepSearchQuery != prev.deepSearchQuery
    val deepChanged = prev == null || input.search.workspaceSearch !== prev.workspaceSearch
    val projection =
        if (entriesChanged || queryChanged || deepChanged) {
            buildSearchProjection(
                entries = input.entryProjections.entries,
                normalizedQuery = normQuery,
                deepSearchQuery = input.search.deepSearchQuery,
                workspaceSearch = input.search.workspaceSearch,
            )
        } else {
            prev.projection
        }
    val uiState =
        SearchUiState(
            isSearchOpen = input.search.isSearchOpen,
            searchQuery = input.search.searchQuery,
            searchResults = projection.results,
            workspaceSearch = projection.workspaceResult,
            catalogBrowseSearch = deps.catalogCollectionFeature.catalogBrowseState.value,
            catalog = input.catalog,
            allEntries = input.entryProjections.entries,
            entryById = input.entryProjections.entryById,
            readableEntryIds = input.entryProjections.readableEntryIds,
            inFlightOfflineEntryIds = deps.inboxFeedsFeature.inFlightOfflineEntryIds.value,
            settings = input.settings,
        )
    return SearchSliceMemo(
        rawEntries = input.entryProjections.entries,
        normalizedQuery = normQuery,
        deepSearchQuery = input.search.deepSearchQuery,
        workspaceSearch = input.search.workspaceSearch,
        projection = projection,
        uiState = uiState,
    )
}

internal fun buildSettingsStateFlow(deps: MainUiSliceDeps): StateFlow<SettingsUiState> {
    val initSnapKey = deps.latestSnapshot().toSettingsSnapshotKey()
    val initRawSettings = deps.latestSettings() ?: Settings()
    val snapshotSettingsFlow =
        deps.sharedSnapshotFlow
            .map { snap -> snap.toSettingsSnapshotKey() }
            .onStart {
                if (deps.sharedSnapshotFlow.replayCache.isEmpty()) {
                    emit(deps.latestSnapshot().toSettingsSnapshotKey())
                }
            }
            .distinctUntilChanged()
    val statusSignals =
        mergeStateTriggers(
            deps.transientState.map { it.isSyncing to it.localNetworkTier }.distinctUntilChanged(),
            deps.navBackStack.map { it.activeSettingsSubpage }.distinctUntilChanged(),
            deps.inboxFeedsFeature.syncStatus,
            deps.inboxFeedsFeature.isSyncActive,
        )
    return combine(deps.settingsFeature.settingsForUi, snapshotSettingsFlow, statusSignals) {
            rawSettings,
            snapKey,
            _ ->
            assembleSettingsUiState(deps, rawSettings, snapKey)
        }
        .distinctUntilChanged()
        .stateIn(
            deps.scope,
            SharingStarted.WhileSubscribed(deps.stopTimeoutMillis),
            assembleSettingsUiState(deps, initRawSettings, initSnapKey),
        )
}

internal fun assembleSettingsUiState(
    deps: MainUiSliceDeps,
    rawSettings: Settings,
    snapKey: SettingsSnapshotKey,
): SettingsUiState {
    val local = deps.transientState.value
    return SettingsUiState(
        settings = rawSettings.redactedForUi(),
        hasBearerToken = rawSettings.bearerToken.isNotBlank(),
        syncStatus = deps.inboxFeedsFeature.syncStatus.value,
        isSyncing = local.isSyncing || deps.inboxFeedsFeature.isSyncActive.value,
        localNetworkTier = local.localNetworkTier,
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
        activeSubpage = deps.navBackStack.value.activeSettingsSubpage,
    )
}

private fun RepositorySnapshot?.toSettingsSnapshotKey(): SettingsSnapshotKey {
    if (this == null) {
        return SettingsSnapshotKey(
            activePeers = emptyList(),
            feeds = emptyList(),
            activeFeeds = emptyList(),
            boards = emptyList(),
            enabledGenerators = emptyList(),
            consumedCount = 0,
            wantItemCount = 0,
            totalStarredCount = 0,
            inProgressCount = 0,
            offlineEntryCount = 0,
        )
    }
    val starredIds = HashSet<String>(catalog.starredEntryIds)
    for (entry in entries) {
        if (entry.isFavorite) {
            starredIds.add(entry.id)
        }
    }
    return SettingsSnapshotKey(
        activePeers = activePeers,
        feeds = feeds,
        activeFeeds = feeds.filter { !it.isArchived },
        boards = boards,
        enabledGenerators = catalog.generators.filter { it.enabled },
        consumedCount = catalog.consumedCount,
        wantItemCount = catalog.wantItemCount,
        totalStarredCount = starredIds.size,
        inProgressCount = computeInProgressItems(entries, catalog.activeStartedEntries).size,
        offlineEntryCount = entries.count { it.isCachedOffline },
    )
}

internal fun buildModalStateFlow(
    deps: MainUiSliceDeps,
    coreEntriesFlow: SharedFlow<CoreEntriesDerived>,
): StateFlow<ModalUiState> {
    val modalCoreFlow =
        coreEntriesFlow
            .map { core ->
                ModalCoreKey(
                    tags = core.snapshot.tags,
                    feeds = core.snapshot.feeds,
                    boards = core.snapshot.boards,
                    boardItems = core.snapshot.boardItems,
                    catalog = core.catalogProjections.catalog,
                    entryById = core.entryProjections.entryById,
                    ephemeralSnapshot = if (deps.hasEphemeralBoardItems()) core.snapshot else null,
                )
            }
            .distinctUntilChanged()
    val modalTriggers =
        mergeStateTriggers(
            deps.transientState
                .map { it.activeModal to it.enrichingCatalogEntryIds }
                .distinctUntilChanged(),
            deps.navBackStack.map { it.activeTab }.distinctUntilChanged(),
            deps.rankSessionFeature.session,
            deps.catalogDetailFeature.loadedState,
            deps.catalogDetailFeature.editingEntryState,
            deps.catalogDetailFeature.contextMembershipState,
            deps.diaryFeature.detailLogsState,
            deps.boardsFeature.state
                .map { it.paginationByBoardId to it.refreshingBoardIds }
                .distinctUntilChanged(),
            deps.inboxFeedsFeature.inFlightOfflineEntryIds,
        )
    return combine(modalCoreFlow, deps.settingsFeature.settingsForUi, modalTriggers) {
            coreKey,
            rawSettings,
            _ ->
            assembleModalUiState(deps, coreKey, rawSettings)
        }
        .distinctUntilChanged()
        .stateIn(
            deps.scope,
            SharingStarted.WhileSubscribed(deps.stopTimeoutMillis),
            ModalUiState(
                activeModal = deps.transientState.value.activeModal,
                rankSession = deps.rankSessionFeature.session.value,
                hasBearerToken = deps.latestSettings()?.bearerToken?.isNotBlank() == true,
                activeTab = deps.navBackStack.value.activeTab,
                settings = deps.initialRedactedSettings(),
            ),
        )
}

internal fun assembleModalUiState(
    deps: MainUiSliceDeps,
    coreKey: ModalCoreKey,
    rawSettings: Settings,
): ModalUiState {
    val local = deps.transientState.value
    val loadedDetail = deps.catalogDetailFeature.loadedState.value
    val boards = deps.boardsFeature.state.value
    return ModalUiState(
        activeModal = local.activeModal,
        rankSession = deps.rankSessionFeature.session.value,
        catalogDetail = loadedDetail.detail,
        catalogDetailParsedMetadata = loadedDetail.parsedMetadata,
        catalogEntryContextMembership = deps.catalogDetailFeature.contextMembershipState.value,
        catalogDetailLogs = deps.diaryFeature.detailLogsState.value,
        editingCatalogEntry = deps.catalogDetailFeature.editingEntryState.value,
        enrichingCatalogEntryIds = local.enrichingCatalogEntryIds,
        hasBearerToken = rawSettings.bearerToken.isNotBlank(),
        activeTab = deps.navBackStack.value.activeTab,
        tags = coreKey.tags,
        feeds = coreKey.feeds,
        boards = coreKey.boards,
        boardItemsByBoardId = coreKey.boardItems,
        boardPaginationByBoardId =
            deps.reconcileBoardsPagination(boards, coreKey.ephemeralSnapshot),
        refreshingBoardIds = boards.refreshingBoardIds,
        inFlightOfflineEntryIds = deps.inboxFeedsFeature.inFlightOfflineEntryIds.value,
        catalog = coreKey.catalog,
        entryById = coreKey.entryById,
        settings = rawSettings.redactedForUi(),
    )
}
