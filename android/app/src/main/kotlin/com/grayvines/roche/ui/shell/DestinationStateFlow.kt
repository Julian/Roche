package com.grayvines.roche.ui.shell

import com.grayvines.roche.data.ArchiveRevisionStamp
import com.grayvines.roche.data.DomainStreams
import com.grayvines.roche.data.RocheRepository
import com.grayvines.roche.data.SLICE_KEY_SHELL
import com.grayvines.roche.data.ShellUnreadSnapshot
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.data.settings.redactedForUi
import com.grayvines.roche.data.sync.SyncProgressState
import com.grayvines.roche.media.OfflineDownloadProgress
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.HeadlineFont
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.InboxFormatFilter
import com.grayvines.roche.model.ThemeMode
import com.grayvines.roche.ui.boards.BoardReaderUiState
import com.grayvines.roche.ui.boards.BoardsFeatureState
import com.grayvines.roche.ui.inbox.InboxFeedsFeatureModel
import com.grayvines.roche.ui.ranking.RankSessionFeatureModel
import com.grayvines.roche.ui.reader.ReaderFeatureState
import com.grayvines.roche.ui.search.SearchFeatureState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingCommand
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch

internal const val SLICE_STOP_TIMEOUT_MS = 5_000L

internal class DestinationUiEnv(
    val scope: CoroutineScope,
    val repository: RocheRepository,
    val settingsRepository: SettingsRepository,
    val navBackStack: StateFlow<List<RocheNavKey>>,
    val transientState: StateFlow<TransientUiState>,
    val inboxFeedsFeature: InboxFeedsFeatureModel,
    val stopTimeoutMillis: Long = SLICE_STOP_TIMEOUT_MS,
    val computationDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    val domainStreams: DomainStreams
        get() = repository.domainStreams

    val settingsForUi: Flow<Settings> =
        settingsRepository.settings.onStart { emit(currentRawSettings()) }.distinctUntilChanged()

    val redactedSettingsForUi: Flow<Settings> =
        settingsForUi.map { it.redactedForUi() }.distinctUntilChanged()

    val optimisticFavoritesFlow: Flow<Map<String, Boolean>> =
        transientState.map { it.optimisticFavorites }.distinctUntilChanged()

    val optimisticArchivesFlow: Flow<Map<String, OptimisticEntryTriagePatch>> =
        transientState.map { it.optimisticArchives }.distinctUntilChanged()

    val effectiveShellUnreadCountFlow: StateFlow<Int?> =
        combine(
                domainStreams
                    .shellUnreadSnapshot { transientState.value.optimisticArchives.keys }
                    .map<ShellUnreadSnapshot, ShellUnreadSnapshot?> { it }
                    .onStart { emit(domainStreams.latestShellUnreadSnapshot) }
                    .distinctUntilChanged(),
                optimisticArchivesFlow,
            ) { snapshot, optimisticArchives ->
                computeEffectiveShellUnreadCount(snapshot, optimisticArchives) to
                    (snapshot?.archiveStamp ?: ArchiveRevisionStamp.ZERO)
            }
            .distinctUntilChanged()
            .stateInTrackedDestination(
                env = this,
                sliceKey = SLICE_KEY_SHELL,
                snapshotNow = {
                    computeEffectiveShellUnreadCount(
                        domainStreams.latestShellUnreadSnapshot,
                        transientState.value.optimisticArchives,
                    )
                },
                onCommitted = { stamp ->
                    domainStreams.recordArchiveSliceCommitted(SLICE_KEY_SHELL, stamp)
                },
            )

    fun currentRawSettings(): Settings = settingsRepository.latestSettings ?: Settings()

    fun currentRedactedSettings(): Settings = currentRawSettings().redactedForUi()
}

internal fun <T> Flow<T>.stateInDestination(
    env: DestinationUiEnv,
    snapshotNow: () -> T,
): StateFlow<T> =
    DestinationStateFlow(
        upstream = this.map { it to Unit }.flowOn(env.computationDispatcher),
        scope = env.scope,
        stopTimeoutMillis = env.stopTimeoutMillis,
        snapshotNow = snapshotNow,
    )

internal fun <T, S> Flow<Pair<T, S>>.stateInTrackedDestination(
    env: DestinationUiEnv,
    sliceKey: String,
    snapshotNow: () -> T,
    onCommitted: (S) -> Unit,
): StateFlow<T> =
    DestinationStateFlow(
        upstream = this.flowOn(env.computationDispatcher),
        scope = env.scope,
        stopTimeoutMillis = env.stopTimeoutMillis,
        snapshotNow = snapshotNow,
        onActiveChanged = { active ->
            env.domainStreams.onTrackedSliceActiveChanged(sliceKey, active)
        },
        onCommitted = onCommitted,
    )

internal fun filterOfflineDownloadProgress(
    progressByEntryId: Map<String, OfflineDownloadProgress>,
    isRelevant: (String) -> Boolean,
): Map<String, OfflineDownloadProgress> {
    if (progressByEntryId.isEmpty()) return emptyMap()
    val filtered = LinkedHashMap<String, OfflineDownloadProgress>()
    for ((entryId, progress) in progressByEntryId) {
        if (isRelevant(entryId)) {
            filtered[entryId] = progress
        }
    }
    return if (filtered.isEmpty()) emptyMap() else filtered
}

private val UNSET_COMMITTED_STAMP = Any()

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalForInheritanceCoroutinesApi::class)
private class DestinationStateFlow<T, S>(
    private val upstream: Flow<Pair<T, S>>,
    scope: CoroutineScope,
    stopTimeoutMillis: Long,
    private val snapshotNow: () -> T,
    private val onActiveChanged: ((Boolean) -> Unit)? = null,
    private val onCommitted: ((S) -> Unit)? = null,
) : StateFlow<T> {
    private val state = MutableStateFlow(snapshotNow())
    private val stateLock = Any()
    private var writeGeneration = 0L
    private var isUpstreamActive = false
    private var activeCollectorCount = 0

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            SharingStarted.WhileSubscribed(stopTimeoutMillis)
                .command(state.subscriptionCount)
                .collectLatest { command ->
                    if (command == SharingCommand.START) {
                        synchronized(stateLock) { isUpstreamActive = true }
                        onActiveChanged?.invoke(true)
                        var lastCommittedStamp: Any? = UNSET_COMMITTED_STAMP
                        try {
                            upstream.collect { (next, stamp) ->
                                state.value = next
                                synchronized(stateLock) { writeGeneration++ }
                                if (stamp != lastCommittedStamp) {
                                    lastCommittedStamp = stamp
                                    onCommitted?.invoke(stamp)
                                }
                            }
                        } finally {
                            synchronized(stateLock) { isUpstreamActive = false }
                            onActiveChanged?.invoke(false)
                        }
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
        synchronized(stateLock) { activeCollectorCount += 1 }
        try {
            state.collect(collector)
        } finally {
            synchronized(stateLock) { activeCollectorCount -= 1 }
        }
    }

    private fun refreshIfIdle(): T {
        val genBefore =
            synchronized(stateLock) {
                if (isUpstreamActive || activeCollectorCount > 0) {
                    return state.value
                }
                writeGeneration
            }
        val fresh = snapshotNow()
        return synchronized(stateLock) {
            if (!isUpstreamActive && activeCollectorCount == 0 && writeGeneration == genBefore) {
                writeGeneration++
                state.value = fresh
            }
            state.value
        }
    }
}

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

private data class ShellSettingsKey(
    val themeMode: ThemeMode,
    val headlineFont: HeadlineFont,
    val readerFontScale: Float,
    val bottomNavTabs: List<AppTab>,
)

private data class ShellTransientKey(
    val activeFilter: InboxFilter,
    val activeFormatFilter: InboxFormatFilter,
    val scopedFeedFilter: InboxFilter?,
    val scopedFeedFormatFilter: InboxFormatFilter?,
    val selectedCatalogCollectionId: String?,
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

private data class ShellRuntimeFlags(
    val isSyncActive: Boolean,
    val syncProgress: SyncProgressState,
    val hasActiveRankSession: Boolean,
)

internal fun buildNarrowShellStateFlow(
    env: DestinationUiEnv,
    rankSessionFeature: RankSessionFeatureModel,
): StateFlow<ShellUiState> {
    val unreadHeaderFlow =
        env.effectiveShellUnreadCountFlow
            .map { effective -> (effective == null) to (effective ?: 0) }
            .distinctUntilChanged()
    val flagsFlow =
        combine(
                env.inboxFeedsFeature.isSyncActive,
                env.inboxFeedsFeature.syncProgress,
                rankSessionFeature.session.map { it != null }.distinctUntilChanged(),
                ::ShellRuntimeFlags,
            )
            .distinctUntilChanged()
    return combine(
            unreadHeaderFlow,
            env.redactedSettingsForUi.map { it.toShellSettingsKey() }.distinctUntilChanged(),
            env.navBackStack.map { it.toShellNavKey() }.distinctUntilChanged(),
            env.transientState.map { it.toShellKey() }.distinctUntilChanged(),
            flagsFlow,
            ::assembleShellUiState,
        )
        .distinctUntilChanged()
        .stateInDestination(env) {
            val effectiveCount = env.effectiveShellUnreadCountFlow.value
            assembleShellUiState(
                header = (effectiveCount == null) to (effectiveCount ?: 0),
                settingsKey = env.currentRedactedSettings().toShellSettingsKey(),
                nav = env.navBackStack.value.toShellNavKey(),
                local = env.transientState.value.toShellKey(),
                flags =
                    ShellRuntimeFlags(
                        isSyncActive = env.inboxFeedsFeature.isSyncActive.value,
                        syncProgress = env.inboxFeedsFeature.syncProgress.value,
                        hasActiveRankSession = rankSessionFeature.session.value != null,
                    ),
            )
        }
}

private fun Settings.toShellSettingsKey(): ShellSettingsKey =
    ShellSettingsKey(themeMode, headlineFont, readerFontScale, bottomNavTabs)

private fun TransientUiState.toShellKey(): ShellTransientKey =
    ShellTransientKey(
        activeFilter = activeFilter,
        activeFormatFilter = activeFormatFilter,
        scopedFeedFilter = scopedFeedFilter,
        scopedFeedFormatFilter = scopedFeedFormatFilter,
        selectedCatalogCollectionId = selectedCatalogCollectionId,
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

private fun assembleShellUiState(
    header: Pair<Boolean, Int>,
    settingsKey: ShellSettingsKey,
    nav: ShellNavKey,
    local: ShellTransientKey,
    flags: ShellRuntimeFlags,
): ShellUiState =
    ShellUiState(
        activeTab = nav.activeTab,
        activeFilter =
            resolveEffectiveInboxFilter(
                activeFilter = local.activeFilter,
                scopedFeedFilter = local.scopedFeedFilter,
                selectedFeedId = nav.selectedFeedId,
            ),
        activeFormatFilter =
            resolveEffectiveInboxFormatFilter(
                activeFormatFilter = local.activeFormatFilter,
                scopedFeedFormatFilter = local.scopedFeedFormatFilter,
                selectedFeedId = nav.selectedFeedId,
            ),
        selectedTag = nav.selectedTag,
        selectedFeedId = nav.selectedFeedId,
        scopeOriginTab = nav.scopeOriginTab,
        selectedCatalogCollectionId = local.selectedCatalogCollectionId,
        activeSettingsSubpage = nav.activeSettingsSubpage,
        isInitialLoading = header.first,
        isSyncing = local.isSyncing || flags.isSyncActive || flags.syncProgress.isActive,
        syncProgress = flags.syncProgress,
        isPlayerFullscreenOpen = nav.isPlayerFullscreenOpen,
        activeModal = local.activeModal,
        hasActiveRankSession = flags.hasActiveRankSession,
        undoEvent = local.undoEvent,
        statusBanner = local.statusBanner,
        messageSequence = local.messageSequence,
        themeMode = settingsKey.themeMode,
        headlineFont = settingsKey.headlineFont,
        readerFontScale = settingsKey.readerFontScale,
        bottomNavTabs = settingsKey.bottomNavTabs,
        inboxUnreadCount = header.second,
    )
