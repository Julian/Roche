package com.grayvines.roche.ui.shell

import androidx.compose.runtime.Stable
import com.grayvines.roche.core.ResolvedFoundInLink
import com.grayvines.roche.data.InboxBatchDismissSummary
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardSummary
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogSearchEntryMatch
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.catalog.CollectionGeneratorState
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.data.feeds.YoutubeBackfillCursor
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.sync.SyncProgressState
import com.grayvines.roche.media.OfflineDownloadProgress
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedLinksOverviewState
import com.grayvines.roche.model.HeadlineFont
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.InboxFormatFilter
import com.grayvines.roche.model.LinkCandidate
import com.grayvines.roche.model.TagItem
import com.grayvines.roche.model.ThemeMode
import com.grayvines.roche.playback.findNextQueuedAudioEntry
import com.grayvines.roche.ui.boards.BoardPaginationState
import com.grayvines.roche.ui.boards.BoardsUiState
import com.grayvines.roche.ui.catalog.CatalogCollectionUiState
import com.grayvines.roche.ui.catalog.CatalogDetailUiState
import com.grayvines.roche.ui.catalog.CatalogEntryContextMembership
import com.grayvines.roche.ui.diary.DiaryUiState
import com.grayvines.roche.ui.feeds.FeedsFilterState
import com.grayvines.roche.ui.home.computeInProgressItems
import com.grayvines.roche.ui.inbox.buildInboxScopeBuckets
import com.grayvines.roche.ui.ranking.ActiveRankSessionUiState
import com.grayvines.roche.ui.reader.ReaderUiState
import com.grayvines.roche.ui.search.SearchUiState
import com.grayvines.roche.ui.settings.SettingsUiState
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class ShellUiState(
    val activeTab: AppTab = AppTab.HOME,
    val activeFilter: InboxFilter = InboxFilter.UNREAD,
    val activeFormatFilter: InboxFormatFilter = InboxFormatFilter.ALL,
    val selectedTag: String? = null,
    val selectedFeedId: String? = null,
    val scopeOriginTab: AppTab? = null,
    val selectedCatalogCollectionId: String? = null,
    val activeSettingsSubpage: SettingsNavKey? = null,
    val isInitialLoading: Boolean = true,
    val isSyncing: Boolean = false,
    val syncProgress: SyncProgressState = SyncProgressState.Idle,
    val isPlayerFullscreenOpen: Boolean = false,
    val activeModal: ActiveModalSheet? = null,
    val hasActiveRankSession: Boolean = false,
    val undoEvent: UndoActionEvent? = null,
    val statusBanner: String? = null,
    val messageSequence: Long = 0L,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val headlineFont: HeadlineFont = HeadlineFont.SERIF,
    val readerFontScale: Float = Settings.DEFAULT_READER_FONT_SCALE,
    val bottomNavTabs: List<AppTab> = AppTab.defaultSideTabs,
    val inboxUnreadCount: Int = 0,
) {
    val hasOpenModalSheet: Boolean
        get() = activeModal != null || hasActiveRankSession
}

data class HomeUiState(
    val isInitialLoading: Boolean = true,
    val allEntries: List<InboxEntry> = emptyList(),
    val entryById: Map<String, InboxEntry> = allEntries.associateBy { it.id },
    val readableEntryIds: Set<String> = entryById.keys,
    val subscribedFeedIds: Set<String> = emptySet(),
    val catalog: CatalogSnapshot = CatalogSnapshot(),
    val inProgressItems: List<InProgressItem> =
        computeInProgressItems(allEntries, catalog.activeStartedEntries),
    val offlineEntryCount: Int = allEntries.count { it.isCachedOffline },
    val inboxUnreadCount: Int? = null,
    val resolvingMusicEntryId: String? = null,
    val isManualRefreshing: Boolean = false,
    val settings: Settings = Settings(),
) {
    val activeCollectionDraws: List<CollectionGeneratorState>
        get() =
            if (settings.showCollectionDrawsOnHome) {
                catalog.generators.filter { it.enabled }
            } else {
                emptyList()
            }
}

data class InboxUiState(
    val isInitialLoading: Boolean = true,
    val activeFilter: InboxFilter = InboxFilter.UNREAD,
    val activeFormatFilter: InboxFormatFilter = InboxFormatFilter.ALL,
    val selectedTag: String? = null,
    val selectedFeedId: String? = null,
    val scopeOriginTab: AppTab? = null,
    val allEntries: List<InboxEntry> = emptyList(),
    val visibleEntries: List<InboxEntry> = emptyList(),
    val unscopedInboxEntries: List<InboxEntry> =
        if (selectedFeedId == null && selectedTag == null) visibleEntries else emptyList(),
    val entriesByFeedId: Map<String, List<InboxEntry>> = emptyMap(),
    val entriesByTag: Map<String, List<InboxEntry>> = emptyMap(),
    val hasPrecomputedBuckets: Boolean = false,
    val entryById: Map<String, InboxEntry> = allEntries.associateBy { it.id },
    val feeds: List<FeedItem> = emptyList(),
    val tags: List<TagItem> = emptyList(),
    val audioQueueEntryIds: List<String> = emptyList(),
    val isManualRefreshing: Boolean = false,
    val isSyncing: Boolean = false,
    val inFlightOfflineEntryIds: Set<String> = emptySet(),
    val offlineDownloadProgressByEntryId: Map<String, OfflineDownloadProgress> = emptyMap(),
    val refreshingFeedIds: Set<String> = emptySet(),
    val backfillingFeedId: String? = null,
    val feedBackfillCursors: Map<String, YoutubeBackfillCursor> = emptyMap(),
    val hasMore: Boolean = false,
    val isLoadingMore: Boolean = false,
    val hasAnyEntriesInScope: Boolean? = null,
    val batchDismissSummary: InboxBatchDismissSummary? = null,
    val isBatchDismissSummaryPending: Boolean = false,
    val unscopedBatchDismissSummary: InboxBatchDismissSummary? = null,
    val batchDismissSummaryByTag: Map<String, InboxBatchDismissSummary> = emptyMap(),
    val inboxUnreadCount: Int? = null,
    val settings: Settings = Settings(),
)

data class ListsUiState(
    val isInitialLoading: Boolean = true,
    val catalog: CatalogSnapshot = CatalogSnapshot(),
    val selectedCatalogCollectionId: String? = null,
    val activeCollection: CatalogCollectionUiState = CatalogCollectionUiState(),
    val readableEntryIds: Set<String> = emptySet(),
    val entryById: Map<String, InboxEntry> = emptyMap(),
    val subscribedFeedIds: Set<String> = emptySet(),
    val resolvingMusicEntryId: String? = null,
    val isManualRefreshing: Boolean = false,
    val settings: Settings = Settings(),
)

data class DiaryScreenUiState(
    val isInitialLoading: Boolean = true,
    val diary: DiaryUiState = DiaryUiState(),
    val readableEntryIds: Set<String> = emptySet(),
    val entryById: Map<String, InboxEntry> = emptyMap(),
    val subscribedFeedIds: Set<String> = emptySet(),
    val isManualRefreshing: Boolean = false,
    val settings: Settings = Settings(),
)

data class QueueUiState(
    val isInitialLoading: Boolean = true,
    val entryById: Map<String, InboxEntry> = emptyMap(),
    val audioQueueEntryIds: List<String> = emptyList(),
    val queueEntries: List<InboxEntry> = computeQueueEntriesById(entryById, audioQueueEntryIds),
    val catalog: CatalogSnapshot = CatalogSnapshot(),
    val inProgressItems: List<InProgressItem> =
        computeInProgressItems(entryById.values.toList(), catalog.activeStartedEntries),
    val activeWantQueue: CatalogCollectionUiState = CatalogCollectionUiState(),
    val readableEntryIds: Set<String> = entryById.keys,
    val feedTitleByEntryId: Map<String, String> = emptyMap(),
    val subscribedFeedIds: Set<String> = emptySet(),
    val isManualRefreshing: Boolean = false,
    val settings: Settings = Settings(),
)

data class StarredUiState(
    val isInitialLoading: Boolean = true,
    val starredEntries: List<InboxEntry> = emptyList(),
    val entryById: Map<String, InboxEntry> = starredEntries.associateBy { it.id },
    val audioQueueEntryIds: List<String> = emptyList(),
    val starredCollection: CatalogCollectionUiState = CatalogCollectionUiState(),
    val catalog: CatalogSnapshot = CatalogSnapshot(),
    val readableEntryIds: Set<String> = entryById.keys,
    val subscribedFeedIds: Set<String> = emptySet(),
    val inFlightOfflineEntryIds: Set<String> = emptySet(),
    val offlineDownloadProgressByEntryId: Map<String, OfflineDownloadProgress> = emptyMap(),
    val isManualRefreshing: Boolean = false,
    val settings: Settings = Settings(),
)

data class FeedsUiState(
    val isInitialLoading: Boolean = true,
    val feeds: List<FeedItem> = emptyList(),
    val activeFeeds: List<FeedItem> = computeActiveFeeds(feeds),
    val archivedFeeds: List<FeedItem> = computeArchivedFeeds(feeds),
    val tags: List<TagItem> = emptyList(),
    val selectedTag: String? = null,
    val filterState: FeedsFilterState = FeedsFilterState(),
    val refreshingFeedIds: Set<String> = emptySet(),
    val isManualRefreshing: Boolean = false,
    val settings: Settings = Settings(),
)

data class OfflineUiState(
    val isInitialLoading: Boolean = true,
    val offlineEntries: List<InboxEntry> = emptyList(),
    val entryById: Map<String, InboxEntry> = offlineEntries.associateBy { it.id },
    val offlineBytesByEntryId: Map<String, Long> = emptyMap(),
    val totalOfflineCacheBytes: Long = 0L,
    val inFlightOfflineEntryIds: Set<String> = emptySet(),
    val offlineDownloadProgressByEntryId: Map<String, OfflineDownloadProgress> = emptyMap(),
    val isManualRefreshing: Boolean = false,
    val settings: Settings = Settings(),
)

data class ModalUiState(
    val activeModal: ActiveModalSheet? = null,
    val catalogEntryContextMembership: CatalogEntryContextMembership? = null,
    val editingCatalogEntry: CatalogEntryItem? = null,
    val enrichingCatalogEntryIds: Set<String> = emptySet(),
    val manualRefreshingCatalogEntryIds: Set<String> = emptySet(),
    val hasBearerToken: Boolean = false,
    val activeTab: AppTab = AppTab.HOME,
    val tags: List<TagItem> = emptyList(),
    val feeds: List<FeedItem> = emptyList(),
    val feedBatchDismissSummary: InboxBatchDismissSummary? = null,
    val viewingFeedId: String? = null,
    val refreshingFeedIds: Set<String> = emptySet(),
    val subscribedFeedIds: Set<String> = feeds.mapTo(HashSet()) { it.id },
    val boards: List<BoardSummary> = emptyList(),
    val boardItemsByBoardId: Map<String, List<BoardItemView>> = emptyMap(),
    val boardPaginationByBoardId: Map<String, BoardPaginationState> = emptyMap(),
    val refreshingBoardIds: Set<String> = emptySet(),
    val inFlightOfflineEntryIds: Set<String> = emptySet(),
    val offlineDownloadProgressByEntryId: Map<String, OfflineDownloadProgress> = emptyMap(),
    val audioQueueEntryIds: List<String> = emptyList(),
    val backfillingFeedId: String? = null,
    val feedBackfillCursors: Map<String, YoutubeBackfillCursor> = emptyMap(),
    val activeCollection: CatalogCollectionUiState = CatalogCollectionUiState(),
    val starredCollection: CatalogCollectionUiState = CatalogCollectionUiState(),
    val activeWantQueue: CatalogCollectionUiState = CatalogCollectionUiState(),
    val diaryEntries: List<DiaryEntryItem> = emptyList(),
    val searchCatalogMatches: List<CatalogSearchEntryMatch> = emptyList(),
    val browseCatalogMatches: List<CatalogSearchEntryMatch> = emptyList(),
    val catalog: CatalogSnapshot = CatalogSnapshot(),
    val entryById: Map<String, InboxEntry> = emptyMap(),
    val contextSheetFoundInLinks: List<ResolvedFoundInLink>? = null,
    val linkEntryCandidates: List<LinkCandidate> = emptyList(),
    val isLinkEntrySearching: Boolean = false,
    val linkEntryErrorMessage: String? = null,
    val feedLinksOverview: FeedLinksOverviewState = FeedLinksOverviewState(),
    val isFeedLinksLoading: Boolean = false,
    val feedLinksErrorMessage: String? = null,
    val isScanningSimulcasts: Boolean = false,
    val isScanningRebroadcasts: Boolean = false,
    val isMutatingFeedLinks: Boolean = false,
    val settings: Settings = Settings(),
) {
    val readableEntryIds: Set<String>
        get() = entryById.keys

    val contextSheetEntry: InboxEntry?
        get() = activeModal.entryContextId?.let { entryById[it] }

    val contextSheetFeed: FeedItem?
        get() = activeModal.feedContextId?.let { id -> feeds.firstOrNull { it.id == id } }

    val isViewingContextFeed: Boolean
        get() = viewingFeedId != null && viewingFeedId == activeModal.feedContextId

    val isContextFeedRefreshing: Boolean
        get() = activeModal.feedContextId?.let { it in refreshingFeedIds } == true

    val editBoardSheetBoard: BoardSummary?
        get() = activeModal.editBoardId?.let { id -> boards.firstOrNull { it.id == id } }

    val editingCatalogEntryId: String?
        get() = activeModal.editingCatalogEntryId

    val isFeedLinksBusy: Boolean
        get() = isScanningSimulcasts || isScanningRebroadcasts || isMutatingFeedLinks
}

@Stable
data class MainScreenSlices(
    val navBackStack: StateFlow<List<RocheNavKey>>,
    val shellState: StateFlow<ShellUiState>,
    val homeState: StateFlow<HomeUiState>,
    val inboxState: StateFlow<InboxUiState>,
    val boardsState: StateFlow<BoardsUiState>,
    val listsState: StateFlow<ListsUiState>,
    val diaryState: StateFlow<DiaryScreenUiState>,
    val queueState: StateFlow<QueueUiState>,
    val starredState: StateFlow<StarredUiState>,
    val feedsState: StateFlow<FeedsUiState>,
    val offlineState: StateFlow<OfflineUiState>,
    val readerState: StateFlow<ReaderUiState>,
    val searchState: StateFlow<SearchUiState>,
    val settingsState: StateFlow<SettingsUiState>,
    val modalState: StateFlow<ModalUiState>,
    val catalogDetailState: StateFlow<CatalogDetailUiState> =
        MutableStateFlow(CatalogDetailUiState()),
    val rankSessionState: StateFlow<ActiveRankSessionUiState?> = MutableStateFlow(null),
) {
    companion object {
        fun fromViewModel(viewModel: MainViewModel): MainScreenSlices =
            MainScreenSlices(
                navBackStack = viewModel.navBackStack,
                shellState = viewModel.shellState,
                homeState = viewModel.homeState,
                inboxState = viewModel.inboxState,
                boardsState = viewModel.boardsState,
                listsState = viewModel.listsState,
                diaryState = viewModel.diaryState,
                queueState = viewModel.queueState,
                starredState = viewModel.starredState,
                feedsState = viewModel.feedsState,
                offlineState = viewModel.offlineState,
                readerState = viewModel.readerState,
                searchState = viewModel.searchState,
                settingsState = viewModel.settingsState,
                modalState = viewModel.modalState,
                catalogDetailState = viewModel.catalogDetailState,
                rankSessionState = viewModel.rankSessionState,
            )

        fun fromStatic(
            navBackStack: List<RocheNavKey> = listOf(RocheNavKey.Tab(AppTab.HOME)),
            shellState: ShellUiState? = null,
            homeState: HomeUiState = HomeUiState(isInitialLoading = false),
            inboxState: InboxUiState = InboxUiState(isInitialLoading = false),
            boardsState: BoardsUiState = BoardsUiState(isInitialLoading = false),
            listsState: ListsUiState = ListsUiState(isInitialLoading = false),
            diaryState: DiaryScreenUiState = DiaryScreenUiState(isInitialLoading = false),
            queueState: QueueUiState = QueueUiState(isInitialLoading = false),
            starredState: StarredUiState = StarredUiState(isInitialLoading = false),
            feedsState: FeedsUiState = FeedsUiState(isInitialLoading = false),
            offlineState: OfflineUiState = OfflineUiState(isInitialLoading = false),
            readerState: ReaderUiState = ReaderUiState(),
            searchState: SearchUiState = SearchUiState(),
            settingsState: SettingsUiState = SettingsUiState(),
            modalState: ModalUiState = ModalUiState(),
            catalogDetailState: CatalogDetailUiState = CatalogDetailUiState(),
            rankSessionState: ActiveRankSessionUiState? = null,
        ): MainScreenSlices {
            val resolvedShell =
                shellState
                    ?: buildFallbackShellUiState(
                        navBackStack = navBackStack,
                        inboxState = inboxState,
                        listsState = listsState,
                        settingsState = settingsState,
                        modalState = modalState,
                        hasActiveRankSession = rankSessionState != null,
                    )
            return MainScreenSlices(
                navBackStack = MutableStateFlow(navBackStack),
                shellState = MutableStateFlow(resolvedShell),
                homeState = MutableStateFlow(homeState),
                inboxState = MutableStateFlow(inboxState),
                boardsState = MutableStateFlow(boardsState),
                listsState = MutableStateFlow(listsState),
                diaryState = MutableStateFlow(diaryState),
                queueState = MutableStateFlow(queueState),
                starredState = MutableStateFlow(starredState),
                feedsState = MutableStateFlow(feedsState),
                offlineState = MutableStateFlow(offlineState),
                readerState = MutableStateFlow(readerState),
                searchState = MutableStateFlow(searchState),
                settingsState = MutableStateFlow(settingsState),
                modalState = MutableStateFlow(modalState),
                catalogDetailState = MutableStateFlow(catalogDetailState),
                rankSessionState = MutableStateFlow(rankSessionState),
            )
        }
    }
}

private fun buildFallbackShellUiState(
    navBackStack: List<RocheNavKey>,
    inboxState: InboxUiState,
    listsState: ListsUiState,
    settingsState: SettingsUiState,
    modalState: ModalUiState,
    hasActiveRankSession: Boolean,
): ShellUiState =
    ShellUiState(
        activeTab = navBackStack.activeTab,
        selectedTag = navBackStack.selectedTag,
        selectedFeedId = navBackStack.selectedFeedId,
        scopeOriginTab = navBackStack.scopeOriginTab,
        selectedCatalogCollectionId = listsState.selectedCatalogCollectionId,
        activeSettingsSubpage = navBackStack.activeSettingsSubpage,
        isInitialLoading = false,
        isSyncing =
            settingsState.isSyncing || inboxState.isSyncing || settingsState.syncProgress.isActive,
        syncProgress = settingsState.syncProgress,
        isPlayerFullscreenOpen = navBackStack.isPlayerFullscreenOpen,
        activeModal = modalState.activeModal,
        hasActiveRankSession = hasActiveRankSession,
        themeMode = settingsState.settings.themeMode,
        headlineFont = settingsState.settings.headlineFont,
        readerFontScale = settingsState.settings.readerFontScale,
        bottomNavTabs = settingsState.settings.bottomNavTabs,
        inboxUnreadCount =
            inboxState.allEntries.count {
                it.visibleInFeedInbox &&
                    it.isNew &&
                    !it.isShadowedInGlobalInbox &&
                    !it.isShadowedByNewerRebroadcast
            },
    )

internal fun Settings.isUnpinnedDestination(tab: AppTab): Boolean =
    tab != AppTab.HOME && tab !in AppTab.normalizeBottomTabs(bottomNavTabs)

internal fun InboxUiState.entriesForScope(feedId: String?, tag: String?): List<InboxEntry> =
    when {
        tag != null -> resolveScopedTagEntries(tag)
        feedId != null -> resolveScopedFeedEntries(feedId)
        else -> resolveUnscopedFallbackEntries()
    }

internal fun InboxUiState.batchDismissSummaryForScope(
    feedId: String?,
    tag: String?,
): InboxBatchDismissSummary? =
    when {
        feedId != null -> null
        tag != null ->
            batchDismissSummaryByTag[tag.lowercase(Locale.US)]
                ?: batchDismissSummary.takeIf {
                    selectedFeedId == null && selectedTag?.equals(tag, ignoreCase = true) == true
                }
        else ->
            unscopedBatchDismissSummary
                ?: batchDismissSummary.takeIf { selectedFeedId == null && selectedTag == null }
    }

private fun InboxUiState.resolveScopedTagEntries(tag: String): List<InboxEntry> {
    val normalized = tag.lowercase(Locale.US)
    if (hasPrecomputedBuckets) return entriesByTag[normalized].orEmpty()
    return entriesByTag[normalized]
        ?: if (selectedTag?.equals(tag, ignoreCase = true) == true) {
            visibleEntries
        } else {
            buildInboxScopeBuckets(allEntries, activeFilter, activeFormatFilter)
                .entriesByTag[normalized]
                .orEmpty()
        }
}

private fun InboxUiState.resolveScopedFeedEntries(feedId: String): List<InboxEntry> {
    if (hasPrecomputedBuckets) return entriesByFeedId[feedId].orEmpty()
    return entriesByFeedId[feedId]
        ?: if (selectedFeedId == feedId) {
            visibleEntries
        } else {
            buildInboxScopeBuckets(allEntries, activeFilter, activeFormatFilter)
                .entriesByFeedId[feedId]
                .orEmpty()
        }
}

private fun InboxUiState.resolveUnscopedFallbackEntries(): List<InboxEntry> {
    if (hasPrecomputedBuckets) return unscopedInboxEntries
    if (unscopedInboxEntries.isNotEmpty()) return unscopedInboxEntries
    return if (selectedFeedId == null && selectedTag == null && visibleEntries.isNotEmpty()) {
        visibleEntries
    } else {
        buildInboxScopeBuckets(allEntries, activeFilter, activeFormatFilter).unscopedEntries
    }
}

internal fun InboxUiState.resolveNextQueuedAudioEntry(activeAudioEntryId: String?): InboxEntry? =
    findNextQueuedAudioEntry(
        entriesById = entryById,
        queueItemIds = audioQueueEntryIds,
        excludeEntryId = activeAudioEntryId,
    )

internal fun StarredUiState.resolveNextQueuedAudioEntry(activeAudioEntryId: String?): InboxEntry? =
    findNextQueuedAudioEntry(
        entriesById = entryById,
        queueItemIds = audioQueueEntryIds,
        excludeEntryId = activeAudioEntryId,
    )

internal fun ModalUiState.isEntryInQueue(entryId: String): Boolean = entryId in catalog.wantEntryIds

internal fun ModalUiState.isEntryInAudioUpNext(entryId: String): Boolean =
    entryId in audioQueueEntryIds
