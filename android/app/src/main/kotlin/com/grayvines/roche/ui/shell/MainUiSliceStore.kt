package com.grayvines.roche.ui.shell

import com.grayvines.roche.data.RepositorySnapshot
import com.grayvines.roche.data.WorkspaceSearchResult
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.settings.redactedForUi
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.InboxFormatFilter
import com.grayvines.roche.ui.boards.BoardsFeatureModel
import com.grayvines.roche.ui.catalog.CatalogCollectionFeatureModel
import com.grayvines.roche.ui.catalog.CatalogDetailFeatureModel
import com.grayvines.roche.ui.catalog.CatalogProjections
import com.grayvines.roche.ui.catalog.CollectionDrawLauncherFeatureModel
import com.grayvines.roche.ui.catalog.buildCatalogProjections
import com.grayvines.roche.ui.diary.DiaryFeatureModel
import com.grayvines.roche.ui.home.computeInProgressItems
import com.grayvines.roche.ui.inbox.EntryProjections
import com.grayvines.roche.ui.inbox.FeedProjections
import com.grayvines.roche.ui.inbox.InboxFeedsDerivedState
import com.grayvines.roche.ui.inbox.InboxFeedsFeatureModel
import com.grayvines.roche.ui.inbox.InboxScopeBuckets
import com.grayvines.roche.ui.inbox.SyncAndOfflineMeta
import com.grayvines.roche.ui.inbox.buildEntryProjections
import com.grayvines.roche.ui.inbox.buildFeedProjections
import com.grayvines.roche.ui.inbox.buildInboxScopeBuckets
import com.grayvines.roche.ui.ranking.RankSessionFeatureModel
import com.grayvines.roche.ui.reader.ReaderFeatureModel
import com.grayvines.roche.ui.search.SearchFeatureModel
import com.grayvines.roche.ui.search.SearchProjection
import com.grayvines.roche.ui.search.buildSearchProjection
import com.grayvines.roche.ui.settings.SettingsFeatureModel
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

internal const val SLICE_STOP_TIMEOUT_MS = 5_000L

internal data class MainUiSliceDeps(
    val scope: CoroutineScope,
    val sharedSnapshotFlow: SharedFlow<RepositorySnapshot>,
    val latestSnapshot: () -> RepositorySnapshot?,
    val latestSettings: () -> Settings?,
    val settingsFeature: SettingsFeatureModel,
    val navBackStack: StateFlow<List<RocheNavKey>>,
    val transientState: StateFlow<TransientUiState>,
    val inboxFeedsFeature: InboxFeedsFeatureModel,
    val readerFeature: ReaderFeatureModel,
    val searchFeature: SearchFeatureModel,
    val boardsFeature: BoardsFeatureModel,
    val rankSessionFeature: RankSessionFeatureModel,
    val drawLauncherFeature: CollectionDrawLauncherFeatureModel,
    val diaryFeature: DiaryFeatureModel,
    val catalogCollectionFeature: CatalogCollectionFeatureModel,
    val catalogDetailFeature: CatalogDetailFeatureModel,
    val stopTimeoutMillis: Long = SLICE_STOP_TIMEOUT_MS,
)

internal data class CoreEntriesDerived(
    val snapshot: RepositorySnapshot,
    val optimisticFavorites: Map<String, Boolean>,
    val activeFilter: InboxFilter,
    val activeFormatFilter: InboxFormatFilter,
    val queueItemIds: List<String>,
    val entryProjections: EntryProjections,
    val scopeBuckets: InboxScopeBuckets,
    val queueEntries: List<InboxEntry>,
    val feedProjections: FeedProjections,
    val catalogProjections: CatalogProjections,
    val inProgressItems: List<InProgressItem>,
)

internal data class CoreEntriesInput(
    val snapshot: RepositorySnapshot,
    val optimisticFavorites: Map<String, Boolean>,
    val activeFilter: InboxFilter,
    val activeFormatFilter: InboxFormatFilter,
    val queueItemIds: List<String>,
)

internal data class RootUiStateInput(
    val snapshot: RepositorySnapshot,
    val settings: Settings,
    val local: TransientUiState,
    val navBackStack: List<RocheNavKey>,
    val features: FeatureUiSlices,
    val syncMeta: SyncAndOfflineMeta,
    val resolvingMusicEntryId: String?,
    val onDemandCatalog: OnDemandCatalogUiState,
)

internal data class DerivedUiStateSlice(
    val core: CoreEntriesDerived,
    val normalizedQuery: String,
    val deepSearchQuery: String,
    val workspaceSearch: WorkspaceSearchResult,
    val searchProjection: SearchProjection,
    val uiState: MainUiState,
)

internal class MainUiSliceStore(private val deps: MainUiSliceDeps) {
    private val redactedSettingsFlow: Flow<Settings> =
        deps.settingsFeature.settingsForUi.map { it.redactedForUi() }.distinctUntilChanged()

    private val coreEntriesFlow: SharedFlow<CoreEntriesDerived> =
        combine(
                deps.sharedSnapshotFlow,
                deps.transientState
                    .map { Triple(it.optimisticFavorites, it.activeFilter, it.activeFormatFilter) }
                    .distinctUntilChanged(),
                deps.settingsFeature.settingsForUi.map { it.queueItemIds }.distinctUntilChanged(),
            ) { snapshot, _, queueItemIds ->
                val local = deps.transientState.value
                CoreEntriesInput(
                    snapshot = snapshot,
                    optimisticFavorites = local.optimisticFavorites,
                    activeFilter = local.activeFilter,
                    activeFormatFilter = local.activeFormatFilter,
                    queueItemIds = queueItemIds,
                )
            }
            .scan<CoreEntriesInput, CoreEntriesDerived?>(null, ::reduceCoreEntries)
            .filterNotNull()
            .shareIn(
                scope = deps.scope,
                started = SharingStarted.WhileSubscribed(stopTimeoutMillis = 0L),
                replay = 1,
            )

    private val inMemoryUiTriggers: Flow<Unit> =
        mergeStateTriggers(
            deps.navBackStack,
            deps.transientState,
            deps.readerFeature.state,
            deps.searchFeature.state,
            deps.boardsFeature.state,
            deps.rankSessionFeature.session,
            deps.inboxFeedsFeature.offlineSizes,
            deps.inboxFeedsFeature.syncStatus,
            deps.inboxFeedsFeature.isManualRefreshing,
            deps.inboxFeedsFeature.isSyncActive,
            deps.inboxFeedsFeature.inFlightOfflineEntryIds,
            deps.drawLauncherFeature.resolvingMusicEntryId,
            deps.diaryFeature.diaryState,
            deps.diaryFeature.detailLogsState,
            deps.catalogCollectionFeature.activeCollectionState,
            deps.catalogCollectionFeature.starredCollectionState,
            deps.catalogCollectionFeature.activeWantQueueState,
            deps.catalogCollectionFeature.catalogBrowseState,
            deps.catalogDetailFeature.loadedState,
            deps.catalogDetailFeature.editingEntryState,
            deps.catalogDetailFeature.contextMembershipState,
        )

    val shellState: StateFlow<ShellUiState> = buildShellStateFlow(deps, redactedSettingsFlow)
    val homeState: StateFlow<HomeUiState> =
        buildHomeStateFlow(deps, coreEntriesFlow, redactedSettingsFlow)
    val inboxState: StateFlow<InboxUiState> =
        buildInboxStateFlow(deps, coreEntriesFlow, redactedSettingsFlow)
    val boardsState: StateFlow<BoardsUiState> = buildBoardsStateFlow(deps, redactedSettingsFlow)
    val listsState: StateFlow<ListsUiState> =
        buildListsStateFlow(deps, coreEntriesFlow, redactedSettingsFlow)
    val diaryState: StateFlow<DiaryScreenUiState> =
        buildDiaryStateFlow(deps, coreEntriesFlow, redactedSettingsFlow)
    val queueState: StateFlow<QueueUiState> =
        buildQueueStateFlow(deps, coreEntriesFlow, redactedSettingsFlow)
    val starredState: StateFlow<StarredUiState> =
        buildStarredStateFlow(deps, coreEntriesFlow, redactedSettingsFlow)
    val feedsState: StateFlow<FeedsUiState> =
        buildFeedsStateFlow(deps, coreEntriesFlow, redactedSettingsFlow)
    val offlineState: StateFlow<OfflineUiState> =
        buildOfflineStateFlow(deps, coreEntriesFlow, redactedSettingsFlow)
    val readerState: StateFlow<ReaderUiState> =
        buildReaderStateFlow(deps, coreEntriesFlow, redactedSettingsFlow)
    val searchState: StateFlow<SearchUiState> =
        buildSearchStateFlow(deps, coreEntriesFlow, redactedSettingsFlow)
    val settingsState: StateFlow<SettingsUiState> = buildSettingsStateFlow(deps)
    val modalState: StateFlow<ModalUiState> = buildModalStateFlow(deps, coreEntriesFlow)

    val uiState: StateFlow<MainUiState> =
        combine(
                deps.sharedSnapshotFlow,
                deps.settingsFeature.settingsForUi,
                inMemoryUiTriggers,
            ) { snapshot, settings, _ ->
                // Sample live in-memory StateFlows rather than combine()'s channel-buffered copies
                // so a background Room/DataStore emission cannot pair with a superseded transient
                // state (for example, an UndoLastArchive restore arriving before transientState's
                // undoEvent = null event drains from combine's internal channel).
                buildRootUiStateInput(deps, snapshot, settings)
            }
            .scan<RootUiStateInput, DerivedUiStateSlice?>(null, ::reduceDerivedUiStateSlice)
            .filterNotNull()
            .map { it.uiState }
            .stateIn(
                scope = deps.scope,
                started = SharingStarted.WhileSubscribed(deps.stopTimeoutMillis),
                initialValue =
                    buildInitialMainUiState(
                        local = deps.transientState.value,
                        navBackStack = deps.navBackStack.value,
                        features = currentFeatureSlices(deps),
                        cachedSettings = deps.latestSettings(),
                        cachedSnapshot = deps.latestSnapshot(),
                        syncStatus = deps.inboxFeedsFeature.syncStatus.value,
                    ),
            )
}

internal fun mergeStateTriggers(vararg flows: Flow<*>): Flow<Unit> {
    if (flows.isEmpty()) return flowOf(Unit)
    return channelFlow {
        val pendingInitial = AtomicInteger(flows.size)
        for (flow in flows) {
            launch {
                var sawInitial = false
                flow.collect {
                    if (!sawInitial) {
                        sawInitial = true
                        if (pendingInitial.decrementAndGet() == 0) {
                            send(Unit)
                        }
                    } else if (pendingInitial.get() == 0) {
                        send(Unit)
                    }
                }
            }
        }
    }
        .conflate()
}

internal fun reduceCoreEntries(
    prev: CoreEntriesDerived?,
    input: CoreEntriesInput,
): CoreEntriesDerived {
    val entriesChanged = hasCoreEntriesChanged(prev, input)
    val entryProj = resolveCoreEntryProjections(prev, input, entriesChanged)
    val buckets = resolveCoreScopeBuckets(prev, input, entryProj.entries, entriesChanged)
    val queue = resolveCoreQueueEntries(prev, input, entryProj.entries, entriesChanged)
    val feedProj =
        if (prev == null || input.snapshot.feeds !== prev.snapshot.feeds) {
            buildFeedProjections(input.snapshot.feeds)
        } else {
            prev.feedProjections
        }
    val (catalogProj, inProgress) =
        resolveCoreCatalogInProgress(prev, input, entryProj.entries, entriesChanged)
    return CoreEntriesDerived(
        snapshot = input.snapshot,
        optimisticFavorites = input.optimisticFavorites,
        activeFilter = input.activeFilter,
        activeFormatFilter = input.activeFormatFilter,
        queueItemIds = input.queueItemIds,
        entryProjections = entryProj,
        scopeBuckets = buckets,
        queueEntries = queue,
        feedProjections = feedProj,
        catalogProjections = catalogProj,
        inProgressItems = inProgress,
    )
}

private fun hasCoreEntriesChanged(prev: CoreEntriesDerived?, input: CoreEntriesInput): Boolean =
    prev == null ||
        input.snapshot.entries !== prev.snapshot.entries ||
        input.optimisticFavorites != prev.optimisticFavorites

private fun resolveCoreEntryProjections(
    prev: CoreEntriesDerived?,
    input: CoreEntriesInput,
    entriesChanged: Boolean,
): EntryProjections =
    if (entriesChanged || prev == null) {
        buildEntryProjections(
            applyOptimisticFavorites(input.snapshot.entries, input.optimisticFavorites)
        )
    } else {
        prev.entryProjections
    }

private fun resolveCoreScopeBuckets(
    prev: CoreEntriesDerived?,
    input: CoreEntriesInput,
    entries: List<InboxEntry>,
    entriesChanged: Boolean,
): InboxScopeBuckets {
    val filterChanged =
        prev == null ||
            input.activeFilter != prev.activeFilter ||
            input.activeFormatFilter != prev.activeFormatFilter
    return if (entriesChanged || filterChanged) {
        buildInboxScopeBuckets(entries, input.activeFilter, input.activeFormatFilter)
    } else {
        prev.scopeBuckets
    }
}

private fun resolveCoreQueueEntries(
    prev: CoreEntriesDerived?,
    input: CoreEntriesInput,
    entries: List<InboxEntry>,
    entriesChanged: Boolean,
): List<InboxEntry> =
    if (entriesChanged || prev == null || input.queueItemIds != prev.queueItemIds) {
        computeQueueEntries(entries, input.queueItemIds)
    } else {
        prev.queueEntries
    }

private fun resolveCoreCatalogInProgress(
    prev: CoreEntriesDerived?,
    input: CoreEntriesInput,
    entries: List<InboxEntry>,
    entriesChanged: Boolean,
): Pair<CatalogProjections, List<InProgressItem>> {
    val catalogChanged = prev == null || input.snapshot.catalog !== prev.snapshot.catalog
    val catalogProj =
        if (catalogChanged) {
            buildCatalogProjections(input.snapshot.catalog)
        } else {
            prev.catalogProjections
        }
    val inProgress =
        if (entriesChanged || catalogChanged) {
            computeInProgressItems(entries, catalogProj.catalog.activeStartedEntries)
        } else {
            prev.inProgressItems
        }
    return catalogProj to inProgress
}

internal fun currentFeatureSlices(deps: MainUiSliceDeps): FeatureUiSlices =
    FeatureUiSlices(
        reader = deps.readerFeature.state.value,
        search = deps.searchFeature.state.value,
        boards = deps.boardsFeature.state.value,
        rankSession = deps.rankSessionFeature.session.value,
    )

internal fun buildRootUiStateInput(
    deps: MainUiSliceDeps,
    snapshot: RepositorySnapshot,
    settings: Settings,
): RootUiStateInput {
    val loadedDetail = deps.catalogDetailFeature.loadedState.value
    return RootUiStateInput(
        snapshot = snapshot,
        settings = settings,
        local = deps.transientState.value,
        navBackStack = deps.navBackStack.value,
        features = currentFeatureSlices(deps),
        syncMeta = deps.inboxFeedsFeature.currentSyncAndOfflineMeta(),
        resolvingMusicEntryId = deps.drawLauncherFeature.resolvingMusicEntryId.value,
        onDemandCatalog =
            OnDemandCatalogUiState(
                diary = deps.diaryFeature.diaryState.value,
                catalogDetailLogs = deps.diaryFeature.detailLogsState.value,
                activeCollection = deps.catalogCollectionFeature.activeCollectionState.value,
                starredCollection = deps.catalogCollectionFeature.starredCollectionState.value,
                activeWantQueue = deps.catalogCollectionFeature.activeWantQueueState.value,
                catalogDetail = loadedDetail.detail,
                catalogDetailParsedMetadata = loadedDetail.parsedMetadata,
                catalogEntryContextMembership =
                    deps.catalogDetailFeature.contextMembershipState.value,
                editingCatalogEntry = deps.catalogDetailFeature.editingEntryState.value,
                catalogBrowseSearch = deps.catalogCollectionFeature.catalogBrowseState.value,
            ),
    )
}

internal fun reduceDerivedUiStateSlice(
    prev: DerivedUiStateSlice?,
    input: RootUiStateInput,
): DerivedUiStateSlice {
    val core =
        reduceCoreEntries(
            prev = prev?.core,
            input =
                CoreEntriesInput(
                    snapshot = input.snapshot,
                    optimisticFavorites = input.local.optimisticFavorites,
                    activeFilter = input.local.activeFilter,
                    activeFormatFilter = input.local.activeFormatFilter,
                    queueItemIds = input.settings.queueItemIds,
                ),
        )
    val entriesChanged = prev == null || core.entryProjections !== prev.core.entryProjections
    val normQuery = input.features.search.searchQuery.trim().lowercase()
    val searchProj =
        resolveSearchSlice(prev, input, core.entryProjections.entries, normQuery, entriesChanged)
    val inboxDerived =
        InboxFeedsDerivedState(
            entryProjections = core.entryProjections,
            scopeBuckets = core.scopeBuckets,
            queueEntries = core.queueEntries,
            feedProjections = core.feedProjections,
            offlineSizes = input.syncMeta.offlineSizes,
            syncStatus = input.syncMeta.syncStatus,
            isManualRefreshing = input.syncMeta.isManualRefreshing,
            isSyncActive = input.syncMeta.isSyncActive,
            inFlightOfflineEntryIds = input.syncMeta.inFlightOfflineEntryIds,
        )
    val uiState =
        assembleMainUiState(
            snapshot = input.snapshot,
            inboxDerived = inboxDerived,
            catalogProjections = core.catalogProjections,
            searchProjection = searchProj,
            settings = input.settings,
            local = input.local,
            navBackStack = input.navBackStack,
            features = input.features,
            resolvingMusicEntryId = input.resolvingMusicEntryId,
            onDemandCatalog = input.onDemandCatalog,
            inProgressItems = core.inProgressItems,
        )
    return DerivedUiStateSlice(
        core = core,
        normalizedQuery = normQuery,
        deepSearchQuery = input.features.search.deepSearchQuery,
        workspaceSearch = input.features.search.workspaceSearch,
        searchProjection = searchProj,
        uiState = uiState,
    )
}

internal fun resolveSearchSlice(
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
