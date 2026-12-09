package com.grayvines.roche.ui.shell

import com.grayvines.roche.data.ReaderItemContent
import com.grayvines.roche.data.SyncStatusState
import com.grayvines.roche.data.WorkspaceSearchResult
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardSummary
import com.grayvines.roche.data.catalog.CatalogEntryDetailResult
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogSearchPageResult
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.catalog.CollectionGeneratorState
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
import com.grayvines.roche.ui.boards.BoardPaginationState
import com.grayvines.roche.ui.boards.BoardReaderUiState
import com.grayvines.roche.ui.boards.BoardStreamFilter
import com.grayvines.roche.ui.boards.RetainedBoardReaderEntry
import com.grayvines.roche.ui.catalog.CatalogCollectionUiState
import com.grayvines.roche.ui.catalog.CatalogDetailParsedMetadata
import com.grayvines.roche.ui.catalog.CatalogEntryContextMembership
import com.grayvines.roche.ui.diary.DiaryUiState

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
    val serverUrl: String = "",
    val inboxUnreadCount: Int = 0,
) {
    val hasOpenModalSheet: Boolean
        get() = activeModal != null || hasActiveRankSession
}

data class HomeUiState(
    val allEntries: List<InboxEntry> = emptyList(),
    val entryById: Map<String, InboxEntry> = emptyMap(),
    val readableEntryIds: Set<String> = emptySet(),
    val inProgressItems: List<InProgressItem> = emptyList(),
    val catalog: CatalogSnapshot = CatalogSnapshot(),
    val offlineEntryCount: Int = 0,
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
    val unscopedInboxEntries: List<InboxEntry> = emptyList(),
    val entriesByFeedId: Map<String, List<InboxEntry>> = emptyMap(),
    val entriesByTag: Map<String, List<InboxEntry>> = emptyMap(),
    val entryById: Map<String, InboxEntry> = emptyMap(),
    val readableEntryIds: Set<String> = emptySet(),
    val feeds: List<FeedItem> = emptyList(),
    val tags: List<TagItem> = emptyList(),
    val isManualRefreshing: Boolean = false,
    val isSyncing: Boolean = false,
    val inFlightOfflineEntryIds: Set<String> = emptySet(),
    val refreshingFeedIds: Set<String> = emptySet(),
    val backfillingFeedId: String? = null,
    val feedBackfillCursors: Map<String, YoutubeBackfillCursor> = emptyMap(),
    val settings: Settings = Settings(),
) {
    val selectedFeedTitle: String?
        get() = feeds.firstOrNull { it.id == selectedFeedId }?.title
}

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
    val queueEntries: List<InboxEntry> = emptyList(),
    val inProgressItems: List<InProgressItem> = emptyList(),
    val catalog: CatalogSnapshot = CatalogSnapshot(),
    val selectedWantCollectionId: String? = null,
    val activeWantQueue: CatalogCollectionUiState = CatalogCollectionUiState(),
    val readableEntryIds: Set<String> = emptySet(),
    val isManualRefreshing: Boolean = false,
    val settings: Settings = Settings(),
)

data class StarredUiState(
    val starredEntries: List<InboxEntry> = emptyList(),
    val starredCollection: CatalogCollectionUiState = CatalogCollectionUiState(),
    val catalog: CatalogSnapshot = CatalogSnapshot(),
    val readableEntryIds: Set<String> = emptySet(),
    val inFlightOfflineEntryIds: Set<String> = emptySet(),
    val isManualRefreshing: Boolean = false,
    val settings: Settings = Settings(),
)

data class FeedsUiState(
    val feeds: List<FeedItem> = emptyList(),
    val activeFeeds: List<FeedItem> = emptyList(),
    val archivedFeeds: List<FeedItem> = emptyList(),
    val tags: List<TagItem> = emptyList(),
    val allEntries: List<InboxEntry> = emptyList(),
    val refreshingFeedIds: Set<String> = emptySet(),
    val isManualRefreshing: Boolean = false,
    val isSyncing: Boolean = false,
    val syncStatus: SyncStatusState = SyncStatusState(),
    val settings: Settings = Settings(),
)

data class OfflineUiState(
    val offlineEntries: List<InboxEntry> = emptyList(),
    val offlineBytesByEntryId: Map<String, Long> = emptyMap(),
    val totalOfflineCacheBytes: Long = 0L,
    val inFlightOfflineEntryIds: Set<String> = emptySet(),
    val isManualRefreshing: Boolean = false,
    val settings: Settings = Settings(),
)

data class ReaderUiState(
    val selectedReaderEntryId: String? = null,
    val activeReaderEntry: InboxEntry? = null,
    val entryById: Map<String, InboxEntry> = emptyMap(),
    val readerContent: ReaderItemContent? = null,
    val activePlayerNotesContent: ReaderItemContent? = null,
    val isReaderHydrating: Boolean = false,
    val readerContentResetSeq: Long = 0L,
    val inFlightOfflineEntryIds: Set<String> = emptySet(),
    val activeTab: AppTab = AppTab.HOME,
    val isSearchOpen: Boolean = false,
    val selectedFeedId: String? = null,
    val selectedFeedTitle: String? = null,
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
    val entryById: Map<String, InboxEntry> = emptyMap(),
    val readableEntryIds: Set<String> = emptySet(),
    val inFlightOfflineEntryIds: Set<String> = emptySet(),
    val settings: Settings = Settings(),
)

data class SettingsUiState(
    val settings: Settings = Settings(),
    val hasBearerToken: Boolean = false,
    val syncStatus: SyncStatusState = SyncStatusState(),
    val isSyncing: Boolean = false,
    val localNetworkTier: NetworkTier = NetworkTier.WIFI,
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
    val catalog: CatalogSnapshot = CatalogSnapshot(),
    val entryById: Map<String, InboxEntry> = emptyMap(),
    val settings: Settings = Settings(),
)
