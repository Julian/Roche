package com.grayvines.roche.ui.shell

import com.grayvines.roche.data.DomainStreams
import com.grayvines.roche.data.RocheRepository
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.data.settings.redactedForUi
import com.grayvines.roche.data.sync.SyncProgressState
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

    fun currentRawSettings(): Settings = settingsRepository.latestSettings ?: Settings()

    fun currentRedactedSettings(): Settings = currentRawSettings().redactedForUi()
}

internal fun <T> Flow<T>.stateInDestination(
    env: DestinationUiEnv,
    snapshotNow: () -> T,
): StateFlow<T> =
    DestinationStateFlow(
        upstream = this.flowOn(env.computationDispatcher),
        scope = env.scope,
        stopTimeoutMillis = env.stopTimeoutMillis,
        snapshotNow = snapshotNow,
    )

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalForInheritanceCoroutinesApi::class)
private class DestinationStateFlow<T>(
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
                    if (command == SharingCommand.START) {
                        upstream.collect { next ->
                            synchronized(stateLock) {
                                writeGeneration++
                                state.value = next
                            }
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
        env.domainStreams.shellUnreadCount
            .map<Int, Int?> { it }
            .onStart { emit(env.domainStreams.latestShellUnreadCount) }
            .map { count -> (count == null) to (count ?: 0) }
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
            val latestCount = env.domainStreams.latestShellUnreadCount
            assembleShellUiState(
                header = (latestCount == null) to (latestCount ?: 0),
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
        selectedWantCollectionId = local.selectedWantCollectionId,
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
