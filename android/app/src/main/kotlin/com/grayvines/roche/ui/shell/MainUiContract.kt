package com.grayvines.roche.ui.shell

import com.grayvines.roche.core.FoundInSource
import com.grayvines.roche.data.ArchiveStateSnapshot
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.DEFAULT_BOARD_POLL_INTERVAL_MINUTES
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.data.catalog.DiaryKindFilter
import com.grayvines.roche.data.catalog.MusicTrackLaunchRequest
import com.grayvines.roche.data.catalog.UpdateCatalogEntryInput
import com.grayvines.roche.data.feeds.YoutubeBackfillCursor
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.BoardOrderMode
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryIdentifierDto
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedSortOrder
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.HeadlineFont
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.InboxFormatFilter
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.model.ListStatusFilter
import com.grayvines.roche.model.PodcastFeedSettings
import com.grayvines.roche.model.ThemeMode
import com.grayvines.roche.model.ViewModeChange
import com.grayvines.roche.model.VolumeBoost
import com.grayvines.roche.playback.PlayerDrawerTab
import com.grayvines.roche.playback.SleepTimerMode
import com.grayvines.roche.playback.smarttube.SmartTubeVideoRequest
import com.grayvines.roche.ui.boards.BoardStreamFilter
import com.grayvines.roche.ui.catalog.CatalogEntryContextTarget
import com.grayvines.roche.ui.feeds.FeedStatusFilter
import com.grayvines.roche.ui.feeds.FeedTypeFilter
import com.grayvines.roche.ui.feeds.FeedsFilterState
import com.grayvines.roche.ui.settings.ConfigSaveFeedback
import java.io.File
import uniffi.roche_core.EpubReadingPosition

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

    data class UndoQueueInlineLink(
        val entryId: String,
        val collectionId: String,
        val queueTitle: String,
        val wasNewlyInserted: Boolean,
    ) : UndoActionKind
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
                is UndoActionKind.UndoQueueInlineLink -> kind.entryId
            }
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

    sealed interface FeedsUi : Ui

    sealed interface Mutation : MainAction

    sealed interface EntryMutation : Mutation

    sealed interface PlaybackMutation : Mutation

    sealed interface QueueFeedAudioMutation : Mutation

    sealed interface FeedSyncAction : Mutation

    sealed interface FeedManagementAction : FeedSyncAction

    sealed interface FeedSettingsAction : FeedManagementAction

    sealed interface SimulcastFeedAction : FeedSyncAction

    sealed interface SyncTriggerAction : FeedSyncAction

    sealed interface SettingsServerAction : Mutation

    sealed interface DisplayPreferenceAction : SettingsServerAction

    sealed interface CatalogMutation : Mutation

    sealed interface BoardMutation : Mutation

    sealed interface CastMutation : Mutation

    data class SelectTab(val tab: AppTab) : NavigationUi

    data class OpenSettingsSubpage(val page: SettingsNavKey) : NavigationUi

    data object CloseSettingsSubpage : NavigationUi

    data object ResetSettingsToHub : NavigationUi

    data class SelectFilter(val filter: InboxFilter) : NavigationUi

    data class SelectInboxFormatFilter(val formatFilter: InboxFormatFilter) : NavigationUi

    data object LoadMoreInbox : NavigationUi

    data class FilterByTag(val tagName: String?) : NavigationUi

    data class FilterByFeed(val feedId: String?) : NavigationUi

    data object NavigateBackFromScope : NavigationUi

    data class SelectFeedStatusFilter(val filter: FeedStatusFilter) : FeedsUi

    data class SelectFeedTypeFilter(val filter: FeedTypeFilter) : FeedsUi

    data class SetShowArchivedFeeds(val show: Boolean) : FeedsUi

    data class SetShowFinishedPodcasts(val show: Boolean) : FeedsUi

    data class UpdateFeedsSearchQuery(val query: String) : FeedsUi

    data object ClearFeedsFilters : FeedsUi

    data object OpenSearch : OverlayUi

    data object CloseSearch : OverlayUi

    data class UpdateSearchQuery(val query: String) : OverlayUi

    data class OpenReader(
        val entryId: String,
        val forceArticleView: Boolean = false,
        val exactEdition: Boolean = false,
        val push: Boolean = false,
    ) : OverlayUi

    data object CloseReader : OverlayUi

    data class OpenContextSheet(val entryId: String) : OverlayUi

    data object CloseContextSheet : OverlayUi

    data class OpenLinkEntrySheet(
        val entryId: String,
        val mode: LinkEntrySheetMode = LinkEntrySheetMode.SIMULCAST,
    ) : OverlayUi

    data object CloseLinkEntrySheet : OverlayUi

    data class UpdateLinkEntryQuery(val query: String) : OverlayUi

    data class SetLinkEntryHasUpdates(val hasUpdates: Boolean) : OverlayUi

    data class OpenFeedContextSheet(val feedId: String) : OverlayUi

    data object ClearFeedContextFeedback : OverlayUi

    data object CloseFeedContextSheet : OverlayUi

    data class OpenFeedLinksSheet(val preselectedFeedId: String? = null) : OverlayUi

    data object ClearFeedLinksFeedback : OverlayUi

    data object ClearAntennaPodImportError : OverlayUi

    data object CloseFeedLinksSheet : OverlayUi

    data object RetryLoadFeedLinks : OverlayUi

    data class OpenAddSheet(
        val prefilledUrl: String = "",
        val prefilledTitle: String = "",
        val preferSubscribeFeed: Boolean = false,
        val hintedFeedType: FeedType? = null,
        val initialErrorMessage: String? = null,
    ) : OverlayUi

    data object ClearAddSheetError : OverlayUi

    data object CloseAddSheet : OverlayUi

    data object OpenCastPicker : OverlayUi

    data object CloseCastPicker : OverlayUi

    data object OpenSmartTubeRemote : OverlayUi

    data object CloseSmartTubeRemote : OverlayUi

    data object CloseSmartTubeCastConflict : OverlayUi

    data object CloseCastAudioConflict : OverlayUi

    data object DismissMessages : OverlayUi

    data class ShowStatusMessage(val message: String) : OverlayUi

    data object OpenFullscreenPlayer : PlayerChromeUi

    data object CloseFullscreenPlayer : PlayerChromeUi

    data class SetPlayerSpeedSheetOpen(val open: Boolean) : PlayerChromeUi

    data class SelectPlayerDrawerTab(val tab: PlayerDrawerTab?) : PlayerChromeUi

    data class PlayAudioEntry(
        val entryId: String,
        val openFullscreen: Boolean = true,
    ) : PlaybackMutation

    data class ConfirmReplaceCastAudio(
        val entryId: String,
        val openFullscreen: Boolean = true,
    ) : PlaybackMutation

    data class ConfirmPlayAudioLocally(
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

    data class SetDefaultVolumeBoost(val volumeBoost: VolumeBoost) : PlaybackMutation

    data class SetSmartRewind(val enabled: Boolean) : PlaybackMutation

    data class SetSleepTimerMode(val mode: SleepTimerMode) : PlaybackMutation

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

    data class MoveQueueItemToTop(val entryId: String) : QueueFeedAudioMutation

    data class MoveQueueItemToEnd(val entryId: String) : QueueFeedAudioMutation

    data class ReorderQueue(val orderedEntryIds: List<String>) : QueueFeedAudioMutation

    data object ClearAudioQueue : QueueFeedAudioMutation

    data class ToggleArchive(val entry: InboxEntry) : EntryMutation

    data object UndoLastArchive : EntryMutation

    data class ArchiveVisibleEntries(
        val olderThanDays: Int? = null,
        val cutoffIso: String? = null,
        val expectedMaxCount: Int? = null,
    ) : EntryMutation

    data class ImportOpml(val opmlXml: String) : FeedManagementAction

    data class PreviewAntennaPodImport(
        val backupFile: File,
        val displayName: String,
    ) : FeedManagementAction

    data object ConfirmAntennaPodImport : FeedManagementAction

    data object DismissAntennaPodImport : FeedManagementAction

    data class ToggleStar(val entryId: String) : EntryMutation

    data class ToggleOfflineCache(val entryId: String) : EntryMutation

    data class CacheEntryOffline(val entryId: String) : EntryMutation

    data class CancelOfflineDownload(val entryId: String) : EntryMutation

    data class FetchFullArticle(val entryId: String) : EntryMutation

    data object EvictPlayedOfflineEntries : EntryMutation

    data class ToggleTagOnEntry(val entryId: String, val tagName: String) : EntryMutation

    data class UpdateReadProgress(val entryId: String, val progress: Double) : EntryMutation

    data class UpdateEpubProgress(
        val entryId: String,
        val overallProgress: Double,
        val epubPosition: EpubReadingPosition,
        val markFinished: Boolean = false,
    ) : EntryMutation

    data class SaveUrlOrFeed(
        val url: String,
        val titleOverride: String?,
        val tagCsv: String,
        val mode: AddSheetMode? = null,
        val feedType: FeedType? = null,
        val showInInbox: Boolean? = null,
        val hintedFeedType: FeedType? = null,
    ) : EntryMutation

    data class QueueReaderLink(
        val url: String,
        val foundIn: FoundInSource? = null,
        val existingEntryId: String? = null,
    ) : EntryMutation

    data class AttachReaderLinkProvenance(
        val entryId: String,
        val foundIn: FoundInSource,
    ) : EntryMutation

    data class RefreshFeed(val feedId: String) : FeedManagementAction

    data class BackfillYoutubeFeed(
        val feedId: String,
        val silent: Boolean = false,
    ) : FeedManagementAction

    data class RenameFeed(val feedId: String, val newTitle: String) : FeedManagementAction

    data class UpdateFeedUrl(val feedId: String, val newUrl: String) : FeedManagementAction

    data class SetFeedType(val feedId: String, val feedType: FeedType) : FeedSettingsAction

    data class SetFeedIncludeShorts(
        val feedId: String,
        val includeShorts: Boolean,
    ) : FeedSettingsAction

    data class SetFeedFetchFullContent(
        val feedId: String,
        val fetchFullContent: Boolean,
    ) : FeedSettingsAction

    data class SetFeedShowInInbox(
        val feedId: String,
        val showInInbox: Boolean,
    ) : FeedSettingsAction

    data class UpdatePodcastFeedSettings(
        val feedId: String,
        val settings: PodcastFeedSettings,
        val statusMessage: String? = null,
    ) : FeedSettingsAction

    data class ApplyTagToFeed(val feedId: String, val tagName: String) : FeedManagementAction

    data class ArchiveFeedUnread(
        val feedId: String,
        val olderThanDays: Int? = null,
        val cutoffIso: String? = null,
        val expectedMaxCount: Int? = null,
    ) : FeedManagementAction

    data class ToggleFeedArchive(val feedId: String) : FeedManagementAction

    data class DeleteFeed(val feedId: String) : FeedManagementAction

    data class LinkFeeds(
        val feedAId: String,
        val feedBId: String,
        val staticVideoFeedId: String? = null,
    ) : SimulcastFeedAction

    data class UpdateFeedLinkStaticVideo(
        val feedAId: String,
        val feedBId: String,
        val staticVideoFeedId: String?,
    ) : SimulcastFeedAction

    data class UnlinkFeeds(
        val feedAId: String,
        val feedBId: String,
        val isDismissingSuggestion: Boolean = false,
    ) : SimulcastFeedAction

    data object ScanSimulcasts : SimulcastFeedAction

    data object ScanRebroadcasts : SimulcastFeedAction

    data class DeleteEntry(val entryId: String) : EntryMutation

    data class LinkEntries(val entryId: String, val targetEntryId: String) : EntryMutation

    data class LinkRebroadcastEntries(
        val entryId: String,
        val targetEntryId: String,
        val hasUpdates: Boolean = false,
    ) : EntryMutation

    data class UnlinkEntryPair(val entryId: String, val targetEntryId: String) : EntryMutation

    data class SplitEntryFromGroup(val entryId: String) : EntryMutation

    data class UnlinkRebroadcastEntry(val entryId: String) : EntryMutation

    data class DismissRebroadcastCue(val entryId: String) : EntryMutation

    data object SyncNow : SyncTriggerAction

    data object ManualRefresh : SyncTriggerAction

    data object PollFeedsOnDeviceNow : SyncTriggerAction

    data class SyncWithServerConfig(
        val serverUrl: String,
        val bearerToken: String? = null,
    ) : SyncTriggerAction

    data object StartupSyncIfConfigured : SyncTriggerAction

    data object CancelSync : SyncTriggerAction

    data class SetThemeMode(val mode: ThemeMode) : DisplayPreferenceAction

    data class SetHeadlineFont(val font: HeadlineFont) : DisplayPreferenceAction

    data class SetUltraDenseRows(val enabled: Boolean) : DisplayPreferenceAction

    data class SetReaderFontScale(val scale: Float) : DisplayPreferenceAction

    data class SetSwipeToArchive(val enabled: Boolean) : DisplayPreferenceAction

    data class SetShowCollectionDrawsOnHome(val enabled: Boolean) : DisplayPreferenceAction

    data class SetDeArrowEnabled(val enabled: Boolean) : DisplayPreferenceAction

    data class UpdateViewMode(
        val scopeKey: String,
        val change: ViewModeChange,
    ) : DisplayPreferenceAction

    data class SetFeedSortOrder(val sortOrder: FeedSortOrder) : DisplayPreferenceAction

    data class SetBottomNavSlot(val slotIndex: Int, val tab: AppTab) : SettingsServerAction

    data object ResetBottomNavTabs : SettingsServerAction

    data class OpenCatalogCollection(val collectionId: String? = null) : CatalogUi

    data class OpenWantQueue(val collectionId: String? = null) : CatalogUi

    data class SelectCatalogCollection(val collectionId: String?) : CatalogUi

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

    data class OpenCatalogDetail(val entryId: String) : CatalogUi

    data object PopCatalogDetail : CatalogUi

    data object CloseCatalogDetail : CatalogUi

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
        val prefillThumbnailUrl: String? = null,
        val prefillAppleMusicId: String? = null,
        val prefillReleaseType: String? = null,
        val defaultRankAfterLog: Boolean = true,
    ) : CatalogUi

    data object CloseQuickLogSheet : CatalogUi

    data class OpenDrawNoteDialog(
        val collectionId: String,
        val mode: DrawNoteDialogMode,
    ) : CatalogUi

    data object CloseDrawNoteDialog : CatalogUi

    data object OpenCreateListSheet : CatalogUi

    data object CloseCreateListSheet : CatalogUi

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
        val kindFilter: EntryKind? = null,
    ) : CatalogMutation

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

    data class RefreshCatalogEntryMetadata(
        val entryId: String,
        val forceRefresh: Boolean = true,
    ) : CatalogMutation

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
        val releaseType: String? = null,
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
        val fromBoardReader: Boolean = false,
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

    data object DetachCastKeepPlaying : CastMutation

    data object CastRemoteTogglePlayPause : CastMutation

    data class CastRemoteSeekBy(val deltaMs: Long) : CastMutation

    data class CastRemoteSeekTo(val positionMs: Long) : CastMutation

    data object CastRemoteStop : CastMutation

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

    data class ConfirmReplaceSmartTubeVideo(val request: SmartTubeVideoRequest) : CastMutation

    data class OpenVideoLocally(val url: String) : CastMutation

    data class QueueVideoOnSmartTube(
        val url: String,
        val title: String = "",
        val entryId: String? = null,
        val channel: String? = null,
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
    val scopedFeedFilter: InboxFilter? = null,
    val scopedFeedFormatFilter: InboxFormatFilter? = null,
    val feedsFilter: FeedsFilterState = FeedsFilterState(),
    val optimisticFavorites: Map<String, Boolean> = emptyMap(),
    val optimisticArchives: Map<String, OptimisticEntryTriagePatch> = emptyMap(),
    val refreshingFeedIds: Set<String> = emptySet(),
    val backfillingFeedId: String? = null,
    val feedBackfillCursors: Map<String, YoutubeBackfillCursor> = emptyMap(),
    val enrichingCatalogEntryIds: Set<String> = emptySet(),
    val manualRefreshingCatalogEntryIds: Set<String> = emptySet(),
    val isScanningSimulcasts: Boolean = false,
    val isScanningRebroadcasts: Boolean = false,
    val isMutatingFeedLinks: Boolean = false,
    val isSyncing: Boolean = false,
    val selectedCatalogCollectionId: String? = null,
    val activeModal: ActiveModalSheet? = null,
    val nextAddSheetInstanceId: Long = 1L,
    val localNetworkTier: NetworkTier = NetworkTier.WIFI,
    val undoEvent: UndoActionEvent? = null,
    val statusBanner: String? = null,
    val messageSequence: Long = 0L,
) {
    val isFeedLinksBusy: Boolean
        get() = isScanningSimulcasts || isScanningRebroadcasts || isMutatingFeedLinks

    fun effectiveInboxFilter(selectedFeedId: String?): InboxFilter =
        resolveEffectiveInboxFilter(activeFilter, scopedFeedFilter, selectedFeedId)

    fun effectiveInboxFormatFilter(selectedFeedId: String?): InboxFormatFilter =
        resolveEffectiveInboxFormatFilter(
            activeFormatFilter,
            scopedFeedFormatFilter,
            selectedFeedId,
        )
}

internal fun resolveEffectiveInboxFilter(
    activeFilter: InboxFilter,
    scopedFeedFilter: InboxFilter?,
    selectedFeedId: String?,
): InboxFilter =
    when {
        selectedFeedId == null -> activeFilter
        scopedFeedFilter != null -> scopedFeedFilter
        activeFilter == InboxFilter.ALL -> InboxFilter.ALL
        else -> InboxFilter.UNREAD
    }

internal fun resolveEffectiveInboxFormatFilter(
    activeFormatFilter: InboxFormatFilter,
    scopedFeedFormatFilter: InboxFormatFilter?,
    selectedFeedId: String?,
): InboxFormatFilter =
    if (selectedFeedId != null) {
        scopedFeedFormatFilter ?: InboxFormatFilter.ALL
    } else {
        activeFormatFilter
    }

internal fun computeQueueEntriesById(
    entryById: Map<String, InboxEntry>,
    queueItemIds: List<String>,
): List<InboxEntry> {
    if (queueItemIds.isEmpty() || entryById.isEmpty()) return emptyList()
    return queueItemIds.mapNotNull { id ->
        entryById[id]?.takeIf { !it.isArchived && !it.isFinished && it.isPlayableAudio }
    }
}

internal fun computeActiveFeeds(feeds: List<FeedItem>): List<FeedItem> =
    if (feeds.isEmpty()) emptyList() else feeds.filter { !it.isArchived }

internal fun computeArchivedFeeds(feeds: List<FeedItem>): List<FeedItem> =
    if (feeds.isEmpty()) emptyList() else feeds.filter { it.isArchived }

internal fun entryCountNoun(count: Int): String = if (count == 1) "entry" else "entries"

internal const val SNACKBAR_TITLE_LIMIT = 36
