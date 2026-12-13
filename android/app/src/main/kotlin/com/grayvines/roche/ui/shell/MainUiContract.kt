package com.grayvines.roche.ui.shell

import com.grayvines.roche.data.ArchiveStateSnapshot
import com.grayvines.roche.data.ReaderItemContent
import com.grayvines.roche.data.RepositorySnapshot
import com.grayvines.roche.data.SyncStatusState
import com.grayvines.roche.data.WorkspaceSearchResult
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardSummary
import com.grayvines.roche.data.boards.DEFAULT_BOARD_POLL_INTERVAL_MINUTES
import com.grayvines.roche.data.catalog.CatalogEntryDetailResult
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogSearchPageResult
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.catalog.CollectionGeneratorState
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.data.catalog.DiaryKindFilter
import com.grayvines.roche.data.catalog.EntryDiaryLogsResult
import com.grayvines.roche.data.catalog.MusicTrackLaunchRequest
import com.grayvines.roche.data.catalog.ProvisionalFocusRank
import com.grayvines.roche.data.catalog.RankSettlementSummary
import com.grayvines.roche.data.catalog.UpdateCatalogEntryInput
import com.grayvines.roche.data.feeds.YoutubeBackfillCursor
import com.grayvines.roche.data.matchesSearchQuery
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.PeerNodeDto
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.settings.redactedForUi
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.BoardOrderMode
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryIdentifierDto
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.HeadlineFont
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.InboxFormatFilter
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.model.ListStatusFilter
import com.grayvines.roche.model.PodcastFeedSettings
import com.grayvines.roche.model.TagItem
import com.grayvines.roche.model.ThemeMode
import com.grayvines.roche.playback.PlayerDrawerTab
import com.grayvines.roche.playback.findNextQueuedAudioEntry
import com.grayvines.roche.ranking.EpRankingEngine
import com.grayvines.roche.ranking.RankClusterCandidate
import com.grayvines.roche.ui.boards.BoardPaginationState
import com.grayvines.roche.ui.boards.BoardReaderUiState
import com.grayvines.roche.ui.boards.BoardStoryContextTarget
import com.grayvines.roche.ui.boards.BoardStreamFilter
import com.grayvines.roche.ui.boards.BoardsFeatureState
import com.grayvines.roche.ui.boards.RetainedBoardReaderEntry
import com.grayvines.roche.ui.boards.reconcileBoardPaginationMap
import com.grayvines.roche.ui.catalog.CatalogCollectionUiState
import com.grayvines.roche.ui.catalog.CatalogDetailParsedMetadata
import com.grayvines.roche.ui.catalog.CatalogEntryContextMembership
import com.grayvines.roche.ui.catalog.CatalogEntryContextTarget
import com.grayvines.roche.ui.catalog.CatalogProjections
import com.grayvines.roche.ui.catalog.buildCatalogProjections
import com.grayvines.roche.ui.diary.DiaryUiState
import com.grayvines.roche.ui.home.computeInProgressItems
import com.grayvines.roche.ui.inbox.InboxFeedsDerivedState
import com.grayvines.roche.ui.inbox.buildEntryProjections
import com.grayvines.roche.ui.inbox.buildFeedProjections
import com.grayvines.roche.ui.inbox.buildInboxScopeBuckets
import com.grayvines.roche.ui.inbox.resolveVisible
import com.grayvines.roche.ui.reader.ReaderFeatureState
import com.grayvines.roche.ui.search.SearchFeatureState
import com.grayvines.roche.ui.search.SearchProjection
import java.util.Locale
import kotlinx.serialization.Serializable

sealed interface InProgressItem {
    val entryId: String
    val activityTs: String

    data class ReaderItem(
        val entry: InboxEntry,
        override val activityTs: String,
    ) : InProgressItem {
        override val entryId: String = entry.id
    }

    data class StartedCatalogItem(
        val item: DiaryEntryItem,
        override val activityTs: String,
    ) : InProgressItem {
        override val entryId: String = item.entryId
    }
}

enum class AddSheetMode {
    WANT_TO_READ,
    SUBSCRIBE_FEED,
}

enum class DrawNoteDialogMode {
    FINISH_AND_RANK,
    ABANDON,
}

data class DrawNoteDialogState(
    val collectionId: String,
    val mode: DrawNoteDialogMode,
)

data class RankRoundUndoStep(
    val comparisonId: String,
    val previousRoundIndex: Int,
    val previousCluster: List<RankClusterCandidate>,
    val previousJudgedClusters: List<Set<String>>,
    val previousExcludedOpponents: Set<String> = emptySet(),
    val previousTargetClusterSize: Int = EpRankingEngine.MAX_K_DEFAULT,
    val previousLoadedMaxK: Int = EpRankingEngine.MAX_K_DEFAULT,
)

data class ActiveRankSessionUiState(
    val collectionIdOrSlug: String,
    val collectionTitle: String,
    val scopeCollectionId: String? = null,
    val focusEntryId: String? = null,
    val roundIndex: Int = 0,
    val roundCap: Int = MAX_FOCUSED_RANK_ROUNDS,
    val skipCount: Int = 0,
    val targetClusterSize: Int = EpRankingEngine.MAX_K_DEFAULT,
    val loadedMaxK: Int = targetClusterSize,
    val collectionMemberCount: Int = EpRankingEngine.MAX_K_DEFAULT,
    val cluster: List<RankClusterCandidate> = emptyList(),
    val judgedClusters: List<Set<String>> = emptyList(),
    val skippedOpponents: Set<String> = emptySet(),
    val skippedClusters: List<Set<String>> = emptyList(),
    val excludedOpponents: Set<String> = emptySet(),
    val history: List<RankRoundUndoStep> = emptyList(),
    val settlement: RankSettlementSummary? = null,
    val provisionalRank: ProvisionalFocusRank? = null,
    val inlineNotice: String? = null,
    val inlineNoticeSequence: Long = 0L,
)

internal fun ActiveRankSessionUiState.maxSelectableClusterSize(): Int =
    collectionMemberCount.coerceAtLeast(cluster.size).coerceAtMost(EpRankingEngine.MAX_K_DEFAULT)

sealed interface UndoActionKind {
    data class RestoreEntryArchive(
        val itemId: String,
        val previousStatus: ItemStatus,
        val previousReadAt: String? = null,
        val wasFinished: Boolean = false,
        val previousProgress: Double = 0.0,
    ) : UndoActionKind

    data class RestoreBatchArchive(val batchSnapshots: List<ArchiveStateSnapshot>) : UndoActionKind

    data class RestoreCollectionEntry(
        val collectionId: String,
        val entryId: String,
        val label: String,
        val collectionIds: List<String> = listOf(collectionId),
    ) : UndoActionKind

    data class UndoMoveCollectionEntry(
        val fromCollectionId: String,
        val fromCollectionTitle: String,
        val toCollectionId: String,
        val entryId: String,
        val removeFromTargetOnUndo: Boolean,
    ) : UndoActionKind

    data class RestoreQueueItem(
        val entryId: String,
        val previousIndex: Int,
    ) : UndoActionKind

    data class RestoreAudioQueue(val previousEntryIds: List<String>) : UndoActionKind

    data class RestoreOfflineCache(val entryId: String) : UndoActionKind

    data class RestoreBoardDismiss(
        val boardId: String,
        val externalId: String,
        val itemUrl: String? = null,
    ) : UndoActionKind

    data class RestoreEntryStar(val entryId: String) : UndoActionKind

    data class UndoQuickSkip(val logId: String) : UndoActionKind

    data class RestoreBottomNavTabs(val previousTabs: List<AppTab>) : UndoActionKind
}

data class UndoActionEvent(
    val message: String,
    val kind: UndoActionKind,
) {
    val itemId: String?
        get() =
            when (kind) {
                is UndoActionKind.RestoreEntryArchive -> kind.itemId
                is UndoActionKind.RestoreBatchArchive -> kind.batchSnapshots.firstOrNull()?.itemId
                is UndoActionKind.RestoreCollectionEntry -> kind.entryId
                is UndoActionKind.UndoMoveCollectionEntry -> kind.entryId
                is UndoActionKind.RestoreQueueItem -> kind.entryId
                is UndoActionKind.RestoreAudioQueue -> kind.previousEntryIds.firstOrNull()
                is UndoActionKind.RestoreOfflineCache -> kind.entryId
                is UndoActionKind.RestoreBoardDismiss -> kind.externalId
                is UndoActionKind.RestoreEntryStar -> kind.entryId
                is UndoActionKind.UndoQuickSkip -> kind.logId
                is UndoActionKind.RestoreBottomNavTabs -> null
            }
}

data class MainUiState(
    val activeTab: AppTab = AppTab.HOME,
    val activeFilter: InboxFilter = InboxFilter.UNREAD,
    val activeFormatFilter: InboxFormatFilter = InboxFormatFilter.ALL,
    val isSearchOpen: Boolean = false,
    val searchQuery: String = "",
    val selectedTag: String? = null,
    val selectedFeedId: String? = null,
    val scopeOriginTab: AppTab? = null,
    val selectedReaderEntryId: String? = null,
    val readerContent: ReaderItemContent? = null,
    val activePlayerNotesContent: ReaderItemContent? = null,
    val hydratingEntryIds: Set<String> = emptySet(),
    val readerContentResetSeq: Long = 0L,
    val inFlightOfflineEntryIds: Set<String> = emptySet(),
    val refreshingFeedIds: Set<String> = emptySet(),
    val backfillingFeedId: String? = null,
    val feedBackfillCursors: Map<String, YoutubeBackfillCursor> = emptyMap(),
    val enrichingCatalogEntryIds: Set<String> = emptySet(),
    val activeModal: ActiveModalSheet? = null,
    val contextSheetEntryId: String? = activeModal.entryContextId,
    val feedContextSheetId: String? = activeModal.feedContextId,
    val isAddSheetOpen: Boolean = activeModal.addUrlOrFeed != null,
    val prefilledShareUrl: String = activeModal.addUrlOrFeed?.prefilledUrl.orEmpty(),
    val prefilledShareTitle: String = activeModal.addUrlOrFeed?.prefilledTitle.orEmpty(),
    val prefilledShareIsFeed: Boolean = activeModal.addUrlOrFeed?.preferSubscribeFeed == true,
    val isInitialLoading: Boolean = false,
    val isSyncing: Boolean = false,
    val isManualRefreshing: Boolean = false,
    val syncStatus: SyncStatusState = SyncStatusState(),
    val visibleEntries: List<InboxEntry> = emptyList(),
    val unscopedInboxEntries: List<InboxEntry> =
        if (selectedFeedId == null && selectedTag == null) visibleEntries else emptyList(),
    val entriesByFeedId: Map<String, List<InboxEntry>> = emptyMap(),
    val entriesByTag: Map<String, List<InboxEntry>> = emptyMap(),
    val hasPrecomputedBuckets: Boolean = false,
    val searchResults: List<InboxEntry> = emptyList(),
    val workspaceSearch: WorkspaceSearchResult = WorkspaceSearchResult(),
    val allEntries: List<InboxEntry> = emptyList(),
    val entryById: Map<String, InboxEntry> = allEntries.associateBy { it.id },
    val readableEntryIds: Set<String> = entryById.keys,
    val feeds: List<FeedItem> = emptyList(),
    val tags: List<TagItem> = emptyList(),
    val boards: List<BoardSummary> = emptyList(),
    val boardItemsByBoardId: Map<String, List<BoardItemView>> = emptyMap(),
    val selectedBoardId: String? = null,
    val boardStreamFilter: BoardStreamFilter = BoardStreamFilter.ACTIVE,
    val boardFilterQuery: String = "",
    val isAddBoardSheetOpen: Boolean = activeModal.isAddBoardOpen,
    val editBoardSheetId: String? = activeModal.editBoardId,
    val boardContextSheetTarget: BoardStoryContextTarget? = activeModal.boardContextTarget,
    val creatingBoardKeys: Set<String> = emptySet(),
    val refreshingBoardIds: Set<String> = emptySet(),
    val boardPaginationByBoardId: Map<String, BoardPaginationState> = emptyMap(),
    val selectedBoardReaderBoardId: String? = null,
    val selectedBoardReaderExternalId: String? = null,
    val boardReaderState: BoardReaderUiState? = null,
    val retainedBoardReader: RetainedBoardReaderEntry? = null,
    val activePeers: List<PeerNodeDto> = emptyList(),
    val localNetworkTier: NetworkTier = NetworkTier.WIFI,
    val settings: Settings = Settings(),
    val hasBearerToken: Boolean = settings.bearerToken.isNotBlank(),
    val audioQueueEntryIds: List<String> = emptyList(),
    val queueEntries: List<InboxEntry> = computeQueueEntries(allEntries, audioQueueEntryIds),
    val activeFeeds: List<FeedItem> = computeActiveFeeds(feeds),
    val archivedFeeds: List<FeedItem> = computeArchivedFeeds(feeds),
    val starredEntries: List<InboxEntry> = computeStarredEntries(allEntries),
    val offlineEntries: List<InboxEntry> = computeOfflineEntries(allEntries),
    val offlineBytesByEntryId: Map<String, Long> = emptyMap(),
    val totalOfflineCacheBytes: Long = 0L,
    val catalog: CatalogSnapshot = CatalogSnapshot(),
    val inProgressItems: List<InProgressItem> =
        computeInProgressItems(allEntries, catalog.activeStartedEntries),
    val diary: DiaryUiState = DiaryUiState(),
    val catalogDetailLogs: EntryDiaryLogsResult? = null,
    val activeCollection: CatalogCollectionUiState = CatalogCollectionUiState(),
    val starredCollection: CatalogCollectionUiState = CatalogCollectionUiState(),
    val activeWantQueue: CatalogCollectionUiState = CatalogCollectionUiState(),
    val catalogDetail: CatalogEntryDetailResult? = null,
    val catalogDetailParsedMetadata: CatalogDetailParsedMetadata? = null,
    val catalogEntryContextMembership: CatalogEntryContextMembership? = null,
    val editingCatalogEntry: CatalogEntryItem? = null,
    val catalogBrowseSearch: CatalogSearchPageResult = CatalogSearchPageResult(),
    val resolvingMusicEntryId: String? = null,
    val selectedCatalogCollectionId: String? = null,
    val selectedWantCollectionId: String? = null,
    val catalogEntryContextTarget: CatalogEntryContextTarget? =
        activeModal.catalogEntryContextTarget,
    val catalogDetailEntryId: String? = activeModal.catalogDetailEntryId,
    val catalogDetailStack: List<String> =
        if (activeModal is ActiveModalSheet.CatalogDetail) {
            activeModal.entryStack
        } else {
            listOfNotNull(catalogDetailEntryId)
        },
    val editingCatalogEntryId: String? = activeModal.editingCatalogEntryId,
    val isQuickLogSheetOpen: Boolean = activeModal.quickLog != null,
    val quickLogDefaultWant: Boolean = activeModal.quickLog?.defaultWant ?: false,
    val quickLogTargetCollectionId: String? = activeModal.quickLog?.targetCollectionId,
    val quickLogTargetCollectionTitle: String? = activeModal.quickLog?.targetCollectionTitle,
    val quickLogPrefillKind: EntryKind? = activeModal.quickLog?.prefillKind,
    val quickLogPrefillTitle: String = activeModal.quickLog?.prefillTitle.orEmpty(),
    val quickLogPrefillCreators: String = activeModal.quickLog?.prefillCreators.orEmpty(),
    val quickLogPrefillReleaseYear: Int? = activeModal.quickLog?.prefillReleaseYear,
    val quickLogExistingEntryId: String? = activeModal.quickLog?.existingEntryId,
    val drawNoteDialog: DrawNoteDialogState? = activeModal.drawNoteDialog,
    val rankSession: ActiveRankSessionUiState? = null,
    val isPlayerFullscreenOpen: Boolean = false,
    val isPlayerSpeedSheetOpen: Boolean = activeModal.isPlayerSpeedOpen,
    val activePlayerDrawerTab: PlayerDrawerTab? = activeModal.playerDrawerTab,
    val navBackStack: List<RocheNavKey> = listOf(RocheNavKey.Tab(AppTab.HOME)),
    val undoEvent: UndoActionEvent? = null,
    val statusBanner: String? = null,
    val messageSequence: Long = 0L,
) {
    val enabledGenerators: List<CollectionGeneratorState>
        get() = catalog.generators.filter { it.enabled }

    val activeCollectionDraws: List<CollectionGeneratorState>
        get() = if (settings.showCollectionDrawsOnHome) enabledGenerators else emptyList()

    val activeReaderEntry: InboxEntry?
        get() {
            val id = selectedReaderEntryId ?: return null
            val base = entryById[id] ?: return null
            val full =
                readerContent?.takeIf { it.itemId == base.id }
                    ?: activePlayerNotesContent?.takeIf { it.itemId == base.id }
            return base.mergeReaderContent(full)
        }

    val contextSheetEntry: InboxEntry?
        get() = contextSheetEntryId?.let { entryById[it] }

    val contextSheetFeed: FeedItem?
        get() = feeds.firstOrNull { it.id == feedContextSheetId }

    val activeBoard: BoardSummary?
        get() = boards.firstOrNull { it.id == selectedBoardId } ?: boards.firstOrNull()

    val activeBoardId: String?
        get() = activeBoard?.id

    val editBoardSheetBoard: BoardSummary?
        get() = editBoardSheetId?.let { id -> boards.firstOrNull { it.id == id } }

    val selectedFeedTitle: String?
        get() = feeds.firstOrNull { it.id == selectedFeedId }?.title

    val isReaderHydrating: Boolean
        get() = selectedReaderEntryId != null && selectedReaderEntryId in hydratingEntryIds

    val hasOpenModalSheet: Boolean
        get() =
            activeModal != null ||
                contextSheetEntryId != null ||
                feedContextSheetId != null ||
                isAddSheetOpen ||
                isAddBoardSheetOpen ||
                editBoardSheetId != null ||
                boardContextSheetTarget != null ||
                catalogEntryContextTarget != null ||
                drawNoteDialog != null ||
                rankSession != null ||
                catalogDetailEntryId != null ||
                editingCatalogEntryId != null ||
                isQuickLogSheetOpen ||
                isPlayerSpeedSheetOpen ||
                activePlayerDrawerTab != null
}

fun MainUiState.isUnpinnedDestination(tab: AppTab): Boolean =
    tab != AppTab.HOME && tab !in AppTab.normalizeBottomTabs(settings.bottomNavTabs)

fun MainUiState.entriesForScope(feedId: String?, tag: String?): List<InboxEntry> =
    when {
        tag != null -> resolveScopedTagEntries(tag)
        feedId != null -> resolveScopedFeedEntries(feedId)
        else -> resolveUnscopedFallbackEntries()
    }

private fun MainUiState.resolveScopedTagEntries(tag: String): List<InboxEntry> {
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

private fun MainUiState.resolveScopedFeedEntries(feedId: String): List<InboxEntry> {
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

private fun MainUiState.resolveUnscopedFallbackEntries(): List<InboxEntry> {
    if (hasPrecomputedBuckets) return unscopedInboxEntries
    if (unscopedInboxEntries.isNotEmpty()) return unscopedInboxEntries
    return if (selectedFeedId == null && selectedTag == null && visibleEntries.isNotEmpty()) {
        visibleEntries
    } else {
        buildInboxScopeBuckets(allEntries, activeFilter, activeFormatFilter).unscopedEntries
    }
}

fun MainUiState.resolveActivePlayerEntry(activeAudioEntryId: String?): InboxEntry? {
    val activeId = activeAudioEntryId ?: return null
    val base = entryById[activeId] ?: return null
    val full =
        activePlayerNotesContent?.takeIf { it.itemId == base.id }
            ?: readerContent?.takeIf { it.itemId == base.id }
    return base.mergeReaderContent(full)
}

fun MainUiState.resolveActivePlayerFeed(activeAudioEntryId: String?): FeedItem? =
    resolveActivePlayerEntry(activeAudioEntryId)?.feedId?.let { fid ->
        feeds.firstOrNull { it.id == fid }
    }

fun MainUiState.resolveNextQueuedAudioEntry(activeAudioEntryId: String?): InboxEntry? =
    findNextQueuedAudioEntry(
        entries = allEntries,
        queueItemIds = audioQueueEntryIds,
        excludeEntryId = activeAudioEntryId,
    )

fun MainUiState.isEntryInQueue(entryId: String): Boolean = entryId in catalog.wantEntryIds

fun MainUiState.isEntryInAudioUpNext(entryId: String): Boolean = entryId in audioQueueEntryIds

enum class ConfigSaveFeedback {
    SHOW_BANNER,
    SILENT,
}

internal enum class SyncErrorPolicy {
    SHOW_BANNER,
    SILENT,
}

sealed interface MainAction {
    sealed interface Ui : MainAction

    sealed interface NavigationUi : Ui

    sealed interface OverlayUi : Ui

    sealed interface PlayerChromeUi : Ui

    sealed interface CatalogUi : Ui

    sealed interface BoardUi : Ui

    sealed interface Mutation : MainAction

    sealed interface InboxReaderMutation : Mutation

    sealed interface EntryMutation : InboxReaderMutation

    sealed interface PlaybackMutation : InboxReaderMutation

    sealed interface QueueFeedAudioMutation : InboxReaderMutation

    sealed interface SyncFeedMutation : Mutation

    sealed interface FeedSyncAction : SyncFeedMutation

    sealed interface FeedManagementAction : FeedSyncAction

    sealed interface SyncTriggerAction : FeedSyncAction

    sealed interface SettingsServerAction : SyncFeedMutation

    sealed interface CatalogMutation : Mutation

    sealed interface BoardMutation : Mutation

    sealed interface CastMutation : Mutation

    data class SelectTab(val tab: AppTab) : NavigationUi

    data class OpenSettingsSubpage(val page: SettingsNavKey) : NavigationUi

    data object CloseSettingsSubpage : NavigationUi

    data object ResetSettingsToHub : NavigationUi

    data class SelectFilter(val filter: InboxFilter) : NavigationUi

    data class SelectInboxFormatFilter(val formatFilter: InboxFormatFilter) : NavigationUi

    data class FilterByTag(val tagName: String?) : NavigationUi

    data class FilterByFeed(val feedId: String?) : NavigationUi

    data object NavigateBackFromScope : NavigationUi

    data object OpenSearch : OverlayUi

    data object CloseSearch : OverlayUi

    data class UpdateSearchQuery(val query: String) : OverlayUi

    data class OpenReader(
        val entryId: String,
        val forceArticleView: Boolean = false,
    ) : OverlayUi

    data object CloseReader : OverlayUi

    data class OpenContextSheet(val entryId: String) : OverlayUi

    data object CloseContextSheet : OverlayUi

    data class OpenFeedContextSheet(val feedId: String) : OverlayUi

    data object CloseFeedContextSheet : OverlayUi

    data class OpenAddSheet(
        val prefilledUrl: String = "",
        val prefilledTitle: String = "",
        val preferSubscribeFeed: Boolean = false,
    ) : OverlayUi

    data object CloseAddSheet : OverlayUi

    data object OpenCastPicker : OverlayUi

    data object CloseCastPicker : OverlayUi

    data object OpenSmartTubeRemote : OverlayUi

    data object CloseSmartTubeRemote : OverlayUi

    data object DismissMessages : OverlayUi

    data object OpenFullscreenPlayer : PlayerChromeUi

    data object CloseFullscreenPlayer : PlayerChromeUi

    data class SetPlayerSpeedSheetOpen(val open: Boolean) : PlayerChromeUi

    data class SelectPlayerDrawerTab(val tab: PlayerDrawerTab?) : PlayerChromeUi

    data class PlayAudioEntry(
        val entryId: String,
        val openFullscreen: Boolean = true,
    ) : PlaybackMutation

    data object TogglePlayPause : PlaybackMutation

    data class SeekPlayerToFraction(val fraction: Float) : PlaybackMutation

    data class SeekPlayerToMs(val positionMs: Long) : PlaybackMutation

    data class SkipPlayerBySeconds(val deltaSeconds: Int) : PlaybackMutation

    data object SkipToNextQueuedAudio : PlaybackMutation

    data object DismissMiniPlayer : PlaybackMutation

    data class SetPlaybackSpeed(
        val speed: Float,
        val applyToCurrentPodcast: Boolean? = null,
    ) : PlaybackMutation

    data class SetRememberPodcastSpeed(
        val feedId: String,
        val enabled: Boolean,
    ) : PlaybackMutation

    data class SetSkipSilence(val enabled: Boolean) : PlaybackMutation

    data class SetSmartRewind(val enabled: Boolean) : PlaybackMutation

    data class SetSleepTimerMinutes(val minutes: Int?) : PlaybackMutation

    data class SetFeedAutoDownload(
        val feedId: String,
        val enabled: Boolean,
    ) : QueueFeedAudioMutation

    data class SetFeedPlaybackSpeed(
        val feedId: String,
        val speed: Float?,
    ) : QueueFeedAudioMutation

    data class ToggleQueueMembership(val entryId: String) : QueueFeedAudioMutation

    data class AddToQueue(
        val entryId: String,
        val playNext: Boolean = false,
    ) : QueueFeedAudioMutation

    data class RemoveFromQueue(val entryId: String) : QueueFeedAudioMutation

    data class MoveQueueItemUp(val entryId: String) : QueueFeedAudioMutation

    data class MoveQueueItemToTop(val entryId: String) : QueueFeedAudioMutation

    data class MoveQueueItemToEnd(val entryId: String) : QueueFeedAudioMutation

    data class ReorderQueue(val orderedEntryIds: List<String>) : QueueFeedAudioMutation

    data object ClearAudioQueue : QueueFeedAudioMutation

    data class ToggleArchive(
        val entry: InboxEntry,
        val liveReadProgress: Double? = null,
    ) : EntryMutation

    data object UndoLastArchive : EntryMutation

    data object ArchiveVisibleEntries : EntryMutation

    data class ImportOpml(val opmlXml: String) : FeedManagementAction

    data class ToggleStar(val entryId: String) : EntryMutation

    data class ToggleReadState(val entryId: String) : EntryMutation

    data class ToggleOfflineCache(val entryId: String) : EntryMutation

    data class CacheEntryOffline(val entryId: String) : EntryMutation

    data class FetchFullArticle(val entryId: String) : EntryMutation

    data object EvictPlayedOfflineEntries : EntryMutation

    data class ToggleTagOnEntry(val entryId: String, val tagName: String) : EntryMutation

    data class UpdateReadProgress(val entryId: String, val progress: Double) : EntryMutation

    data class SaveUrlOrFeed(
        val url: String,
        val titleOverride: String?,
        val tagCsv: String,
        val mode: AddSheetMode? = null,
        val feedType: FeedType? = null,
    ) : EntryMutation

    data class RefreshFeed(val feedId: String) : FeedManagementAction

    data class BackfillYoutubeFeed(
        val feedId: String,
        val silent: Boolean = false,
    ) : FeedManagementAction

    data class RenameFeed(val feedId: String, val newTitle: String) : FeedManagementAction

    data class UpdateFeedUrl(val feedId: String, val newUrl: String) : FeedManagementAction

    data class SetFeedType(val feedId: String, val feedType: FeedType) : FeedManagementAction

    data class SetFeedIncludeShorts(
        val feedId: String,
        val includeShorts: Boolean,
    ) : FeedManagementAction

    data class SetFeedFetchFullContent(
        val feedId: String,
        val fetchFullContent: Boolean,
    ) : FeedManagementAction

    data class UpdatePodcastFeedSettings(
        val feedId: String,
        val settings: PodcastFeedSettings,
        val statusMessage: String? = null,
    ) : FeedManagementAction

    data class ApplyTagToFeed(val feedId: String, val tagName: String) : FeedManagementAction

    data class ArchiveFeedUnread(val feedId: String) : FeedManagementAction

    data class ToggleFeedArchive(val feedId: String) : FeedManagementAction

    data class DeleteFeed(val feedId: String) : FeedManagementAction

    data class DeleteEntry(val entryId: String) : EntryMutation

    data object SyncNow : SyncTriggerAction

    data object ManualRefresh : SyncTriggerAction

    data object PollFeedsOnDeviceNow : SyncTriggerAction

    data class SyncWithServerConfig(
        val serverUrl: String,
        val bearerToken: String? = null,
    ) : SyncTriggerAction

    data object StartupSyncIfConfigured : SyncTriggerAction

    data class SetThemeMode(val mode: ThemeMode) : SettingsServerAction

    data class SetHeadlineFont(val font: HeadlineFont) : SettingsServerAction

    data class SetUltraDenseRows(val enabled: Boolean) : SettingsServerAction

    data class SetReaderFontScale(val scale: Float) : SettingsServerAction

    data class SetSwipeToArchive(val enabled: Boolean) : SettingsServerAction

    data class SetShowCollectionDrawsOnHome(val enabled: Boolean) : SettingsServerAction

    data class SetBottomNavSlot(val slotIndex: Int, val tab: AppTab) : SettingsServerAction

    data object ResetBottomNavTabs : SettingsServerAction

    data class OpenCatalogCollection(val collectionId: String? = null) : CatalogUi

    data class OpenWantQueue(val collectionId: String? = null) : CatalogUi

    data class SelectCatalogCollection(val collectionId: String?) : CatalogUi

    data class SelectWantCollection(val collectionId: String) : CatalogUi

    data class SetDiaryStatusFilter(val status: ConsumptionStatus?) : CatalogUi

    data class SetDiaryYearFilter(val year: String?) : CatalogUi

    data class SetDiaryKindFilter(val kindFilter: DiaryKindFilter) : CatalogUi

    data object LoadMoreDiary : CatalogUi

    data object LoadMoreCatalogDetailLogs : CatalogUi

    data class SetCatalogCollectionStatusFilter(
        val collectionId: String?,
        val status: ListStatusFilter?,
    ) : CatalogUi

    data class SetCatalogCollectionTierFilter(
        val collectionId: String?,
        val tier: Char?,
    ) : CatalogUi

    data class SetCatalogCollectionKindFilter(
        val collectionId: String?,
        val kind: EntryKind?,
    ) : CatalogUi

    data object LoadMoreCatalogCollection : CatalogUi

    data class SetStarredKindFilter(
        val kind: EntryKind?,
        val filterKey: String? = null,
        val kinds: Set<EntryKind> = emptySet(),
    ) : CatalogUi

    data object LoadMoreStarredCollection : CatalogUi

    data object LoadMoreCatalogSearch : CatalogUi

    data class OpenCatalogDetailSheet(val entryId: String) : CatalogUi

    data object PopCatalogDetailSheet : CatalogUi

    data object CloseCatalogDetailSheet : CatalogUi

    data class OpenCatalogEntryContextSheet(val target: CatalogEntryContextTarget) : CatalogUi

    data object CloseCatalogEntryContextSheet : CatalogUi

    data class OpenEditEntrySheet(val entryId: String) : CatalogUi

    data object CloseEditEntrySheet : CatalogUi

    data class LaunchCollectionDraw(val draw: CollectionDrawSnapshot) : CatalogUi

    data class EnrichAndLaunchMusicDraw(val draw: CollectionDrawSnapshot) : CatalogUi

    data class PlayMusicTrack(val track: MusicTrackLaunchRequest) : CatalogUi

    data class OpenQuickLogSheet(
        val defaultToWant: Boolean = false,
        val targetCollectionId: String? = null,
        val targetCollectionTitle: String? = null,
        val prefillKind: EntryKind? = null,
        val prefillTitle: String = "",
        val prefillCreators: String = "",
        val prefillReleaseYear: Int? = null,
        val existingEntryId: String? = null,
    ) : CatalogUi

    data object CloseQuickLogSheet : CatalogUi

    data class OpenDrawNoteDialog(
        val collectionId: String,
        val mode: DrawNoteDialogMode,
    ) : CatalogUi

    data object CloseDrawNoteDialog : CatalogUi

    data object CloseRankSession : CatalogUi

    data object DismissRankInlineNotice : CatalogUi

    data class SetCollectionGeneratorEnabled(
        val collectionIdOrSlug: String,
        val enabled: Boolean,
    ) : CatalogMutation

    data class ConfirmFinishDraw(
        val collectionId: String,
        val notes: String,
    ) : CatalogMutation

    data class ConfirmAbandonDraw(
        val collectionId: String,
        val notes: String,
    ) : CatalogMutation

    data class StartRankingSession(
        val collectionIdOrSlug: String,
        val focusEntryId: String? = null,
    ) : CatalogMutation

    data class SubmitRankCluster(
        val ordering: List<List<String>>,
        val excludedEntryIds: Set<String> = emptySet(),
    ) : CatalogMutation

    data class SetRankClusterSize(
        val clusterSize: Int,
        val reloadCluster: Boolean = false,
        val manualExcludedIds: Set<String> = emptySet(),
    ) : CatalogMutation

    data class SkipRankCluster(
        val activeEntryIds: List<String> = emptyList(),
        val manualExcludedIds: Set<String> = emptySet(),
    ) : CatalogMutation

    data object UndoLastRankRound : CatalogMutation

    data object FinishRankEarly : CatalogMutation

    data object KeepRefiningRank : CatalogMutation

    data class UpdateConsumptionLog(
        val logId: String,
        val status: ConsumptionStatus? = null,
        val notes: String? = null,
        val clearNotes: Boolean = false,
        val tsIso: String? = null,
    ) : CatalogMutation

    data class DeleteConsumptionLog(val logId: String) : CatalogMutation

    data class ToggleCatalogStar(val entryId: String) : CatalogMutation

    data class ToggleCatalogWant(val entryId: String) : CatalogMutation

    data class ToggleWantToRead(val entryId: String) : CatalogMutation

    data class SkipStartedEntry(val entryId: String) : CatalogMutation

    data class AddCatalogEntryToList(
        val collectionId: String,
        val entryId: String,
    ) : CatalogMutation

    data class MoveCatalogEntryToList(
        val fromCollectionId: String,
        val toCollectionId: String,
        val entryId: String,
    ) : CatalogMutation

    data class CreateCustomListWithEntry(
        val title: String,
        val entryId: String,
        val moveFromCollectionId: String? = null,
    ) : CatalogMutation

    data class RefreshCatalogEntryMetadata(val entryId: String) : CatalogMutation

    data class UpdateCatalogEntry(
        val entryId: String,
        val input: UpdateCatalogEntryInput,
    ) : CatalogMutation

    data class MarkFeedEntryFinished(
        val entryId: String,
        val rankImmediately: Boolean = false,
    ) : CatalogMutation

    data class UnfinishFeedEntry(val entryId: String) : CatalogMutation

    data class SubmitQuickLog(
        val kind: EntryKind,
        val title: String,
        val creatorsCsv: String,
        val releaseYear: Int?,
        val status: ConsumptionStatus,
        val notes: String,
        val addToWant: Boolean,
        val rankAfterLog: Boolean,
        val targetCollectionId: String? = null,
        val addToListOnly: Boolean = false,
        val existingEntryId: String? = null,
        val thumbnailUrl: String? = null,
        val identifiers: List<EntryIdentifierDto> = emptyList(),
    ) : CatalogMutation

    data class CreateCustomCatalogList(val title: String) : CatalogMutation

    data class RenameCustomCatalogList(val collectionId: String, val title: String) :
        CatalogMutation

    data class DeleteCustomCatalogList(val collectionId: String) : CatalogMutation

    data class CompleteWantEntry(
        val entryId: String,
        val rankImmediately: Boolean = true,
    ) : CatalogMutation

    data class RemoveWantEntry(
        val collectionId: String,
        val entryId: String,
    ) : CatalogMutation

    data class UpdateServerConfig(
        val serverUrl: String,
        val bearerToken: String? = null,
        val feedback: ConfigSaveFeedback = ConfigSaveFeedback.SHOW_BANNER,
    ) : SettingsServerAction

    data object DisconnectServer : SettingsServerAction

    data class PairWithServer(
        val serverUrl: String,
        val pairingCode: String,
        val deviceName: String = "Roche Android",
    ) : SettingsServerAction

    data object DiscoverServer : SettingsServerAction

    data class SelectBoard(val boardId: String) : BoardUi

    data class SelectBoardStreamFilter(val filter: BoardStreamFilter) : BoardUi

    data class UpdateBoardFilterQuery(val query: String) : BoardUi

    data object OpenAddBoardSheet : BoardUi

    data object CloseAddBoardSheet : BoardUi

    data class OpenEditBoardSheet(val boardId: String) : BoardUi

    data object CloseEditBoardSheet : BoardUi

    data class OpenBoardStoryContextSheet(
        val boardId: String,
        val externalId: String,
        val item: BoardItemView,
    ) : BoardUi

    data object CloseBoardStoryContextSheet : BoardUi

    data class OpenBoardReader(
        val boardId: String,
        val externalId: String,
        val item: BoardItemView? = null,
    ) : BoardUi

    data object CloseBoardReader : BoardUi

    data class CreateBoard(
        val adapterType: BoardAdapterType = BoardAdapterType.HACKER_NEWS,
        val sectionOrUrl: String,
        val title: String? = null,
        val pollInterval: Int = DEFAULT_BOARD_POLL_INTERVAL_MINUTES,
    ) : BoardMutation

    data class UpdateBoard(
        val boardId: String,
        val title: String? = null,
        val pollInterval: Int? = null,
        val isActive: Boolean? = null,
        val orderMode: BoardOrderMode? = null,
    ) : BoardMutation

    data class DeleteBoard(val boardId: String) : BoardMutation

    data class RefreshBoard(val boardId: String) : BoardMutation

    data object RefreshAllBoards : BoardMutation

    data class LoadMoreBoardItems(val boardId: String) : BoardMutation

    data class MarkBoardItemSeen(val boardId: String, val externalId: String) : BoardMutation

    data class DismissBoardItem(
        val boardId: String,
        val externalId: String,
        val title: String,
        val closeReaderIfOpen: Boolean = false,
        val itemUrl: String? = null,
    ) : BoardMutation

    data class UndismissBoardItem(
        val boardId: String,
        val externalId: String,
        val itemUrl: String? = null,
    ) : BoardMutation

    data class ToggleBoardItemStar(
        val boardId: String,
        val externalId: String,
        val item: BoardItemView? = null,
        val extractedHtml: String? = null,
    ) : BoardMutation

    data class ToggleBoardItemQueue(
        val boardId: String,
        val externalId: String,
        val item: BoardItemView? = null,
        val extractedHtml: String? = null,
    ) : BoardMutation

    data class FinishBoardItem(
        val boardId: String,
        val externalId: String,
        val item: BoardItemView? = null,
        val extractedHtml: String? = null,
        val silent: Boolean = false,
        val rankImmediately: Boolean = false,
    ) : BoardMutation

    data class UnfinishBoardItem(
        val boardId: String,
        val externalId: String,
        val entryId: String,
    ) : BoardMutation

    data class PromoteBoardItemToList(
        val boardId: String,
        val externalId: String,
        val listId: String,
        val listTitle: String,
        val item: BoardItemView? = null,
        val extractedHtml: String? = null,
    ) : BoardMutation

    data class RetryLoadBoardReader(
        val boardId: String,
        val externalId: String,
        val item: BoardItemView? = null,
    ) : BoardMutation

    data object StartCastDiscovery : CastMutation

    data object StopCastDiscovery : CastMutation

    data object RestartCastDiscovery : CastMutation

    data class SelectCastRoute(val routeId: String) : CastMutation

    data object DisconnectCast : CastMutation

    data class SetCastVolume(val volume: Float) : CastMutation

    data class PairSmartTube(val code: String, val name: String? = null) : CastMutation

    data class ConnectSmartTube(val deviceId: String) : CastMutation

    data object DisconnectSmartTube : CastMutation

    data class RemoveSmartTubeDevice(val deviceId: String) : CastMutation

    data object RefreshSmartTubeAvailability : CastMutation

    data class OpenVideo(
        val entryId: String? = null,
        val url: String,
        val title: String = "",
        val channel: String? = null,
        val readProgress: Double = 0.0,
        val durationSeconds: Long? = null,
    ) : CastMutation

    data class QueueVideoOnSmartTube(
        val url: String,
        val title: String = "",
    ) : CastMutation

    data object SmartTubeTogglePlayPause : CastMutation

    data class SmartTubeSeekTo(val seconds: Double) : CastMutation

    data class SmartTubeSeekBy(val deltaSeconds: Double) : CastMutation

    data object SmartTubeStop : CastMutation

    data class SmartTubeSetVolume(val volume: Int) : CastMutation
}

internal data class TransientUiState(
    val activeFilter: InboxFilter = InboxFilter.UNREAD,
    val activeFormatFilter: InboxFormatFilter = InboxFormatFilter.ALL,
    val optimisticFavorites: Map<String, Boolean> = emptyMap(),
    val refreshingFeedIds: Set<String> = emptySet(),
    val backfillingFeedId: String? = null,
    val feedBackfillCursors: Map<String, YoutubeBackfillCursor> = emptyMap(),
    val enrichingCatalogEntryIds: Set<String> = emptySet(),
    val isSyncing: Boolean = false,
    val selectedCatalogCollectionId: String? = null,
    val selectedWantCollectionId: String? = null,
    val activeModal: ActiveModalSheet? = null,
    val localNetworkTier: NetworkTier = NetworkTier.WIFI,
    val undoEvent: UndoActionEvent? = null,
    val statusBanner: String? = null,
    val messageSequence: Long = 0L,
) {
    val catalogDetailStack: List<String>
        get() = activeModal.catalogDetailStack

    val catalogDetailEntryId: String?
        get() = activeModal.catalogDetailEntryId

    val editingCatalogEntryId: String?
        get() = activeModal.editingCatalogEntryId

    val catalogEntryContextEntryId: String?
        get() = activeModal.catalogEntryContextEntryId
}

internal data class FeatureUiSlices(
    val reader: ReaderFeatureState = ReaderFeatureState(),
    val search: SearchFeatureState = SearchFeatureState(),
    val boards: BoardsFeatureState = BoardsFeatureState(),
    val rankSession: ActiveRankSessionUiState? = null,
)

internal data class MissingRestoredSelection(
    val readerId: String?,
    val feedId: String?,
    val boardId: String?,
    val boardReaderId: String?,
)

@Serializable
internal data class SavedNavigationUiState(
    val backStack: List<RocheNavKey> = emptyList(),
    val activeFilter: InboxFilter = InboxFilter.UNREAD,
    val activeFormatFilter: InboxFormatFilter = InboxFormatFilter.ALL,
    val searchQuery: String = "",
    val selectedCatalogCollectionId: String? = null,
    val selectedWantCollectionId: String? = null,
    val selectedBoardId: String? = null,
    val boardStreamFilter: BoardStreamFilter = BoardStreamFilter.ACTIVE,
    // Legacy fields preserved for backward-compatible deserialization of pre-Nav3 saved state.
    val activeTab: AppTab = AppTab.HOME,
    val isSearchOpen: Boolean = false,
    val selectedTag: String? = null,
    val selectedFeedId: String? = null,
    val scopeOriginTab: AppTab? = null,
    val selectedReaderEntryId: String? = null,
    val selectedBoardReaderBoardId: String? = null,
    val selectedBoardReaderExternalId: String? = null,
)

internal fun SavedNavigationUiState.resolveInitialBackStack(): List<RocheNavKey> =
    if (backStack.isNotEmpty()) {
        normalizeRocheBackStack(backStack.filterNot { it is RocheNavKey.FullscreenPlayer })
    } else {
        buildBackStackFromLegacyFields(
            activeTab = activeTab,
            selectedFeedId = selectedFeedId,
            selectedTag = selectedTag,
            scopeOriginTab = scopeOriginTab,
            isSearchOpen = isSearchOpen,
            selectedReaderEntryId = selectedReaderEntryId,
            selectedBoardReaderBoardId = selectedBoardReaderBoardId,
            selectedBoardReaderExternalId = selectedBoardReaderExternalId,
        )
    }

internal fun toSavedNavigationUiState(
    navBackStack: List<RocheNavKey>,
    local: TransientUiState,
    search: SearchFeatureState = SearchFeatureState(),
    boards: BoardsFeatureState = BoardsFeatureState(),
): SavedNavigationUiState =
    SavedNavigationUiState(
        backStack =
            normalizeRocheBackStack(navBackStack.filterNot { it is RocheNavKey.FullscreenPlayer }),
        activeFilter = local.activeFilter,
        activeFormatFilter = local.activeFormatFilter,
        searchQuery = search.searchQuery,
        selectedCatalogCollectionId = local.selectedCatalogCollectionId,
        selectedWantCollectionId = local.selectedWantCollectionId,
        selectedBoardId = boards.selectedBoardId,
        boardStreamFilter = boards.streamFilter,
    )

internal fun SavedNavigationUiState.toInitialTransientUiState(
    localNetworkTier: NetworkTier
): TransientUiState {
    val legacyFormat = InboxFormatFilter.fromLegacyInboxFilter(activeFilter)
    val normalizedFilter = if (legacyFormat != null) InboxFilter.UNREAD else activeFilter
    val normalizedFormat =
        if (activeFormatFilter != InboxFormatFilter.ALL) {
            activeFormatFilter
        } else {
            legacyFormat ?: InboxFormatFilter.ALL
        }
    return TransientUiState(
        activeFilter = normalizedFilter,
        activeFormatFilter = normalizedFormat,
        selectedCatalogCollectionId = selectedCatalogCollectionId,
        selectedWantCollectionId = selectedWantCollectionId,
        localNetworkTier = localNetworkTier,
    )
}

internal fun SavedNavigationUiState.toInitialSearchState(
    stack: List<RocheNavKey> = resolveInitialBackStack()
): SearchFeatureState =
    SearchFeatureState(isSearchOpen = stack.isSearchOpen, searchQuery = searchQuery)

internal fun SavedNavigationUiState.toInitialReaderState(
    stack: List<RocheNavKey> = resolveInitialBackStack()
): ReaderFeatureState {
    val readerId = stack.selectedReaderEntryId
    return ReaderFeatureState(
        selectedReaderEntryId = readerId,
        hydratingEntryIds = setOfNotNull(readerId),
    )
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

internal fun InboxEntry.mergeReaderContent(full: ReaderItemContent?): InboxEntry {
    if (full == null) return this
    val mergedHtml = pickLongerReaderText(full.contentHtml, contentHtml)
    val mergedText = pickLongerReaderText(full.contentText, contentText)
    return if (mergedHtml != contentHtml || mergedText != contentText) {
        copy(
            contentHtml = mergedHtml,
            contentText = mergedText,
        )
    } else {
        this
    }
}

internal fun pickLongerReaderText(first: String?, second: String?): String? {
    val a = first?.takeIf { it.isNotBlank() }
    val b = second?.takeIf { it.isNotBlank() }
    return when {
        a == null -> b
        b == null -> a
        a.length >= b.length -> a
        else -> b
    }
}

internal fun updateBottomNavSlot(
    current: List<AppTab>,
    slotIndex: Int,
    newTab: AppTab,
): List<AppTab> {
    val baseline = AppTab.normalizeBottomTabs(current)
    if (newTab !in AppTab.bottomTabCandidates || slotIndex !in baseline.indices) {
        return baseline
    }
    val normalized = baseline.toMutableList()
    val existingIndex = normalized.indexOf(newTab)
    val oldTab = normalized[slotIndex]
    normalized[slotIndex] = newTab
    if (existingIndex != -1 && existingIndex != slotIndex) {
        normalized[existingIndex] = oldTab
    }
    return if (AppTab.hasSettingsAccessTab(normalized)) {
        AppTab.normalizeBottomTabs(normalized)
    } else {
        baseline
    }
}

internal data class OnDemandCatalogUiState(
    val diary: DiaryUiState = DiaryUiState(),
    val catalogDetailLogs: EntryDiaryLogsResult? = null,
    val activeCollection: CatalogCollectionUiState = CatalogCollectionUiState(),
    val starredCollection: CatalogCollectionUiState = CatalogCollectionUiState(),
    val activeWantQueue: CatalogCollectionUiState = CatalogCollectionUiState(),
    val catalogDetail: CatalogEntryDetailResult? = null,
    val catalogDetailParsedMetadata: CatalogDetailParsedMetadata? = null,
    val catalogEntryContextMembership: CatalogEntryContextMembership? = null,
    val editingCatalogEntry: CatalogEntryItem? = null,
    val catalogBrowseSearch: CatalogSearchPageResult = CatalogSearchPageResult(),
)

@Suppress("LongMethod", "LongParameterList")
internal fun assembleMainUiState(
    snapshot: RepositorySnapshot,
    inboxDerived: InboxFeedsDerivedState,
    catalogProjections: CatalogProjections,
    searchProjection: SearchProjection,
    settings: Settings,
    local: TransientUiState,
    navBackStack: List<RocheNavKey> = listOf(RocheNavKey.Tab(AppTab.HOME)),
    features: FeatureUiSlices = FeatureUiSlices(),
    resolvingMusicEntryId: String?,
    onDemandCatalog: OnDemandCatalogUiState = OnDemandCatalogUiState(),
    inProgressItems: List<InProgressItem> =
        computeInProgressItems(
            inboxDerived.entryProjections.entries,
            catalogProjections.catalog.activeStartedEntries,
        ),
): MainUiState {
    val isSyncing = local.isSyncing || inboxDerived.isSyncActive
    val selectedFeedId = navBackStack.selectedFeedId
    val selectedTag = navBackStack.selectedTag
    val visible =
        inboxDerived.scopeBuckets.resolveVisible(
            selectedFeedId = selectedFeedId,
            selectedTag = selectedTag,
        )
    val modal = local.activeModal
    val addModal = modal.addUrlOrFeed
    val quickLog = modal.quickLog
    val reader = features.reader
    val search = features.search
    val boards = features.boards
    val boardReaderKey = navBackStack.selectedBoardReader
    val activeBoardReaderState =
        boards.readerState?.takeIf {
            boardReaderKey != null &&
                it.boardId == boardReaderKey.boardId &&
                it.externalId == boardReaderKey.externalId
        }
    return MainUiState(
        activeTab = navBackStack.activeTab,
        activeFilter = local.activeFilter,
        activeFormatFilter = local.activeFormatFilter,
        isSearchOpen = navBackStack.isSearchOpen,
        searchQuery = search.searchQuery,
        selectedTag = selectedTag,
        selectedFeedId = selectedFeedId,
        scopeOriginTab = navBackStack.scopeOriginTab,
        selectedReaderEntryId = navBackStack.selectedReaderEntryId,
        readerContent = reader.readerContent,
        activePlayerNotesContent = reader.activePlayerNotesContent,
        hydratingEntryIds = reader.activeHydratingIds,
        readerContentResetSeq = reader.contentResetSeq,
        inFlightOfflineEntryIds = inboxDerived.inFlightOfflineEntryIds,
        refreshingFeedIds = local.refreshingFeedIds,
        backfillingFeedId = local.backfillingFeedId,
        feedBackfillCursors = local.feedBackfillCursors,
        enrichingCatalogEntryIds = local.enrichingCatalogEntryIds,
        contextSheetEntryId = modal.entryContextId,
        feedContextSheetId = modal.feedContextId,
        isAddSheetOpen = addModal != null,
        prefilledShareUrl = addModal?.prefilledUrl.orEmpty(),
        prefilledShareTitle = addModal?.prefilledTitle.orEmpty(),
        prefilledShareIsFeed = addModal?.preferSubscribeFeed == true,
        isInitialLoading = false,
        isSyncing = isSyncing,
        isManualRefreshing = inboxDerived.isManualRefreshing,
        syncStatus = inboxDerived.syncStatus,
        visibleEntries = visible,
        unscopedInboxEntries = inboxDerived.scopeBuckets.unscopedEntries,
        entriesByFeedId = inboxDerived.scopeBuckets.entriesByFeedId,
        entriesByTag = inboxDerived.scopeBuckets.entriesByTag,
        hasPrecomputedBuckets = true,
        searchResults = searchProjection.results,
        workspaceSearch = searchProjection.workspaceResult,
        allEntries = inboxDerived.entryProjections.entries,
        entryById = inboxDerived.entryProjections.entryById,
        readableEntryIds = inboxDerived.entryProjections.readableEntryIds,
        feeds = snapshot.feeds,
        tags = snapshot.tags,
        boards = snapshot.boards,
        boardItemsByBoardId = snapshot.boardItems,
        selectedBoardId = boards.selectedBoardId,
        boardStreamFilter = boards.streamFilter,
        boardFilterQuery = boards.filterQuery,
        isAddBoardSheetOpen = modal.isAddBoardOpen,
        editBoardSheetId = modal.editBoardId,
        boardContextSheetTarget = modal.boardContextTarget,
        creatingBoardKeys = boards.creatingBoardKeys,
        refreshingBoardIds = boards.refreshingBoardIds,
        boardPaginationByBoardId =
            reconcileBoardPaginationMap(boards.paginationByBoardId, snapshot),
        selectedBoardReaderBoardId = boardReaderKey?.boardId,
        selectedBoardReaderExternalId = boardReaderKey?.externalId,
        boardReaderState = activeBoardReaderState,
        retainedBoardReader = boards.retainedBoardReader,
        activePeers = snapshot.activePeers,
        localNetworkTier = local.localNetworkTier,
        settings = settings.redactedForUi(),
        hasBearerToken = settings.bearerToken.isNotBlank(),
        audioQueueEntryIds = snapshot.audioQueueEntryIds,
        queueEntries = inboxDerived.queueEntries,
        activeFeeds = inboxDerived.feedProjections.activeFeeds,
        archivedFeeds = inboxDerived.feedProjections.archivedFeeds,
        starredEntries = inboxDerived.entryProjections.starredEntries,
        offlineEntries = inboxDerived.entryProjections.offlineEntries,
        offlineBytesByEntryId = inboxDerived.offlineSizes.bytesByEntryId,
        totalOfflineCacheBytes = inboxDerived.offlineSizes.totalBytes,
        catalog = catalogProjections.catalog,
        inProgressItems = inProgressItems,
        diary = onDemandCatalog.diary,
        catalogDetailLogs = onDemandCatalog.catalogDetailLogs,
        activeCollection = onDemandCatalog.activeCollection,
        starredCollection = onDemandCatalog.starredCollection,
        activeWantQueue = onDemandCatalog.activeWantQueue,
        catalogDetail = onDemandCatalog.catalogDetail,
        catalogDetailParsedMetadata = onDemandCatalog.catalogDetailParsedMetadata,
        catalogEntryContextMembership = onDemandCatalog.catalogEntryContextMembership,
        editingCatalogEntry = onDemandCatalog.editingCatalogEntry,
        catalogBrowseSearch = onDemandCatalog.catalogBrowseSearch,
        resolvingMusicEntryId = resolvingMusicEntryId,
        selectedCatalogCollectionId = local.selectedCatalogCollectionId,
        selectedWantCollectionId = local.selectedWantCollectionId,
        activeModal = modal,
        catalogEntryContextTarget = modal.catalogEntryContextTarget,
        catalogDetailEntryId = modal.catalogDetailEntryId,
        catalogDetailStack = modal.catalogDetailStack,
        editingCatalogEntryId = modal.editingCatalogEntryId,
        isQuickLogSheetOpen = quickLog != null,
        quickLogDefaultWant = quickLog?.defaultWant == true,
        quickLogTargetCollectionId = quickLog?.targetCollectionId,
        quickLogTargetCollectionTitle = quickLog?.targetCollectionTitle,
        quickLogPrefillKind = quickLog?.prefillKind,
        quickLogPrefillTitle = quickLog?.prefillTitle.orEmpty(),
        quickLogPrefillCreators = quickLog?.prefillCreators.orEmpty(),
        quickLogPrefillReleaseYear = quickLog?.prefillReleaseYear,
        quickLogExistingEntryId = quickLog?.existingEntryId,
        drawNoteDialog = modal.drawNoteDialog,
        rankSession = features.rankSession,
        isPlayerFullscreenOpen = navBackStack.isPlayerFullscreenOpen,
        isPlayerSpeedSheetOpen = modal.isPlayerSpeedOpen,
        activePlayerDrawerTab = modal.playerDrawerTab,
        navBackStack = navBackStack,
        undoEvent = local.undoEvent,
        statusBanner = local.statusBanner,
        messageSequence = local.messageSequence,
    )
}

internal fun buildMainUiState(
    snapshot: RepositorySnapshot,
    settings: Settings,
    local: TransientUiState,
    navBackStack: List<RocheNavKey> = listOf(RocheNavKey.Tab(AppTab.HOME)),
    features: FeatureUiSlices = FeatureUiSlices(),
    localNetworkTier: NetworkTier = local.localNetworkTier,
    syncStatus: SyncStatusState = SyncStatusState(),
): MainUiState {
    val effectiveEntries = applyOptimisticFavorites(snapshot.entries, local.optimisticFavorites)
    val entryProjections = buildEntryProjections(effectiveEntries)
    val scopeBuckets =
        buildInboxScopeBuckets(effectiveEntries, local.activeFilter, local.activeFormatFilter)
    val feedProjections = buildFeedProjections(snapshot.feeds)
    val search = features.search
    val normalizedQuery = search.searchQuery.trim().lowercase()
    val searchResults =
        resolveMergedSearchResults(
            entries = effectiveEntries,
            normalizedQuery = normalizedQuery,
            deepSearchQuery = search.deepSearchQuery,
            deepSearchResults = search.workspaceSearch.entries,
        )
    val activeWorkspace =
        if (normalizedQuery.isNotBlank() && search.deepSearchQuery == normalizedQuery) {
            search.workspaceSearch
        } else {
            WorkspaceSearchResult()
        }
    return assembleMainUiState(
        snapshot = snapshot,
        inboxDerived =
            InboxFeedsDerivedState(
                entryProjections = entryProjections,
                scopeBuckets = scopeBuckets,
                queueEntries = computeQueueEntries(effectiveEntries, snapshot.audioQueueEntryIds),
                feedProjections = feedProjections,
                syncStatus = syncStatus,
            ),
        catalogProjections = buildCatalogProjections(snapshot.catalog),
        searchProjection =
            SearchProjection(results = searchResults, workspaceResult = activeWorkspace),
        settings = settings,
        local = local.copy(localNetworkTier = localNetworkTier),
        navBackStack = navBackStack,
        features = features,
        resolvingMusicEntryId = null,
    )
}

internal fun applyOptimisticFavorites(
    entries: List<InboxEntry>,
    optimisticFavorites: Map<String, Boolean>,
): List<InboxEntry> {
    if (optimisticFavorites.isEmpty()) return entries
    var anyChanged = false
    val mapped = entries.map { entry ->
        val optimisticFav = optimisticFavorites[entry.id]
        if (optimisticFav != null && optimisticFav != entry.isFavorite) {
            anyChanged = true
            entry.copy(isFavorite = optimisticFav)
        } else {
            entry
        }
    }
    return if (anyChanged) mapped else entries
}

internal fun resolveMergedSearchResults(
    entries: List<InboxEntry>,
    normalizedQuery: String,
    deepSearchQuery: String,
    deepSearchResults: List<InboxEntry>,
): List<InboxEntry> {
    if (normalizedQuery.isBlank()) return entries
    val deepById =
        if (deepSearchQuery == normalizedQuery && deepSearchResults.isNotEmpty()) {
            deepSearchResults.associateBy { it.id }
        } else {
            emptyMap()
        }
    if (deepById.isEmpty()) {
        return entries.filter { entry -> matchesSearchQuery(entry, normalizedQuery) }
    }
    return entries.mapNotNull { entry ->
        val deepMatch = deepById[entry.id]
        when {
            deepMatch != null ->
                entry.copy(
                    contentText = deepMatch.contentText ?: entry.contentText,
                    contentHtml = deepMatch.contentHtml ?: entry.contentHtml,
                )
            matchesSearchQuery(entry, normalizedQuery) -> entry
            else -> null
        }
    }
}

internal fun computeQueueEntries(
    allEntries: List<InboxEntry>,
    queueItemIds: List<String>,
): List<InboxEntry> {
    if (queueItemIds.isEmpty() || allEntries.isEmpty()) return emptyList()
    val byId = allEntries.associateBy { it.id }
    return queueItemIds.mapNotNull { id ->
        byId[id]?.takeIf { !it.isArchived && !it.isFinished && it.isPlayableAudio }
    }
}

internal fun computeActiveFeeds(feeds: List<FeedItem>): List<FeedItem> =
    if (feeds.isEmpty()) emptyList() else feeds.filter { !it.isArchived }

internal fun computeArchivedFeeds(feeds: List<FeedItem>): List<FeedItem> =
    if (feeds.isEmpty()) emptyList() else feeds.filter { it.isArchived }

internal fun computeStarredEntries(allEntries: List<InboxEntry>): List<InboxEntry> =
    if (allEntries.isEmpty()) emptyList() else allEntries.filter { it.isFavorite }

internal fun computeOfflineEntries(allEntries: List<InboxEntry>): List<InboxEntry> =
    if (allEntries.isEmpty()) emptyList() else allEntries.filter { it.isCachedOffline }

internal fun entryCountNoun(count: Int): String = if (count == 1) "entry" else "entries"

internal const val SNACKBAR_TITLE_LIMIT = 36
internal const val MAX_FOCUSED_RANK_ROUNDS = 5
