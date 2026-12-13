package com.grayvines.roche.ui.shell

import androidx.compose.runtime.Stable
import com.grayvines.roche.data.ReaderItemContent
import com.grayvines.roche.data.SyncStatusState
import com.grayvines.roche.data.WorkspaceSearchResult
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardSummary
import com.grayvines.roche.data.catalog.CatalogEntryDetailResult
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogSearchEntryMatch
import com.grayvines.roche.data.catalog.CatalogSearchPageResult
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.catalog.CollectionGeneratorState
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.data.catalog.EntryDiaryLogsResult
import com.grayvines.roche.data.feeds.YoutubeBackfillCursor
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.PeerNodeDto
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.HeadlineFont
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.InboxFormatFilter
import com.grayvines.roche.model.TagItem
import com.grayvines.roche.model.ThemeMode
import com.grayvines.roche.playback.findNextQueuedAudioEntry
import com.grayvines.roche.ui.boards.BoardPaginationState
import com.grayvines.roche.ui.boards.BoardReaderUiState
import com.grayvines.roche.ui.boards.BoardStreamFilter
import com.grayvines.roche.ui.boards.RetainedBoardReaderEntry
import com.grayvines.roche.ui.catalog.CatalogCollectionUiState
import com.grayvines.roche.ui.catalog.CatalogDetailParsedMetadata
import com.grayvines.roche.ui.catalog.CatalogEntryContextMembership
import com.grayvines.roche.ui.diary.DiaryUiState
import com.grayvines.roche.ui.home.computeInProgressItems
import com.grayvines.roche.ui.inbox.buildInboxScopeBuckets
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
    val selectedWantCollectionId: String? = null,
    val activeSettingsSubpage: SettingsNavKey? = null,
    val isInitialLoading: Boolean = true,
    val isSyncing: Boolean = false,
    val isPlayerFullscreenOpen: Boolean = false,
    val activeModal: ActiveModalSheet? = null,
    val hasActiveRankSession: Boolean = false,
    val undoEvent: UndoActionEvent? = null,
    val statusBanner: String? = null,
    val messageSequence: Long = 0L,
    val themeMode: ThemeMode = ThemeMode.DARK,
    val headlineFont: HeadlineFont = HeadlineFont.SERIF,
    val readerFontScale: Float = Settings.DEFAULT_READER_FONT_SCALE,
    val bottomNavTabs: List<AppTab> = AppTab.defaultSideTabs,
    val inboxUnreadCount: Int = 0,
) {
    val hasOpenModalSheet: Boolean
        get() = activeModal != null || hasActiveRankSession
}

data class HomeUiState(
    val allEntries: List<InboxEntry> = emptyList(),
    val entryById: Map<String, InboxEntry> = allEntries.associateBy { it.id },
    val readableEntryIds: Set<String> = entryById.keys,
    val catalog: CatalogSnapshot = CatalogSnapshot(),
    val inProgressItems: List<InProgressItem> =
        computeInProgressItems(allEntries, catalog.activeStartedEntries),
    val offlineEntryCount: Int = allEntries.count { it.isCachedOffline },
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
    val readableEntryIds: Set<String> = entryById.keys,
    val feeds: List<FeedItem> = emptyList(),
    val tags: List<TagItem> = emptyList(),
    val audioQueueEntryIds: List<String> = emptyList(),
    val isManualRefreshing: Boolean = false,
    val isSyncing: Boolean = false,
    val inFlightOfflineEntryIds: Set<String> = emptySet(),
    val refreshingFeedIds: Set<String> = emptySet(),
    val backfillingFeedId: String? = null,
    val feedBackfillCursors: Map<String, YoutubeBackfillCursor> = emptyMap(),
    val settings: Settings = Settings(),
)

data class BoardsUiState(
    val isInitialLoading: Boolean = true,
    val boards: List<BoardSummary> = emptyList(),
    val boardItemsByBoardId: Map<String, List<BoardItemView>> = emptyMap(),
    val selectedBoardId: String? = null,
    val streamFilter: BoardStreamFilter = BoardStreamFilter.ACTIVE,
    val filterQuery: String = "",
    val creatingBoardKeys: Set<String> = emptySet(),
    val refreshingBoardIds: Set<String> = emptySet(),
    val paginationByBoardId: Map<String, BoardPaginationState> = emptyMap(),
    val selectedReaderBoardId: String? = null,
    val selectedReaderExternalId: String? = null,
    val readerState: BoardReaderUiState? = null,
    val retainedBoardReader: RetainedBoardReaderEntry? = null,
    val isManualRefreshing: Boolean = false,
    val settings: Settings = Settings(),
) {
    val activeBoard: BoardSummary?
        get() = boards.firstOrNull { it.id == selectedBoardId } ?: boards.firstOrNull()

    val activeBoardId: String?
        get() = activeBoard?.id
}

data class ListsUiState(
    val catalog: CatalogSnapshot = CatalogSnapshot(),
    val selectedCatalogCollectionId: String? = null,
    val activeCollection: CatalogCollectionUiState = CatalogCollectionUiState(),
    val readableEntryIds: Set<String> = emptySet(),
    val resolvingMusicEntryId: String? = null,
    val isManualRefreshing: Boolean = false,
    val settings: Settings = Settings(),
)

data class DiaryScreenUiState(
    val diary: DiaryUiState = DiaryUiState(),
    val catalog: CatalogSnapshot = CatalogSnapshot(),
    val readableEntryIds: Set<String> = emptySet(),
    val isManualRefreshing: Boolean = false,
    val settings: Settings = Settings(),
)

data class QueueUiState(
    val entryById: Map<String, InboxEntry> = emptyMap(),
    val audioQueueEntryIds: List<String> = emptyList(),
    val queueEntries: List<InboxEntry> =
        computeQueueEntries(entryById.values.toList(), audioQueueEntryIds),
    val catalog: CatalogSnapshot = CatalogSnapshot(),
    val inProgressItems: List<InProgressItem> =
        computeInProgressItems(entryById.values.toList(), catalog.activeStartedEntries),
    val selectedWantCollectionId: String? = null,
    val activeWantQueue: CatalogCollectionUiState = CatalogCollectionUiState(),
    val readableEntryIds: Set<String> = entryById.keys,
    val isManualRefreshing: Boolean = false,
    val settings: Settings = Settings(),
)

data class StarredUiState(
    val starredEntries: List<InboxEntry> = emptyList(),
    val entryById: Map<String, InboxEntry> = starredEntries.associateBy { it.id },
    val audioQueueEntryIds: List<String> = emptyList(),
    val starredCollection: CatalogCollectionUiState = CatalogCollectionUiState(),
    val catalog: CatalogSnapshot = CatalogSnapshot(),
    val readableEntryIds: Set<String> = entryById.keys,
    val inFlightOfflineEntryIds: Set<String> = emptySet(),
    val isManualRefreshing: Boolean = false,
    val settings: Settings = Settings(),
)

data class FeedsUiState(
    val feeds: List<FeedItem> = emptyList(),
    val activeFeeds: List<FeedItem> = computeActiveFeeds(feeds),
    val archivedFeeds: List<FeedItem> = computeArchivedFeeds(feeds),
    val tags: List<TagItem> = emptyList(),
    val selectedTag: String? = null,
    val refreshingFeedIds: Set<String> = emptySet(),
    val isManualRefreshing: Boolean = false,
    val settings: Settings = Settings(),
)

data class OfflineUiState(
    val offlineEntries: List<InboxEntry> = emptyList(),
    val entryById: Map<String, InboxEntry> = offlineEntries.associateBy { it.id },
    val offlineBytesByEntryId: Map<String, Long> = emptyMap(),
    val totalOfflineCacheBytes: Long = 0L,
    val inFlightOfflineEntryIds: Set<String> = emptySet(),
    val isManualRefreshing: Boolean = false,
    val settings: Settings = Settings(),
)

data class ReaderUiState(
    val selectedReaderEntryId: String? = null,
    val entryById: Map<String, InboxEntry> = emptyMap(),
    val readerContent: ReaderItemContent? = null,
    val activePlayerNotesContent: ReaderItemContent? = null,
    val activeReaderEntry: InboxEntry? = selectedReaderEntryId?.let { id ->
        entryById[id]?.let { base ->
            val full =
                readerContent?.takeIf { it.itemId == base.id }
                    ?: activePlayerNotesContent?.takeIf { it.itemId == base.id }
            base.mergeReaderContent(full)
        }
    },
    val feeds: List<FeedItem> = emptyList(),
    val audioQueueEntryIds: List<String> = emptyList(),
    val queueEntries: List<InboxEntry> =
        computeQueueEntries(entryById.values.toList(), audioQueueEntryIds),
    val isReaderHydrating: Boolean = false,
    val readerContentResetSeq: Long = 0L,
    val inFlightOfflineEntryIds: Set<String> = emptySet(),
    val activeTab: AppTab = AppTab.HOME,
    val isSearchOpen: Boolean = false,
    val selectedFeedId: String? = null,
    val selectedFeedTitle: String? = feeds.firstOrNull { it.id == selectedFeedId }?.title,
    val selectedTag: String? = null,
    val settings: Settings = Settings(),
)

data class SearchUiState(
    val isSearchOpen: Boolean = false,
    val searchQuery: String = "",
    val searchResults: List<InboxEntry> = emptyList(),
    val workspaceSearch: WorkspaceSearchResult = WorkspaceSearchResult(),
    val catalogBrowseSearch: CatalogSearchPageResult = CatalogSearchPageResult(),
    val catalog: CatalogSnapshot = CatalogSnapshot(),
    val allEntries: List<InboxEntry> = emptyList(),
    val entryById: Map<String, InboxEntry> = allEntries.associateBy { it.id },
    val readableEntryIds: Set<String> = entryById.keys,
    val tags: List<TagItem> = emptyList(),
    val audioQueueEntryIds: List<String> = emptyList(),
    val inFlightOfflineEntryIds: Set<String> = emptySet(),
    val settings: Settings = Settings(),
)

data class SettingsUiState(
    val settings: Settings = Settings(),
    val hasBearerToken: Boolean = settings.bearerToken.isNotBlank(),
    val syncStatus: SyncStatusState = SyncStatusState(),
    val isSyncing: Boolean = false,
    val localNetworkTier: NetworkTier = NetworkTier.WIFI,
    val activePeers: List<PeerNodeDto> = emptyList(),
    val feeds: List<FeedItem> = emptyList(),
    val activeFeeds: List<FeedItem> = computeActiveFeeds(feeds),
    val boards: List<BoardSummary> = emptyList(),
    val enabledGenerators: List<CollectionGeneratorState> = emptyList(),
    val consumedCount: Int = 0,
    val wantItemCount: Int = 0,
    val totalStarredCount: Int = 0,
    val inProgressCount: Int = 0,
    val offlineEntryCount: Int = 0,
    val activeSubpage: SettingsNavKey? = null,
)

data class ModalUiState(
    val activeModal: ActiveModalSheet? = null,
    val rankSession: ActiveRankSessionUiState? = null,
    val catalogDetail: CatalogEntryDetailResult? = null,
    val catalogDetailParsedMetadata: CatalogDetailParsedMetadata? = null,
    val catalogEntryContextMembership: CatalogEntryContextMembership? = null,
    val catalogDetailLogs: EntryDiaryLogsResult? = null,
    val editingCatalogEntry: CatalogEntryItem? = null,
    val enrichingCatalogEntryIds: Set<String> = emptySet(),
    val hasBearerToken: Boolean = false,
    val activeTab: AppTab = AppTab.HOME,
    val tags: List<TagItem> = emptyList(),
    val feeds: List<FeedItem> = emptyList(),
    val boards: List<BoardSummary> = emptyList(),
    val boardItemsByBoardId: Map<String, List<BoardItemView>> = emptyMap(),
    val boardPaginationByBoardId: Map<String, BoardPaginationState> = emptyMap(),
    val refreshingBoardIds: Set<String> = emptySet(),
    val inFlightOfflineEntryIds: Set<String> = emptySet(),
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
    val settings: Settings = Settings(),
) {
    val readableEntryIds: Set<String>
        get() = entryById.keys

    val contextSheetEntry: InboxEntry?
        get() = activeModal.entryContextId?.let { entryById[it] }

    val contextSheetFeed: FeedItem?
        get() = activeModal.feedContextId?.let { id -> feeds.firstOrNull { it.id == id } }

    val editBoardSheetBoard: BoardSummary?
        get() = activeModal.editBoardId?.let { id -> boards.firstOrNull { it.id == id } }

    val catalogDetailStack: List<String>
        get() = activeModal.catalogDetailStack

    val catalogDetailEntryId: String?
        get() = activeModal.catalogDetailEntryId

    val editingCatalogEntryId: String?
        get() = activeModal.editingCatalogEntryId
}

@Stable
@Suppress("LongParameterList")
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
            )

        @Suppress("LongParameterList")
        fun fromStatic(
            navBackStack: List<RocheNavKey> = listOf(RocheNavKey.Tab(AppTab.HOME)),
            shellState: ShellUiState? = null,
            homeState: HomeUiState = HomeUiState(),
            inboxState: InboxUiState = InboxUiState(isInitialLoading = false),
            boardsState: BoardsUiState = BoardsUiState(isInitialLoading = false),
            listsState: ListsUiState = ListsUiState(),
            diaryState: DiaryScreenUiState = DiaryScreenUiState(),
            queueState: QueueUiState = QueueUiState(),
            starredState: StarredUiState = StarredUiState(),
            feedsState: FeedsUiState = FeedsUiState(),
            offlineState: OfflineUiState = OfflineUiState(),
            readerState: ReaderUiState = ReaderUiState(),
            searchState: SearchUiState = SearchUiState(),
            settingsState: SettingsUiState = SettingsUiState(),
            modalState: ModalUiState = ModalUiState(),
        ): MainScreenSlices {
            val resolvedShell =
                shellState
                    ?: ShellUiState(
                        activeTab = navBackStack.activeTab,
                        selectedTag = navBackStack.selectedTag,
                        selectedFeedId = navBackStack.selectedFeedId,
                        scopeOriginTab = navBackStack.scopeOriginTab,
                        selectedCatalogCollectionId = listsState.selectedCatalogCollectionId,
                        selectedWantCollectionId = queueState.selectedWantCollectionId,
                        activeSettingsSubpage = navBackStack.activeSettingsSubpage,
                        isInitialLoading = false,
                        isPlayerFullscreenOpen = navBackStack.isPlayerFullscreenOpen,
                        activeModal = modalState.activeModal,
                        hasActiveRankSession = modalState.rankSession != null,
                        themeMode = settingsState.settings.themeMode,
                        headlineFont = settingsState.settings.headlineFont,
                        readerFontScale = settingsState.settings.readerFontScale,
                        bottomNavTabs = settingsState.settings.bottomNavTabs,
                        inboxUnreadCount =
                            inboxState.allEntries.count { it.inFeedInbox && it.isNew },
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
            )
        }
    }
}

internal fun Settings.isUnpinnedDestination(tab: AppTab): Boolean =
    tab != AppTab.HOME && tab !in AppTab.normalizeBottomTabs(bottomNavTabs)

internal fun InboxUiState.entriesForScope(feedId: String?, tag: String?): List<InboxEntry> =
    when {
        tag != null -> resolveScopedTagEntries(tag)
        feedId != null -> resolveScopedFeedEntries(feedId)
        else -> resolveUnscopedFallbackEntries()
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

internal fun QueueUiState.isEntryInQueue(entryId: String): Boolean = entryId in catalog.wantEntryIds

internal fun QueueUiState.isEntryInAudioUpNext(entryId: String): Boolean =
    entryId in audioQueueEntryIds

internal fun QueueUiState.resolveNextQueuedAudioEntry(activeAudioEntryId: String?): InboxEntry? =
    findNextQueuedAudioEntry(
        entriesById = entryById,
        queueItemIds = audioQueueEntryIds,
        excludeEntryId = activeAudioEntryId,
    ) ?: queueEntries.firstOrNull { it.id != activeAudioEntryId }

internal fun StarredUiState.resolveNextQueuedAudioEntry(activeAudioEntryId: String?): InboxEntry? =
    findNextQueuedAudioEntry(
        entriesById = entryById,
        queueItemIds = audioQueueEntryIds,
        excludeEntryId = activeAudioEntryId,
    )

internal fun SearchUiState.resolveNextQueuedAudioEntry(activeAudioEntryId: String?): InboxEntry? =
    findNextQueuedAudioEntry(
        entriesById = entryById,
        queueItemIds = audioQueueEntryIds,
        excludeEntryId = activeAudioEntryId,
    )

internal fun ModalUiState.isEntryInQueue(entryId: String): Boolean = entryId in catalog.wantEntryIds

internal fun ModalUiState.isEntryInAudioUpNext(entryId: String): Boolean =
    entryId in audioQueueEntryIds

internal fun ReaderUiState.resolveActivePlayerEntry(activeAudioEntryId: String?): InboxEntry? {
    val activeId = activeAudioEntryId ?: return null
    val base = entryById[activeId] ?: return null
    val full =
        activePlayerNotesContent?.takeIf { it.itemId == base.id }
            ?: readerContent?.takeIf { it.itemId == base.id }
    return base.mergeReaderContent(full)
}

internal fun ReaderUiState.resolveActivePlayerFeed(activeAudioEntryId: String?): FeedItem? =
    resolveActivePlayerEntry(activeAudioEntryId)?.feedId?.let { fid ->
        feeds.firstOrNull { it.id == fid }
    }

internal fun ReaderUiState.isEntryInAudioUpNext(entryId: String): Boolean =
    entryId in audioQueueEntryIds

internal fun ReaderUiState.resolveNextQueuedAudioEntry(activeAudioEntryId: String?): InboxEntry? =
    findNextQueuedAudioEntry(
        entriesById = entryById,
        queueItemIds = audioQueueEntryIds,
        excludeEntryId = activeAudioEntryId,
    ) ?: queueEntries.firstOrNull { it.id != activeAudioEntryId }
