package com.grayvines.roche.ui.shell

import com.grayvines.roche.data.RepositorySnapshot
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.data.settings.redactedForUi
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.InboxFormatFilter
import com.grayvines.roche.ui.boards.BoardsFeatureModel
import com.grayvines.roche.ui.boards.BoardsUiState
import com.grayvines.roche.ui.catalog.CatalogCollectionFeatureModel
import com.grayvines.roche.ui.catalog.CatalogDetailFeatureModel
import com.grayvines.roche.ui.catalog.CatalogProjections
import com.grayvines.roche.ui.catalog.CollectionDrawLauncherFeatureModel
import com.grayvines.roche.ui.catalog.buildCatalogProjections
import com.grayvines.roche.ui.diary.DiaryFeatureModel
import com.grayvines.roche.ui.home.computeInProgressItems
import com.grayvines.roche.ui.inbox.EntryProjections
import com.grayvines.roche.ui.inbox.FeedProjections
import com.grayvines.roche.ui.inbox.InboxFeedsFeatureModel
import com.grayvines.roche.ui.inbox.InboxScopeBuckets
import com.grayvines.roche.ui.inbox.buildEntryProjections
import com.grayvines.roche.ui.inbox.buildFeedProjections
import com.grayvines.roche.ui.inbox.buildInboxScopeBuckets
import com.grayvines.roche.ui.ranking.RankSessionFeatureModel
import com.grayvines.roche.ui.reader.ReaderFeatureModel
import com.grayvines.roche.ui.reader.ReaderUiState
import com.grayvines.roche.ui.search.SearchFeatureModel
import com.grayvines.roche.ui.search.SearchUiState
import com.grayvines.roche.ui.settings.SettingsUiState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingCommand
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.launch

internal const val SLICE_STOP_TIMEOUT_MS = 5_000L

internal data class MainUiSliceDeps(
    val scope: CoroutineScope,
    val sharedSnapshotFlow: SharedFlow<RepositorySnapshot>,
    val latestSnapshot: () -> RepositorySnapshot?,
    val settingsRepository: SettingsRepository,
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
    val computationDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    val settingsForUi: Flow<Settings> =
        settingsRepository.settings.onStart { emit(currentRawSettings()) }.distinctUntilChanged()

    val redactedSettingsForUi: Flow<Settings> =
        settingsForUi.map { it.redactedForUi() }.distinctUntilChanged()

    val liveSnapshotForUi: Flow<RepositorySnapshot?> =
        sharedSnapshotFlow
            .map<RepositorySnapshot, RepositorySnapshot?> { it }
            .onStart { emit(currentLiveSnapshot()) }
            .distinctUntilChanged()

    fun currentRawSettings(): Settings = settingsRepository.latestSettings ?: Settings()

    fun currentRedactedSettings(): Settings = currentRawSettings().redactedForUi()

    fun currentLiveSnapshot(): RepositorySnapshot? =
        latestSnapshot() ?: sharedSnapshotFlow.replayCache.lastOrNull()
}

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

internal data class CoreEntriesEnvelope(
    val core: CoreEntriesDerived?,
    val activeFilter: InboxFilter,
    val activeFormatFilter: InboxFormatFilter,
)

internal data class CoreEntriesInput(
    val snapshot: RepositorySnapshot,
    val optimisticFavorites: Map<String, Boolean>,
    val activeFilter: InboxFilter,
    val activeFormatFilter: InboxFormatFilter,
    val queueItemIds: List<String>,
)

internal class CoreEntriesSource(
    val flow: SharedFlow<CoreEntriesEnvelope>,
    val current: () -> CoreEntriesEnvelope,
)

internal class MainUiSliceStore(private val deps: MainUiSliceDeps) {
    private val coreLock = Any()

    @Volatile private var latestCore: CoreEntriesDerived? = computeInitialCore()

    private val coreEntriesFlow: SharedFlow<CoreEntriesEnvelope> =
        combine(
                deps.liveSnapshotForUi,
                deps.transientState
                    .map { Triple(it.optimisticFavorites, it.activeFilter, it.activeFormatFilter) }
                    .distinctUntilChanged(),
            ) { snapshot, (optimisticFavorites, activeFilter, activeFormatFilter) ->
                val core = snapshot?.let { snap ->
                    updateCoreEntries(
                        CoreEntriesInput(
                            snapshot = snap,
                            optimisticFavorites = optimisticFavorites,
                            activeFilter = activeFilter,
                            activeFormatFilter = activeFormatFilter,
                            queueItemIds = snap.audioQueueEntryIds,
                        )
                    )
                }
                CoreEntriesEnvelope(
                    core = core,
                    activeFilter = activeFilter,
                    activeFormatFilter = activeFormatFilter,
                )
            }
            .distinctUntilChanged()
            .flowOn(deps.computationDispatcher)
            .shareIn(
                scope = deps.scope,
                started =
                    SharingStarted.WhileSubscribed(
                        stopTimeoutMillis = deps.stopTimeoutMillis,
                        replayExpirationMillis = 0L,
                    ),
                replay = 1,
            )

    private val coreEntries =
        CoreEntriesSource(flow = coreEntriesFlow, current = ::currentCoreEnvelope)

    val shellState: StateFlow<ShellUiState> = buildShellStateFlow(deps)
    val homeState: StateFlow<HomeUiState> = buildHomeStateFlow(deps, coreEntries)
    val inboxState: StateFlow<InboxUiState> = buildInboxStateFlow(deps, coreEntries)
    val boardsState: StateFlow<BoardsUiState> = buildBoardsStateFlow(deps)
    val listsState: StateFlow<ListsUiState> = buildListsStateFlow(deps, coreEntries)
    val diaryState: StateFlow<DiaryScreenUiState> = buildDiaryStateFlow(deps, coreEntries)
    val queueState: StateFlow<QueueUiState> = buildQueueStateFlow(deps, coreEntries)
    val starredState: StateFlow<StarredUiState> = buildStarredStateFlow(deps, coreEntries)
    val feedsState: StateFlow<FeedsUiState> = buildFeedsStateFlow(deps, coreEntries)
    val offlineState: StateFlow<OfflineUiState> = buildOfflineStateFlow(deps, coreEntries)
    val readerState: StateFlow<ReaderUiState> = buildReaderStateFlow(deps, coreEntries)
    val searchState: StateFlow<SearchUiState> = buildSearchStateFlow(deps, coreEntries)
    val settingsState: StateFlow<SettingsUiState> = buildSettingsStateFlow(deps)
    val modalState: StateFlow<ModalUiState> = buildModalStateFlow(deps, coreEntries)

    private fun computeInitialCore(): CoreEntriesDerived? {
        val snapshot = deps.currentLiveSnapshot() ?: return null
        return reduceCoreEntries(prev = null, input = buildCoreEntriesInput(snapshot))
    }

    private fun buildCoreEntriesInput(snapshot: RepositorySnapshot): CoreEntriesInput {
        val local = deps.transientState.value
        return CoreEntriesInput(
            snapshot = snapshot,
            optimisticFavorites = local.optimisticFavorites,
            activeFilter = local.activeFilter,
            activeFormatFilter = local.activeFormatFilter,
            queueItemIds = snapshot.audioQueueEntryIds,
        )
    }

    private fun updateCoreEntries(input: CoreEntriesInput): CoreEntriesDerived =
        synchronized(coreLock) {
            val prev = latestCore
            val next =
                if (prev != null && prev.matchesInput(input)) {
                    prev
                } else {
                    reduceCoreEntries(prev = prev, input = input)
                }
            latestCore = next
            next
        }

    internal fun currentCoreEnvelope(): CoreEntriesEnvelope {
        val local = deps.transientState.value
        val core =
            synchronized(coreLock) {
                val cached = coreEntriesFlow.replayCache.lastOrNull()?.core ?: latestCore
                val snapshot = deps.currentLiveSnapshot() ?: cached?.snapshot
                snapshot?.let { liveSnapshot ->
                    val input =
                        CoreEntriesInput(
                            snapshot = liveSnapshot,
                            optimisticFavorites = local.optimisticFavorites,
                            activeFilter = local.activeFilter,
                            activeFormatFilter = local.activeFormatFilter,
                            queueItemIds = liveSnapshot.audioQueueEntryIds,
                        )
                    if (cached != null && cached.matchesInput(input)) {
                        cached
                    } else {
                        reduceCoreEntries(prev = cached, input = input).also { latestCore = it }
                    }
                }
            }
        return CoreEntriesEnvelope(
            core = core,
            activeFilter = local.activeFilter,
            activeFormatFilter = local.activeFormatFilter,
        )
    }
}

internal fun CoreEntriesDerived.matchesInput(input: CoreEntriesInput): Boolean =
    snapshot === input.snapshot &&
        optimisticFavorites == input.optimisticFavorites &&
        activeFilter == input.activeFilter &&
        activeFormatFilter == input.activeFormatFilter &&
        queueItemIds == input.queueItemIds

internal fun <T> Flow<T>.stateInRefreshingSlice(
    scope: CoroutineScope,
    stopTimeoutMillis: Long,
    computationDispatcher: CoroutineDispatcher = Dispatchers.Default,
    snapshotNow: () -> T,
): StateFlow<T> =
    RefreshingSliceStateFlow(
        upstream = this.flowOn(computationDispatcher),
        scope = scope,
        stopTimeoutMillis = stopTimeoutMillis,
        snapshotNow = snapshotNow,
    )

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalForInheritanceCoroutinesApi::class)
private class RefreshingSliceStateFlow<T>(
    private val upstream: Flow<T>,
    scope: CoroutineScope,
    stopTimeoutMillis: Long,
    private val snapshotNow: () -> T,
) : StateFlow<T> {
    private val state = MutableStateFlow(snapshotNow())
    private val stateLock = Any()
    private var writeGeneration = 0L

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            SharingStarted.WhileSubscribed(stopTimeoutMillis)
                .command(state.subscriptionCount)
                .collectLatest { command ->
                    when (command) {
                        SharingCommand.START -> {
                            upstream.collect { next ->
                                synchronized(stateLock) {
                                    writeGeneration++
                                    state.value = next
                                }
                            }
                        }
                        SharingCommand.STOP,
                        SharingCommand.STOP_AND_RESET_REPLAY_CACHE -> {}
                    }
                }
        }
    }

    override val replayCache: List<T>
        get() = listOf(value)

    override val value: T
        get() = refreshIfIdle()

    override suspend fun collect(collector: FlowCollector<T>): Nothing {
        refreshIfIdle()
        state.collect(collector)
    }

    private fun refreshIfIdle(): T {
        if (state.subscriptionCount.value > 0) return state.value
        val genBefore = synchronized(stateLock) { writeGeneration }
        val fresh = snapshotNow()
        return synchronized(stateLock) {
            if (state.subscriptionCount.value == 0 && writeGeneration == genBefore) {
                writeGeneration++
                state.value = fresh
            }
            state.value
        }
    }
}

internal fun reduceCoreEntries(
    prev: CoreEntriesDerived?,
    input: CoreEntriesInput,
): CoreEntriesDerived {
    val entriesChanged = hasCoreEntriesChanged(prev, input)
    val entryProj = resolveCoreEntryProjections(prev, input, entriesChanged)
    val buckets = resolveCoreScopeBuckets(prev, input, entryProj.entries, entriesChanged)
    val queue = resolveCoreQueueEntries(prev, input, entryProj.entryById, entriesChanged)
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
    entryById: Map<String, InboxEntry>,
    entriesChanged: Boolean,
): List<InboxEntry> =
    if (entriesChanged || prev == null || input.queueItemIds != prev.queueItemIds) {
        computeQueueEntriesById(entryById, input.queueItemIds)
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
