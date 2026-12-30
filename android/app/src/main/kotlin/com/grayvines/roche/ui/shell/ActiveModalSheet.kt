package com.grayvines.roche.ui.shell

import com.grayvines.roche.data.feeds.AntennaPodImportReport
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.playback.PlayerDrawerTab
import com.grayvines.roche.playback.cast.CastRemoteMediaState
import com.grayvines.roche.playback.smarttube.SmartTubePlaybackState
import com.grayvines.roche.playback.smarttube.SmartTubeVideoRequest
import com.grayvines.roche.ui.boards.BoardStoryContextTarget
import com.grayvines.roche.ui.catalog.CatalogEntryContextTarget

/**
 * Typed representation of the single active modal bottom sheet overlay, replacing flat boolean and
 * nullable ID flags previously spread across `TransientUiState`.
 */
enum class LinkEntrySheetMode {
    SIMULCAST,
    REBROADCAST,
}

data class FeedSheetFeedback(
    val message: String,
    val isError: Boolean = false,
    val sequence: Long = 0L,
)

enum class FeedDraftField {
    TITLE,
    URL,
}

enum class FeedDraftSettlementKind {
    UNCHANGED,
    FAILED,
}

data class FeedDraftSettlement(
    val field: FeedDraftField,
    val kind: FeedDraftSettlementKind,
    val sequence: Long,
)

sealed interface ActiveModalSheet {
    data class EntryContext(val entryId: String) : ActiveModalSheet

    data class LinkEntry(
        val entryId: String,
        val query: String = "",
        val mode: LinkEntrySheetMode = LinkEntrySheetMode.SIMULCAST,
        val hasUpdates: Boolean = false,
    ) : ActiveModalSheet

    data class FeedContext(
        val feedId: String,
        val feedback: FeedSheetFeedback? = null,
        val draftSettlement: FeedDraftSettlement? = null,
    ) : ActiveModalSheet

    data class FeedLinks(
        val preselectedFeedId: String? = null,
        val retryToken: Int = 0,
        val feedback: FeedSheetFeedback? = null,
    ) : ActiveModalSheet

    data class AddUrlOrFeed(
        val prefilledUrl: String = "",
        val prefilledTitle: String = "",
        val preferSubscribeFeed: Boolean = false,
        val hintedFeedType: FeedType? = null,
        val isSubmitting: Boolean = false,
        val errorMessage: String? = null,
        val instanceId: Long = 0L,
    ) : ActiveModalSheet

    data object AddBoard : ActiveModalSheet

    data class EditBoard(val boardId: String) : ActiveModalSheet

    data class BoardStoryContext(val target: BoardStoryContextTarget) : ActiveModalSheet

    data class CatalogEntryContext(val target: CatalogEntryContextTarget) : ActiveModalSheet

    data class DrawNote(val dialog: DrawNoteDialogState) : ActiveModalSheet

    data object CreateCustomList : ActiveModalSheet

    data class EditCatalogEntry(val entryId: String) : ActiveModalSheet

    data class QuickLog(
        val defaultWant: Boolean = false,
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
    ) : ActiveModalSheet

    data object PlayerSpeed : ActiveModalSheet

    data class PlayerDrawer(val tab: PlayerDrawerTab) : ActiveModalSheet

    data object CastPicker : ActiveModalSheet

    data object SmartTubeRemote : ActiveModalSheet

    data class SmartTubeCastConflict(
        val deviceName: String,
        val currentPlayback: SmartTubePlaybackState,
        val requested: SmartTubeVideoRequest,
    ) : ActiveModalSheet

    data class CastAudioConflict(
        val deviceName: String,
        val remoteMedia: CastRemoteMediaState,
        val requestedEntryId: String,
        val requestedTitle: String,
        val openFullscreenOnConfirm: Boolean = true,
    ) : ActiveModalSheet

    data class AntennaPodImport(
        val stagedFilePath: String,
        val displayName: String,
        val isLoadingPreview: Boolean = false,
        val isImporting: Boolean = false,
        val previewReport: AntennaPodImportReport? = null,
        val errorMessage: String? = null,
        val errorSequence: Long = 0L,
    ) : ActiveModalSheet
}

internal val ActiveModalSheet?.entryContextId: String?
    get() = (this as? ActiveModalSheet.EntryContext)?.entryId

internal val ActiveModalSheet?.linkEntry: ActiveModalSheet.LinkEntry?
    get() = this as? ActiveModalSheet.LinkEntry

internal val ActiveModalSheet?.feedContext: ActiveModalSheet.FeedContext?
    get() = this as? ActiveModalSheet.FeedContext

internal val ActiveModalSheet?.feedContextId: String?
    get() = feedContext?.feedId

internal val ActiveModalSheet?.feedLinks: ActiveModalSheet.FeedLinks?
    get() = this as? ActiveModalSheet.FeedLinks

internal val ActiveModalSheet?.addUrlOrFeed: ActiveModalSheet.AddUrlOrFeed?
    get() = this as? ActiveModalSheet.AddUrlOrFeed

internal val ActiveModalSheet?.isAddBoardOpen: Boolean
    get() = this is ActiveModalSheet.AddBoard

internal val ActiveModalSheet?.editBoardId: String?
    get() = (this as? ActiveModalSheet.EditBoard)?.boardId

internal val ActiveModalSheet?.boardContextTarget: BoardStoryContextTarget?
    get() = (this as? ActiveModalSheet.BoardStoryContext)?.target

internal val ActiveModalSheet?.catalogEntryContextTarget: CatalogEntryContextTarget?
    get() = (this as? ActiveModalSheet.CatalogEntryContext)?.target

internal val ActiveModalSheet?.catalogEntryContextEntryId: String?
    get() = catalogEntryContextTarget?.entry?.id

internal val ActiveModalSheet?.drawNoteDialog: DrawNoteDialogState?
    get() = (this as? ActiveModalSheet.DrawNote)?.dialog

internal val ActiveModalSheet?.isCreateCustomListOpen: Boolean
    get() = this is ActiveModalSheet.CreateCustomList

internal val ActiveModalSheet?.editingCatalogEntryId: String?
    get() = (this as? ActiveModalSheet.EditCatalogEntry)?.entryId

internal val ActiveModalSheet?.quickLog: ActiveModalSheet.QuickLog?
    get() = this as? ActiveModalSheet.QuickLog

internal val ActiveModalSheet?.isPlayerSpeedOpen: Boolean
    get() = this is ActiveModalSheet.PlayerSpeed

internal val ActiveModalSheet?.playerDrawerTab: PlayerDrawerTab?
    get() = (this as? ActiveModalSheet.PlayerDrawer)?.tab

internal val ActiveModalSheet?.isCastPickerOpen: Boolean
    get() = this is ActiveModalSheet.CastPicker

internal val ActiveModalSheet?.isSmartTubeRemoteOpen: Boolean
    get() = this is ActiveModalSheet.SmartTubeRemote

internal val ActiveModalSheet?.smartTubeCastConflict: ActiveModalSheet.SmartTubeCastConflict?
    get() = this as? ActiveModalSheet.SmartTubeCastConflict

internal val ActiveModalSheet?.castAudioConflict: ActiveModalSheet.CastAudioConflict?
    get() = this as? ActiveModalSheet.CastAudioConflict

internal val ActiveModalSheet?.antennaPodImport: ActiveModalSheet.AntennaPodImport?
    get() = this as? ActiveModalSheet.AntennaPodImport

internal fun ActiveModalSheet?.openEditEntry(entryId: String): ActiveModalSheet =
    ActiveModalSheet.EditCatalogEntry(entryId)

internal fun ActiveModalSheet?.closeEditEntry(): ActiveModalSheet? =
    if (this is ActiveModalSheet.EditCatalogEntry) null else this

internal fun ActiveModalSheet?.clearForRemovedEntries(
    removedIds: Set<String>,
    clearingActivePlayer: Boolean,
): ActiveModalSheet? =
    when (this) {
        is ActiveModalSheet.EntryContext -> takeUnless { it.entryId in removedIds }
        is ActiveModalSheet.LinkEntry -> takeUnless { it.entryId in removedIds }
        is ActiveModalSheet.CatalogEntryContext -> takeUnless { it.target.entry.id in removedIds }
        is ActiveModalSheet.EditCatalogEntry -> takeUnless { it.entryId in removedIds }
        ActiveModalSheet.PlayerSpeed,
        is ActiveModalSheet.PlayerDrawer -> if (clearingActivePlayer) null else this
        else -> this
    }

internal fun ActiveModalSheet?.clearForDeletedBoard(boardId: String): ActiveModalSheet? =
    when (this) {
        is ActiveModalSheet.EditBoard -> takeUnless { it.boardId == boardId }
        is ActiveModalSheet.BoardStoryContext -> takeUnless { it.target.boardId == boardId }
        else -> this
    }

internal fun ActiveModalSheet?.clearBoardContextIfMatching(
    boardId: String,
    externalId: String,
): ActiveModalSheet? =
    if (
        this is ActiveModalSheet.BoardStoryContext &&
            target.boardId == boardId &&
            target.externalId == externalId
    ) {
        null
    } else {
        this
    }

internal fun ActiveModalSheet?.clearFeedContextIfMatching(feedId: String): ActiveModalSheet? =
    when (this) {
        is ActiveModalSheet.FeedContext -> if (this.feedId == feedId) null else this
        is ActiveModalSheet.FeedLinks ->
            if (preselectedFeedId == feedId) copy(preselectedFeedId = null) else this
        else -> this
    }

internal fun ActiveModalSheet?.clearEntryContext(): ActiveModalSheet? =
    if (this is ActiveModalSheet.EntryContext) null else this

internal fun ActiveModalSheet?.clearEntryContextIfMatching(entryId: String): ActiveModalSheet? =
    if (this is ActiveModalSheet.EntryContext && this.entryId == entryId) null else this

internal fun ActiveModalSheet?.clearLinkEntry(): ActiveModalSheet? =
    if (this is ActiveModalSheet.LinkEntry) null else this

internal fun ActiveModalSheet?.clearLinkEntryIfMatching(entryId: String): ActiveModalSheet? =
    if (this is ActiveModalSheet.LinkEntry && this.entryId == entryId) null else this

internal fun ActiveModalSheet?.clearFeedContext(): ActiveModalSheet? =
    if (this is ActiveModalSheet.FeedContext) null else this

internal fun ActiveModalSheet?.clearEditCatalogEntryIfMatching(entryId: String): ActiveModalSheet? =
    if (this.editingCatalogEntryId == entryId) closeEditEntry() else this

internal fun ActiveModalSheet?.clearDrawNoteIfMatching(collectionId: String): ActiveModalSheet? =
    if (this is ActiveModalSheet.DrawNote && dialog.collectionId == collectionId) null else this

internal fun ActiveModalSheet?.clearFeedLinks(): ActiveModalSheet? =
    if (this is ActiveModalSheet.FeedLinks) null else this

internal fun ActiveModalSheet?.clearAddSheet(): ActiveModalSheet? =
    if (this is ActiveModalSheet.AddUrlOrFeed) null else this

internal fun ActiveModalSheet?.clearAddBoard(): ActiveModalSheet? =
    if (this is ActiveModalSheet.AddBoard) null else this

internal fun ActiveModalSheet?.clearEditBoard(): ActiveModalSheet? =
    if (this is ActiveModalSheet.EditBoard) null else this

internal fun ActiveModalSheet?.clearEditBoardIfMatching(boardId: String): ActiveModalSheet? =
    if (this is ActiveModalSheet.EditBoard && this.boardId == boardId) null else this

internal fun ActiveModalSheet?.clearBoardContext(): ActiveModalSheet? =
    if (this is ActiveModalSheet.BoardStoryContext) null else this

internal fun ActiveModalSheet?.clearCatalogEntryContext(): ActiveModalSheet? =
    if (this is ActiveModalSheet.CatalogEntryContext) null else this

internal fun ActiveModalSheet?.clearCatalogContextIfMatching(entryId: String): ActiveModalSheet? =
    if (this is ActiveModalSheet.CatalogEntryContext && target.entry.id == entryId) {
        null
    } else {
        this
    }

internal fun ActiveModalSheet?.clearQuickLog(): ActiveModalSheet? =
    if (this is ActiveModalSheet.QuickLog) null else this

internal fun ActiveModalSheet?.clearDrawNote(): ActiveModalSheet? =
    if (this is ActiveModalSheet.DrawNote) null else this

internal fun ActiveModalSheet?.clearCreateCustomList(): ActiveModalSheet? =
    if (this is ActiveModalSheet.CreateCustomList) null else this

internal fun ActiveModalSheet?.clearCastPicker(): ActiveModalSheet? =
    if (this is ActiveModalSheet.CastPicker) null else this

internal fun ActiveModalSheet?.clearSmartTubeRemote(): ActiveModalSheet? =
    if (this is ActiveModalSheet.SmartTubeRemote) null else this

internal fun ActiveModalSheet?.clearSmartTubeCastConflict(): ActiveModalSheet? =
    if (this is ActiveModalSheet.SmartTubeCastConflict) null else this

internal fun ActiveModalSheet?.clearCastAudioConflict(): ActiveModalSheet? =
    if (this is ActiveModalSheet.CastAudioConflict) null else this

internal fun ActiveModalSheet?.clearIfPlayerSheet(): ActiveModalSheet? =
    if (this is ActiveModalSheet.PlayerSpeed || this is ActiveModalSheet.PlayerDrawer) {
        null
    } else {
        this
    }

internal fun ActiveModalSheet?.keepOnlyPlayerSheet(): ActiveModalSheet? =
    if (this is ActiveModalSheet.PlayerSpeed || this is ActiveModalSheet.PlayerDrawer) {
        this
    } else {
        null
    }
