package com.grayvines.roche.ui.shell

import com.grayvines.roche.data.RepositorySnapshot
import com.grayvines.roche.data.WorkspaceSearchResult
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardSummary
import com.grayvines.roche.data.catalog.CatalogSearchEntryMatch
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.catalog.CollectionGeneratorState
import com.grayvines.roche.data.catalog.DiaryEntryItem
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
import com.grayvines.roche.ui.catalog.CatalogCollectionUiState
import com.grayvines.roche.ui.inbox.EntryProjections
import com.grayvines.roche.ui.inbox.FeedProjections
import com.grayvines.roche.ui.inbox.resolveVisible
import com.grayvines.roche.ui.search.SearchFeatureState
import com.grayvines.roche.ui.search.SearchProjection
import com.grayvines.roche.ui.search.buildSearchProjection
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.scan

private data class ShellSettingsKey(
    val themeMode: ThemeMode,
    val headlineFont: HeadlineFont,
    val readerFontScale: Float,
    val bottomNavTabs: List<AppTab>,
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

internal data class HomeCoreKey(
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

internal data class QueueCoreKey(
    val entryById: Map<String, InboxEntry>,
    val audioQueueEntryIds: List<String>,
    val queueEntries: List<InboxEntry>,
    val inProgressItems: List<InProgressItem>,
    val catalog: CatalogSnapshot,
    val readableEntryIds: Set<String>,
)

internal data class StarredCoreKey(
    val starredEntries: List<InboxEntry>,
    val entryById: Map<String, InboxEntry>,
    val audioQueueEntryIds: List<String>,
    val readableEntryIds: Set<String>,
    val catalog: CatalogSnapshot,
)

internal data class FeedsCoreKey(
    val feeds: List<FeedItem>,
    val feedProjections: FeedProjections,
    val tags: List<TagItem>,
)

internal data class ReaderCoreKey(
    val entryById: Map<String, InboxEntry>,
    val feeds: List<FeedItem>,
    val audioQueueEntryIds: List<String>,
    val queueEntries: List<InboxEntry>,
)

private data class ReaderScopeKey(
    val activeTab: AppTab,
    val selectedFeedId: String?,
    val selectedTag: String?,
)

private data class SearchCoreKey(
    val entryProjections: EntryProjections,
    val catalog: CatalogSnapshot,
    val tags: List<TagItem>,
    val audioQueueEntryIds: List<String>,
)

private data class SearchSliceInput(
    val entryProjections: EntryProjections,
    val catalog: CatalogSnapshot,
    val tags: List<TagItem>,
    val audioQueueEntryIds: List<String>,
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
    val audioQueueEntryIds: List<String>,
    val catalog: CatalogSnapshot,
    val entryById: Map<String, InboxEntry>,
    val ephemeralSnapshot: RepositorySnapshot?,
)

private fun MainUiSliceDeps.currentRedactedSettings(): Settings =
    (latestSettings() ?: Settings()).redactedForUi()

internal fun MainUiSliceDeps.currentLiveSnapshot(): RepositorySnapshot? =
    latestSnapshot() ?: sharedSnapshotFlow.replayCache.lastOrNull()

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
        inboxUnreadCount = unreadCount,
    )
}

internal fun buildShellStateFlow(
    deps: MainUiSliceDeps,
    redactedSettingsFlow: Flow<Settings>,
): StateFlow<ShellUiState> {
    val snapshotHeaderFlow =
        deps.sharedSnapshotFlow
            .map { snap -> false to snap.visibleInboxUnreadCount }
            .onStart {
                if (deps.sharedSnapshotFlow.replayCache.isEmpty()) {
                    val cached = deps.latestSnapshot()
                    val unread = cached?.visibleInboxUnreadCount ?: 0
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
        .stateInRefreshingSlice(deps.scope, deps.stopTimeoutMillis) {
            val snap = deps.currentLiveSnapshot()
            val unread = snap?.visibleInboxUnreadCount ?: 0
            buildShellUiStateSnapshot(
                deps = deps,
                isLoading = snap == null,
                unreadCount = unread,
                sKey = buildShellSettingsKey(deps.currentRedactedSettings()),
            )
        }
}

internal fun assembleHomeUiState(
    deps: MainUiSliceDeps,
    coreKey: HomeCoreKey?,
    settings: Settings,
): HomeUiState =
    if (coreKey == null) {
        HomeUiState(
            resolvingMusicEntryId = deps.drawLauncherFeature.resolvingMusicEntryId.value,
            isManualRefreshing = deps.inboxFeedsFeature.isManualRefreshing.value,
            settings = settings,
        )
    } else {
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

internal fun buildHomeStateFlow(
    deps: MainUiSliceDeps,
    coreEntries: CoreEntriesSource,
    redactedSettingsFlow: Flow<Settings>,
): StateFlow<HomeUiState> {
    val homeCoreFlow =
        coreEntries.flow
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
            assembleHomeUiState(deps, coreKey, settings)
        }
        .distinctUntilChanged()
        .stateInRefreshingSlice(deps.scope, deps.stopTimeoutMillis) {
            val coreKey =
                coreEntries.current()?.let {
                    HomeCoreKey(
                        entryProjections = it.entryProjections,
                        inProgressItems = it.inProgressItems,
                        catalog = it.catalogProjections.catalog,
                    )
                }
            assembleHomeUiState(deps, coreKey, deps.currentRedactedSettings())
        }
}

internal fun assembleInboxUiState(
    deps: MainUiSliceDeps,
    core: CoreEntriesDerived?,
    settings: Settings,
): InboxUiState {
    val local = deps.transientState.value
    val nav = deps.navBackStack.value
    val isSyncing = local.isSyncing || deps.inboxFeedsFeature.isSyncActive.value
    if (core == null) {
        return InboxUiState(
            isInitialLoading = true,
            activeFilter = local.activeFilter,
            activeFormatFilter = local.activeFormatFilter,
            selectedTag = nav.selectedTag,
            selectedFeedId = nav.selectedFeedId,
            scopeOriginTab = nav.scopeOriginTab,
            isManualRefreshing = deps.inboxFeedsFeature.isManualRefreshing.value,
            isSyncing = isSyncing,
            inFlightOfflineEntryIds = deps.inboxFeedsFeature.inFlightOfflineEntryIds.value,
            refreshingFeedIds = local.refreshingFeedIds,
            backfillingFeedId = local.backfillingFeedId,
            feedBackfillCursors = local.feedBackfillCursors,
            settings = settings,
        )
    }
    return InboxUiState(
        isInitialLoading = false,
        activeFilter = core.activeFilter,
        activeFormatFilter = core.activeFormatFilter,
        selectedTag = nav.selectedTag,
        selectedFeedId = nav.selectedFeedId,
        scopeOriginTab = nav.scopeOriginTab,
        allEntries = core.entryProjections.entries,
        visibleEntries = core.scopeBuckets.resolveVisible(nav.selectedFeedId, nav.selectedTag),
        unscopedInboxEntries = core.scopeBuckets.unscopedEntries,
        entriesByFeedId = core.scopeBuckets.entriesByFeedId,
        entriesByTag = core.scopeBuckets.entriesByTag,
        hasPrecomputedBuckets = true,
        entryById = core.entryProjections.entryById,
        readableEntryIds = core.entryProjections.readableEntryIds,
        feeds = core.snapshot.feeds,
        tags = core.snapshot.tags,
        audioQueueEntryIds = core.queueItemIds,
        isManualRefreshing = deps.inboxFeedsFeature.isManualRefreshing.value,
        isSyncing = isSyncing,
        inFlightOfflineEntryIds = deps.inboxFeedsFeature.inFlightOfflineEntryIds.value,
        refreshingFeedIds = local.refreshingFeedIds,
        backfillingFeedId = local.backfillingFeedId,
        feedBackfillCursors = local.feedBackfillCursors,
        settings = settings,
    )
}

internal fun buildInboxStateFlow(
    deps: MainUiSliceDeps,
    coreEntries: CoreEntriesSource,
    redactedSettingsFlow: Flow<Settings>,
): StateFlow<InboxUiState> {
    val triggers = buildInboxStateTriggers(deps)
    return combine(coreEntries.flow, redactedSettingsFlow, triggers) { core, settings, _ ->
            assembleInboxUiState(deps, core, settings)
        }
        .distinctUntilChanged()
        .stateInRefreshingSlice(deps.scope, deps.stopTimeoutMillis) {
            assembleInboxUiState(deps, coreEntries.current(), deps.currentRedactedSettings())
        }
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
        .stateInRefreshingSlice(deps.scope, deps.stopTimeoutMillis) {
            val snapKey =
                deps.currentLiveSnapshot().toBoardsSnapshotKey(deps.hasEphemeralBoardItems())
            assembleBoardsUiState(deps, snapKey, deps.currentRedactedSettings())
        }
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

internal fun assembleListsUiState(
    deps: MainUiSliceDeps,
    catalog: CatalogSnapshot,
    readableIds: Set<String>,
    settings: Settings,
): ListsUiState =
    ListsUiState(
        catalog = catalog,
        selectedCatalogCollectionId = deps.transientState.value.selectedCatalogCollectionId,
        activeCollection = deps.catalogCollectionFeature.activeCollectionState.value,
        readableEntryIds = readableIds,
        resolvingMusicEntryId = deps.drawLauncherFeature.resolvingMusicEntryId.value,
        isManualRefreshing = deps.inboxFeedsFeature.isManualRefreshing.value,
        settings = settings,
    )

internal fun buildListsStateFlow(
    deps: MainUiSliceDeps,
    coreEntries: CoreEntriesSource,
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
            coreEntries.flow
                .map { it.catalogProjections.catalog to it.entryProjections.readableEntryIds }
                .distinctUntilChanged(),
            redactedSettingsFlow,
            triggers,
        ) { (catalog, readableIds), settings, _ ->
            assembleListsUiState(deps, catalog, readableIds, settings)
        }
        .distinctUntilChanged()
        .stateInRefreshingSlice(deps.scope, deps.stopTimeoutMillis) {
            val core = coreEntries.current()
            assembleListsUiState(
                deps = deps,
                catalog = core?.catalogProjections?.catalog ?: CatalogSnapshot(),
                readableIds = core?.entryProjections?.readableEntryIds.orEmpty(),
                settings = deps.currentRedactedSettings(),
            )
        }
}

internal fun assembleDiaryUiState(
    deps: MainUiSliceDeps,
    catalog: CatalogSnapshot,
    readableIds: Set<String>,
    settings: Settings,
): DiaryScreenUiState =
    DiaryScreenUiState(
        diary = deps.diaryFeature.diaryState.value,
        catalog = catalog,
        readableEntryIds = readableIds,
        isManualRefreshing = deps.inboxFeedsFeature.isManualRefreshing.value,
        settings = settings,
    )

internal fun buildDiaryStateFlow(
    deps: MainUiSliceDeps,
    coreEntries: CoreEntriesSource,
    redactedSettingsFlow: Flow<Settings>,
): StateFlow<DiaryScreenUiState> {
    val triggers =
        mergeStateTriggers(deps.diaryFeature.diaryState, deps.inboxFeedsFeature.isManualRefreshing)
    return combine(
            coreEntries.flow
                .map { it.catalogProjections.catalog to it.entryProjections.readableEntryIds }
                .distinctUntilChanged(),
            redactedSettingsFlow,
            triggers,
        ) { (catalog, readableIds), settings, _ ->
            assembleDiaryUiState(deps, catalog, readableIds, settings)
        }
        .distinctUntilChanged()
        .stateInRefreshingSlice(deps.scope, deps.stopTimeoutMillis) {
            val core = coreEntries.current()
            assembleDiaryUiState(
                deps = deps,
                catalog = core?.catalogProjections?.catalog ?: CatalogSnapshot(),
                readableIds = core?.entryProjections?.readableEntryIds.orEmpty(),
                settings = deps.currentRedactedSettings(),
            )
        }
}

internal fun assembleQueueUiState(
    deps: MainUiSliceDeps,
    coreKey: QueueCoreKey?,
    settings: Settings,
): QueueUiState =
    QueueUiState(
        entryById = coreKey?.entryById.orEmpty(),
        audioQueueEntryIds = coreKey?.audioQueueEntryIds.orEmpty(),
        queueEntries = coreKey?.queueEntries.orEmpty(),
        inProgressItems = coreKey?.inProgressItems.orEmpty(),
        catalog = coreKey?.catalog ?: CatalogSnapshot(),
        selectedWantCollectionId = deps.transientState.value.selectedWantCollectionId,
        activeWantQueue = deps.catalogCollectionFeature.activeWantQueueState.value,
        readableEntryIds = coreKey?.readableEntryIds.orEmpty(),
        isManualRefreshing = deps.inboxFeedsFeature.isManualRefreshing.value,
        settings = settings,
    )

internal fun buildQueueStateFlow(
    deps: MainUiSliceDeps,
    coreEntries: CoreEntriesSource,
    redactedSettingsFlow: Flow<Settings>,
): StateFlow<QueueUiState> {
    val triggers =
        mergeStateTriggers(
            deps.transientState.map { it.selectedWantCollectionId }.distinctUntilChanged(),
            deps.catalogCollectionFeature.activeWantQueueState,
            deps.inboxFeedsFeature.isManualRefreshing,
        )
    return combine(
            coreEntries.flow.map(::toQueueCoreKey).distinctUntilChanged(),
            redactedSettingsFlow,
            triggers,
        ) { coreKey, settings, _ ->
            assembleQueueUiState(deps, coreKey, settings)
        }
        .distinctUntilChanged()
        .stateInRefreshingSlice(deps.scope, deps.stopTimeoutMillis) {
            assembleQueueUiState(
                deps = deps,
                coreKey = coreEntries.current()?.let(::toQueueCoreKey),
                settings = deps.currentRedactedSettings(),
            )
        }
}

internal fun toQueueCoreKey(core: CoreEntriesDerived): QueueCoreKey =
    QueueCoreKey(
        entryById = core.entryProjections.entryById,
        audioQueueEntryIds = core.queueItemIds,
        queueEntries = core.queueEntries,
        inProgressItems = core.inProgressItems,
        catalog = core.catalogProjections.catalog,
        readableEntryIds = core.entryProjections.readableEntryIds,
    )

internal fun assembleStarredUiState(
    deps: MainUiSliceDeps,
    coreKey: StarredCoreKey?,
    settings: Settings,
): StarredUiState =
    StarredUiState(
        starredEntries = coreKey?.starredEntries.orEmpty(),
        entryById = coreKey?.entryById.orEmpty(),
        audioQueueEntryIds = coreKey?.audioQueueEntryIds.orEmpty(),
        starredCollection = deps.catalogCollectionFeature.starredCollectionState.value,
        catalog = coreKey?.catalog ?: CatalogSnapshot(),
        readableEntryIds = coreKey?.readableEntryIds.orEmpty(),
        inFlightOfflineEntryIds = deps.inboxFeedsFeature.inFlightOfflineEntryIds.value,
        isManualRefreshing = deps.inboxFeedsFeature.isManualRefreshing.value,
        settings = settings,
    )

internal fun toStarredCoreKey(core: CoreEntriesDerived): StarredCoreKey =
    StarredCoreKey(
        starredEntries = core.entryProjections.starredEntries,
        entryById = core.entryProjections.entryById,
        audioQueueEntryIds = core.queueItemIds,
        readableEntryIds = core.entryProjections.readableEntryIds,
        catalog = core.catalogProjections.catalog,
    )

internal fun buildStarredStateFlow(
    deps: MainUiSliceDeps,
    coreEntries: CoreEntriesSource,
    redactedSettingsFlow: Flow<Settings>,
): StateFlow<StarredUiState> {
    val triggers =
        mergeStateTriggers(
            deps.catalogCollectionFeature.starredCollectionState,
            deps.inboxFeedsFeature.inFlightOfflineEntryIds,
            deps.inboxFeedsFeature.isManualRefreshing,
        )
    return combine(
            coreEntries.flow.map(::toStarredCoreKey).distinctUntilChanged(),
            redactedSettingsFlow,
            triggers,
        ) { coreKey, settings, _ ->
            assembleStarredUiState(deps, coreKey, settings)
        }
        .distinctUntilChanged()
        .stateInRefreshingSlice(deps.scope, deps.stopTimeoutMillis) {
            assembleStarredUiState(
                deps = deps,
                coreKey = coreEntries.current()?.let(::toStarredCoreKey),
                settings = deps.currentRedactedSettings(),
            )
        }
}

internal fun assembleFeedsUiState(
    deps: MainUiSliceDeps,
    coreKey: FeedsCoreKey?,
    settings: Settings,
): FeedsUiState =
    FeedsUiState(
        feeds = coreKey?.feeds.orEmpty(),
        activeFeeds = coreKey?.feedProjections?.activeFeeds.orEmpty(),
        archivedFeeds = coreKey?.feedProjections?.archivedFeeds.orEmpty(),
        tags = coreKey?.tags.orEmpty(),
        selectedTag = deps.navBackStack.value.selectedTag,
        refreshingFeedIds = deps.transientState.value.refreshingFeedIds,
        isManualRefreshing = deps.inboxFeedsFeature.isManualRefreshing.value,
        settings = settings,
    )

internal fun toFeedsCoreKey(core: CoreEntriesDerived): FeedsCoreKey =
    FeedsCoreKey(
        feeds = core.snapshot.feeds,
        feedProjections = core.feedProjections,
        tags = core.snapshot.tags,
    )

internal fun buildFeedsStateFlow(
    deps: MainUiSliceDeps,
    coreEntries: CoreEntriesSource,
    redactedSettingsFlow: Flow<Settings>,
): StateFlow<FeedsUiState> {
    val triggers =
        mergeStateTriggers(
            deps.navBackStack.map { it.selectedTag }.distinctUntilChanged(),
            deps.transientState.map { it.refreshingFeedIds }.distinctUntilChanged(),
            deps.inboxFeedsFeature.isManualRefreshing,
        )
    return combine(
            coreEntries.flow.map(::toFeedsCoreKey).distinctUntilChanged(),
            redactedSettingsFlow,
            triggers,
        ) { coreKey, settings, _ ->
            assembleFeedsUiState(deps, coreKey, settings)
        }
        .distinctUntilChanged()
        .stateInRefreshingSlice(deps.scope, deps.stopTimeoutMillis) {
            assembleFeedsUiState(
                deps = deps,
                coreKey = coreEntries.current()?.let(::toFeedsCoreKey),
                settings = deps.currentRedactedSettings(),
            )
        }
}

internal fun assembleOfflineUiState(
    deps: MainUiSliceDeps,
    offlineEntries: List<InboxEntry>,
    entryById: Map<String, InboxEntry>,
    settings: Settings,
): OfflineUiState {
    val sizes = deps.inboxFeedsFeature.offlineSizes.value
    return OfflineUiState(
        offlineEntries = offlineEntries,
        entryById = entryById,
        offlineBytesByEntryId = sizes.bytesByEntryId,
        totalOfflineCacheBytes = sizes.totalBytes,
        inFlightOfflineEntryIds = deps.inboxFeedsFeature.inFlightOfflineEntryIds.value,
        isManualRefreshing = deps.inboxFeedsFeature.isManualRefreshing.value,
        settings = settings,
    )
}

internal fun buildOfflineStateFlow(
    deps: MainUiSliceDeps,
    coreEntries: CoreEntriesSource,
    redactedSettingsFlow: Flow<Settings>,
): StateFlow<OfflineUiState> {
    val triggers =
        mergeStateTriggers(
            deps.inboxFeedsFeature.offlineSizes,
            deps.inboxFeedsFeature.inFlightOfflineEntryIds,
            deps.inboxFeedsFeature.isManualRefreshing,
        )
    return combine(
            coreEntries.flow
                .map { it.entryProjections.offlineEntries to it.entryProjections.entryById }
                .distinctUntilChanged(),
            redactedSettingsFlow,
            triggers,
        ) { (offlineEntries, entryById), settings, _ ->
            assembleOfflineUiState(deps, offlineEntries, entryById, settings)
        }
        .distinctUntilChanged()
        .stateInRefreshingSlice(deps.scope, deps.stopTimeoutMillis) {
            val core = coreEntries.current()
            assembleOfflineUiState(
                deps = deps,
                offlineEntries = core?.entryProjections?.offlineEntries.orEmpty(),
                entryById = core?.entryProjections?.entryById.orEmpty(),
                settings = deps.currentRedactedSettings(),
            )
        }
}

internal fun toReaderCoreKey(core: CoreEntriesDerived): ReaderCoreKey =
    ReaderCoreKey(
        entryById = core.entryProjections.entryById,
        feeds = core.snapshot.feeds,
        audioQueueEntryIds = core.queueItemIds,
        queueEntries = core.queueEntries,
    )

internal fun buildReaderStateFlow(
    deps: MainUiSliceDeps,
    coreEntries: CoreEntriesSource,
    redactedSettingsFlow: Flow<Settings>,
): StateFlow<ReaderUiState> {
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
            coreEntries.flow.map(::toReaderCoreKey).distinctUntilChanged(),
            redactedSettingsFlow,
            triggers,
        ) { coreKey, settings, _ ->
            assembleReaderUiState(deps, coreKey, settings)
        }
        .distinctUntilChanged()
        .stateInRefreshingSlice(deps.scope, deps.stopTimeoutMillis) {
            val coreKey =
                coreEntries.current()?.let(::toReaderCoreKey)
                    ?: ReaderCoreKey(
                        entryById = emptyMap(),
                        feeds = emptyList(),
                        audioQueueEntryIds = emptyList(),
                        queueEntries = emptyList(),
                    )
            assembleReaderUiState(deps, coreKey, deps.currentRedactedSettings())
        }
}

internal fun assembleReaderUiState(
    deps: MainUiSliceDeps,
    coreKey: ReaderCoreKey,
    settings: Settings,
): ReaderUiState {
    val reader = deps.readerFeature.state.value
    val nav = deps.navBackStack.value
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
        inFlightOfflineEntryIds = deps.inboxFeedsFeature.inFlightOfflineEntryIds.value,
        activeTab = nav.activeTab,
        isSearchOpen = nav.isSearchOpen,
        selectedFeedId = nav.selectedFeedId,
        selectedFeedTitle = coreKey.feeds.firstOrNull { it.id == nav.selectedFeedId }?.title,
        selectedTag = nav.selectedTag,
        settings = settings,
    )
}

internal fun buildSearchStateFlow(
    deps: MainUiSliceDeps,
    coreEntries: CoreEntriesSource,
    redactedSettingsFlow: Flow<Settings>,
): StateFlow<SearchUiState> {
    val triggers =
        mergeStateTriggers(
            deps.searchFeature.state,
            deps.navBackStack.map { it.isSearchOpen }.distinctUntilChanged(),
            deps.catalogCollectionFeature.catalogBrowseState,
            deps.inboxFeedsFeature.inFlightOfflineEntryIds,
        )
    return combine(
            coreEntries.flow
                .map {
                    SearchCoreKey(
                        entryProjections = it.entryProjections,
                        catalog = it.catalogProjections.catalog,
                        tags = it.snapshot.tags,
                        audioQueueEntryIds = it.queueItemIds,
                    )
                }
                .distinctUntilChanged(),
            redactedSettingsFlow,
            triggers,
        ) { coreKey, settings, _ ->
            SearchSliceInput(
                entryProjections = coreKey.entryProjections,
                catalog = coreKey.catalog,
                tags = coreKey.tags,
                audioQueueEntryIds = coreKey.audioQueueEntryIds,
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
        .stateInRefreshingSlice(deps.scope, deps.stopTimeoutMillis) {
            assembleSearchSnapshotNow(deps, coreEntries.current(), deps.currentRedactedSettings())
        }
}

internal fun assembleSearchSnapshotNow(
    deps: MainUiSliceDeps,
    core: CoreEntriesDerived?,
    settings: Settings,
): SearchUiState {
    val search =
        deps.searchFeature.state.value.copy(isSearchOpen = deps.navBackStack.value.isSearchOpen)
    if (core == null) {
        return SearchUiState(
            isSearchOpen = search.isSearchOpen,
            searchQuery = search.searchQuery,
            catalogBrowseSearch = deps.catalogCollectionFeature.catalogBrowseState.value,
            inFlightOfflineEntryIds = deps.inboxFeedsFeature.inFlightOfflineEntryIds.value,
            settings = settings,
        )
    }
    return reduceSearchSliceMemo(
            prev = null,
            input =
                SearchSliceInput(
                    entryProjections = core.entryProjections,
                    catalog = core.catalogProjections.catalog,
                    tags = core.snapshot.tags,
                    audioQueueEntryIds = core.queueItemIds,
                    search = search,
                    settings = settings,
                ),
            deps = deps,
        )
        .uiState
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
            tags = input.tags,
            audioQueueEntryIds = input.audioQueueEntryIds,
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
    return combine(deps.settingsForUi, snapshotSettingsFlow, statusSignals) {
            rawSettings,
            snapKey,
            _ ->
            assembleSettingsUiState(deps, rawSettings, snapKey)
        }
        .distinctUntilChanged()
        .stateInRefreshingSlice(deps.scope, deps.stopTimeoutMillis) {
            assembleSettingsUiState(
                deps = deps,
                rawSettings = deps.latestSettings() ?: Settings(),
                snapKey = deps.currentLiveSnapshot().toSettingsSnapshotKey(),
            )
        }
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
        activeFeeds = feeds.filter { !it.isArchived },
        boards = boards,
        enabledGenerators = catalog.generators.filter { it.enabled },
        consumedCount = catalog.consumedCount,
        wantItemCount = catalog.wantItemCount,
        totalStarredCount = starredIds.size,
        inProgressCount = inProgressIds.size,
        offlineEntryCount = offlineCount,
    )
}

internal data class ModalCatalogOverlayFallback(
    val activeCollection: CatalogCollectionUiState = CatalogCollectionUiState(),
    val starredCollection: CatalogCollectionUiState = CatalogCollectionUiState(),
    val activeWantQueue: CatalogCollectionUiState = CatalogCollectionUiState(),
    val diaryEntries: List<DiaryEntryItem> = emptyList(),
    val searchCatalogMatches: List<CatalogSearchEntryMatch> = emptyList(),
    val browseCatalogMatches: List<CatalogSearchEntryMatch> = emptyList(),
)

internal fun toModalCoreKey(deps: MainUiSliceDeps, core: CoreEntriesDerived?): ModalCoreKey =
    if (core == null) {
        ModalCoreKey(
            tags = emptyList(),
            feeds = emptyList(),
            boards = emptyList(),
            boardItems = emptyMap(),
            audioQueueEntryIds = emptyList(),
            catalog = CatalogSnapshot(),
            entryById = emptyMap(),
            ephemeralSnapshot = null,
        )
    } else {
        ModalCoreKey(
            tags = core.snapshot.tags,
            feeds = core.snapshot.feeds,
            boards = core.snapshot.boards,
            boardItems = core.snapshot.boardItems,
            audioQueueEntryIds = core.queueItemIds,
            catalog = core.catalogProjections.catalog,
            entryById = core.entryProjections.entryById,
            ephemeralSnapshot = if (deps.hasEphemeralBoardItems()) core.snapshot else null,
        )
    }

internal fun buildModalStateFlow(
    deps: MainUiSliceDeps,
    coreEntries: CoreEntriesSource,
): StateFlow<ModalUiState> {
    val modalCoreFlow = buildModalCoreFlow(deps, coreEntries)
    val modalTriggers = buildModalTriggersFlow(deps)
    return combine(modalCoreFlow, deps.settingsForUi, modalTriggers) { coreKey, rawSettings, _ ->
            assembleModalUiState(deps, coreKey, rawSettings)
        }
        .distinctUntilChanged()
        .stateInRefreshingSlice(deps.scope, deps.stopTimeoutMillis) {
            assembleModalUiState(
                deps = deps,
                coreKey = toModalCoreKey(deps, coreEntries.current()),
                rawSettings = deps.latestSettings() ?: Settings(),
            )
        }
}

internal fun buildModalCoreFlow(
    deps: MainUiSliceDeps,
    coreEntries: CoreEntriesSource,
): Flow<ModalCoreKey> =
    coreEntries.flow.map { core -> toModalCoreKey(deps, core) }.distinctUntilChanged()

internal data class ModalOverlayGateKey(
    val isFeedContext: Boolean,
    val isCatalogOverlay: Boolean,
    val hasCatalogDetail: Boolean,
    val hasCatalogEntryContext: Boolean,
    val hasEditingCatalogEntry: Boolean,
)

private fun ActiveModalSheet?.toOverlayGateKey(): ModalOverlayGateKey =
    ModalOverlayGateKey(
        isFeedContext = this is ActiveModalSheet.FeedContext,
        isCatalogOverlay = isCatalogOverlayModal,
        hasCatalogDetail = catalogDetailEntryId != null,
        hasCatalogEntryContext = catalogEntryContextEntryId != null,
        hasEditingCatalogEntry = editingCatalogEntryId != null,
    )

@OptIn(ExperimentalCoroutinesApi::class)
internal fun buildModalTriggersFlow(deps: MainUiSliceDeps): Flow<Unit> {
    val gatedOverlayTriggers =
        deps.transientState
            .map { it.activeModal.toOverlayGateKey() }
            .distinctUntilChanged()
            .flatMapLatest { gate -> buildModalGatedOverlayFlow(deps, gate) }
    return mergeStateTriggers(
        deps.transientState
            .map { it.activeModal to it.enrichingCatalogEntryIds }
            .distinctUntilChanged(),
        deps.navBackStack.map { it.activeTab }.distinctUntilChanged(),
        deps.rankSessionFeature.session,
        deps.boardsFeature.state
            .map { it.paginationByBoardId to it.refreshingBoardIds }
            .distinctUntilChanged(),
        deps.inboxFeedsFeature.inFlightOfflineEntryIds,
        gatedOverlayTriggers,
    )
}

internal fun buildModalGatedOverlayFlow(
    deps: MainUiSliceDeps,
    gate: ModalOverlayGateKey,
): Flow<Unit> {
    val flows =
        buildList<Flow<*>> {
            if (gate.isFeedContext) {
                add(
                    deps.transientState
                        .map { it.backfillingFeedId to it.feedBackfillCursors }
                        .distinctUntilChanged()
                )
            }
            if (gate.hasCatalogDetail) {
                add(deps.catalogDetailFeature.loadedState)
                add(deps.diaryFeature.detailLogsState)
            }
            if (gate.hasCatalogEntryContext) {
                add(deps.catalogDetailFeature.contextMembershipState)
            }
            if (gate.hasEditingCatalogEntry) {
                add(deps.catalogDetailFeature.editingEntryState)
            }
            if (gate.isCatalogOverlay) {
                add(deps.catalogCollectionFeature.activeCollectionState)
                add(deps.catalogCollectionFeature.starredCollectionState)
                add(deps.catalogCollectionFeature.activeWantQueueState)
                add(deps.diaryFeature.diaryState.map { it.entries }.distinctUntilChanged())
                add(
                    deps.searchFeature.state
                        .map { it.workspaceSearch.matchedCatalogEntries }
                        .distinctUntilChanged()
                )
                add(
                    deps.catalogCollectionFeature.catalogBrowseState
                        .map { it.matches }
                        .distinctUntilChanged()
                )
            }
        }
    return if (flows.isEmpty()) flowOf(Unit) else mergeStateTriggers(flows)
}

internal fun resolveModalCatalogFallback(
    deps: MainUiSliceDeps,
    isCatalogOverlay: Boolean,
): ModalCatalogOverlayFallback =
    if (isCatalogOverlay) {
        ModalCatalogOverlayFallback(
            activeCollection = deps.catalogCollectionFeature.activeCollectionState.value,
            starredCollection = deps.catalogCollectionFeature.starredCollectionState.value,
            activeWantQueue = deps.catalogCollectionFeature.activeWantQueueState.value,
            diaryEntries = deps.diaryFeature.diaryState.value.entries,
            searchCatalogMatches =
                deps.searchFeature.state.value.workspaceSearch.matchedCatalogEntries,
            browseCatalogMatches = deps.catalogCollectionFeature.catalogBrowseState.value.matches,
        )
    } else {
        ModalCatalogOverlayFallback()
    }

internal fun assembleModalUiState(
    deps: MainUiSliceDeps,
    coreKey: ModalCoreKey,
    rawSettings: Settings,
): ModalUiState {
    val local = deps.transientState.value
    val gate = local.activeModal.toOverlayGateKey()
    val loadedDetail =
        if (gate.hasCatalogDetail) deps.catalogDetailFeature.loadedState.value else null
    val boards = deps.boardsFeature.state.value
    val fallback = resolveModalCatalogFallback(deps, gate.isCatalogOverlay)
    return ModalUiState(
        activeModal = local.activeModal,
        rankSession = deps.rankSessionFeature.session.value,
        catalogDetail = loadedDetail?.detail,
        catalogDetailParsedMetadata = loadedDetail?.parsedMetadata,
        catalogEntryContextMembership =
            if (gate.hasCatalogEntryContext) {
                deps.catalogDetailFeature.contextMembershipState.value
            } else {
                null
            },
        catalogDetailLogs =
            if (gate.hasCatalogDetail) deps.diaryFeature.detailLogsState.value else null,
        editingCatalogEntry =
            if (gate.hasEditingCatalogEntry) {
                deps.catalogDetailFeature.editingEntryState.value
            } else {
                null
            },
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
        audioQueueEntryIds = coreKey.audioQueueEntryIds,
        backfillingFeedId = if (gate.isFeedContext) local.backfillingFeedId else null,
        feedBackfillCursors = if (gate.isFeedContext) local.feedBackfillCursors else emptyMap(),
        activeCollection = fallback.activeCollection,
        starredCollection = fallback.starredCollection,
        activeWantQueue = fallback.activeWantQueue,
        diaryEntries = fallback.diaryEntries,
        searchCatalogMatches = fallback.searchCatalogMatches,
        browseCatalogMatches = fallback.browseCatalogMatches,
        catalog = coreKey.catalog,
        entryById = coreKey.entryById,
        settings = rawSettings.redactedForUi(),
    )
}
