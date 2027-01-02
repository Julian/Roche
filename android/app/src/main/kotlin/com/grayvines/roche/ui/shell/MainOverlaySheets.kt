package com.grayvines.roche.ui.shell

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.grayvines.roche.data.catalog.generatorFor
import com.grayvines.roche.data.feeds.cursorForFeed
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.playback.cast.ChromecastUiState
import com.grayvines.roche.playback.smarttube.SmartTubeUiState
import com.grayvines.roche.ui.boards.AddBoardBottomSheet
import com.grayvines.roche.ui.boards.BoardStoryContextBottomSheet
import com.grayvines.roche.ui.boards.BoardStoryContextTarget
import com.grayvines.roche.ui.boards.EditBoardBottomSheet
import com.grayvines.roche.ui.boards.resolveLiveBoardReaderItem
import com.grayvines.roche.ui.catalog.CatalogEntryContextBottomSheet
import com.grayvines.roche.ui.catalog.CollectionDrawNoteModalSheet
import com.grayvines.roche.ui.catalog.CreateCustomListBottomSheet
import com.grayvines.roche.ui.catalog.EditEntryBottomSheet
import com.grayvines.roche.ui.catalog.QuickLogBottomSheet
import com.grayvines.roche.ui.catalog.isEditableManualUserList
import com.grayvines.roche.ui.feeds.FeedLinksBottomSheet
import com.grayvines.roche.ui.inbox.AddUrlOrFeedBottomSheet
import com.grayvines.roche.ui.inbox.EntryContextBottomSheet
import com.grayvines.roche.ui.inbox.FeedContextBottomSheet
import com.grayvines.roche.ui.inbox.computeAffinity
import com.grayvines.roche.ui.player.CastAudioConflictBottomSheet
import com.grayvines.roche.ui.player.CastPickerBottomSheet
import com.grayvines.roche.ui.player.SmartTubeCastConflictBottomSheet
import com.grayvines.roche.ui.player.SmartTubeRemoteBottomSheet
import com.grayvines.roche.ui.reader.LinkEntryBottomSheet
import com.grayvines.roche.ui.settings.AntennaPodImportSheet
import kotlinx.coroutines.flow.StateFlow

@Composable
internal fun MainOverlaySheetsHost(
    modalStateFlow: StateFlow<ModalUiState>,
    castStateProvider: () -> ChromecastUiState,
    smartTubeStateProvider: () -> SmartTubeUiState,
    callbacks: MainScreenCallbacksEnv,
) {
    val modalState by modalStateFlow.collectAsStateWithLifecycle()
    if (modalState.activeModal == null) return
    MainOverlaySheets(
        state = modalState,
        castState = castStateProvider(),
        smartTubeState = smartTubeStateProvider(),
        onAction = callbacks.onAction,
        onShareEntry = callbacks.onShareEntry,
        onShareLink = callbacks.onShareLink,
        onOpenExternalUrl = callbacks.onOpenExternalUrl,
        onImportDocument = callbacks.onImportDocument,
        onImportAntennaPod = callbacks.onImportAntennaPod,
    )
}

@Composable
internal fun MainOverlaySheets(
    state: ModalUiState,
    onAction: (MainAction) -> Unit,
    onShareEntry: (InboxEntry) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onImportDocument: () -> Unit = {},
    onImportAntennaPod: () -> Unit = {},
    castState: ChromecastUiState = ChromecastUiState(),
    smartTubeState: SmartTubeUiState = SmartTubeUiState(),
    onShareLink: (title: String, url: String) -> Unit = { _, _ -> },
) {
    EntryContextSheetSlot(
        state,
        smartTubeState.isConnected,
        onAction,
        onShareEntry,
        onOpenExternalUrl,
    )
    LinkEntrySheetSlot(state, onAction)
    FeedContextSheetSlot(state, onAction, onShareLink, onOpenExternalUrl)
    FeedLinksSheetSlot(state, onAction)
    AddUrlOrFeedSheetSlot(state, onAction, onImportDocument)
    PlayerOverlaySheetSlots(state, castState, smartTubeState, onAction)
    AntennaPodImportSheetSlot(state, onImportAntennaPod, onAction)
    CatalogOverlaySheetSlots(
        state,
        smartTubeState.isConnected,
        onAction,
        onShareLink,
        onOpenExternalUrl,
    )
    BoardOverlaySheetSlots(
        state,
        smartTubeState.isConnected,
        onAction,
        onShareLink,
        onOpenExternalUrl,
    )
}

@Composable
private fun EntryContextSheetSlot(
    state: ModalUiState,
    isSmartTubeConnected: Boolean,
    onAction: (MainAction) -> Unit,
    onShareEntry: (InboxEntry) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val contextEntry = state.contextSheetEntry ?: return
    val contextFeed = contextEntry.feedId?.let { id -> state.feeds.firstOrNull { it.id == id } }
    EntryContextBottomSheet(
        entry = contextEntry,
        availableTags = state.tags.map { it.name },
        isInQueue = state.isEntryInQueue(contextEntry.id),
        isInAudioUpNext = state.isEntryInAudioUpNext(contextEntry.id),
        isDownloadingOffline = contextEntry.id in state.inFlightOfflineEntryIds,
        downloadProgress = state.offlineDownloadProgressByEntryId[contextEntry.id],
        isSmartTubeConnected = isSmartTubeConnected,
        hasFeedSettings = contextFeed != null,
        isViewingFeed = contextEntry.feedId != null && state.viewingFeedId == contextEntry.feedId,
        feedAffinitySummary = contextFeed?.computeAffinity()?.summary,
        foundInLinks = state.contextSheetFoundInLinks,
        onAction = onAction,
        onShareEntry = onShareEntry,
        onOpenExternalUrl = onOpenExternalUrl,
    )
}

@Composable
private fun LinkEntrySheetSlot(
    state: ModalUiState,
    onAction: (MainAction) -> Unit,
) {
    val linkModal = state.activeModal.linkEntry ?: return
    val sourceEntry = state.entryById[linkModal.entryId]
    LinkEntryBottomSheet(
        sourceEntryTitle = sourceEntry?.title.orEmpty(),
        sourceEntryUrl = sourceEntry?.url,
        query = linkModal.query,
        candidates = state.linkEntryCandidates,
        mode = linkModal.mode,
        hasUpdates = linkModal.hasUpdates,
        onHasUpdatesChange = { onAction(MainAction.SetLinkEntryHasUpdates(it)) },
        isLoading = state.isLinkEntrySearching,
        errorMessage = state.linkEntryErrorMessage,
        onQueryChange = { onAction(MainAction.UpdateLinkEntryQuery(it)) },
        onLinkTarget = { targetId ->
            when (linkModal.mode) {
                LinkEntrySheetMode.SIMULCAST ->
                    onAction(
                        MainAction.LinkEntries(
                            entryId = linkModal.entryId,
                            targetEntryId = targetId,
                        )
                    )
                LinkEntrySheetMode.REBROADCAST ->
                    onAction(
                        MainAction.LinkRebroadcastEntries(
                            entryId = linkModal.entryId,
                            targetEntryId = targetId,
                            hasUpdates = linkModal.hasUpdates,
                        )
                    )
            }
        },
        onDismiss = { onAction(MainAction.CloseLinkEntrySheet) },
    )
}

@Composable
private fun FeedContextSheetSlot(
    state: ModalUiState,
    onAction: (MainAction) -> Unit,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val feedModal = state.activeModal.feedContext ?: return
    val contextFeed = state.contextSheetFeed ?: return
    val cursor =
        state.feedBackfillCursors.cursorForFeed(
            contextFeed.id,
            contextFeed.url,
            contextFeed.includeShorts,
        )
    val hasMoreBackfill = cursor?.hasMore != false
    FeedContextBottomSheet(
        feed = contextFeed,
        batchDismissSummary = state.feedBatchDismissSummary,
        availableTags = state.tags.map { it.name },
        defaultVolumeBoost = state.settings.defaultVolumeBoost,
        isViewingFeed = state.isViewingContextFeed,
        isRefreshing = state.isContextFeedRefreshing,
        isBackfilling = state.backfillingFeedId == contextFeed.id,
        hasMoreBackfill = hasMoreBackfill,
        isBackfillEnabled = state.backfillingFeedId == null && hasMoreBackfill,
        feedback = feedModal.feedback,
        draftSettlement = feedModal.draftSettlement,
        onDismissFeedback = { onAction(MainAction.ClearFeedContextFeedback) },
        onShareLink = onShareLink,
        onAction = onAction,
        onOpenExternalUrl = onOpenExternalUrl,
    )
}

@Composable
private fun FeedLinksSheetSlot(
    state: ModalUiState,
    onAction: (MainAction) -> Unit,
) {
    val feedLinksModal = state.activeModal.feedLinks ?: return
    FeedLinksBottomSheet(
        overview = state.feedLinksOverview,
        preselectedFeedId = feedLinksModal.preselectedFeedId,
        isLoading = state.isFeedLinksLoading,
        isScanning = state.isScanningSimulcasts,
        isScanningRebroadcasts = state.isScanningRebroadcasts,
        isBusy = state.isFeedLinksBusy,
        errorMessage = state.feedLinksErrorMessage,
        onLinkFeeds = { feedAId, feedBId, staticVideoFeedId ->
            onAction(
                MainAction.LinkFeeds(
                    feedAId = feedAId,
                    feedBId = feedBId,
                    staticVideoFeedId = staticVideoFeedId,
                )
            )
        },
        onUpdateStaticVideo = { feedAId, feedBId, staticVideoFeedId ->
            onAction(
                MainAction.UpdateFeedLinkStaticVideo(
                    feedAId = feedAId,
                    feedBId = feedBId,
                    staticVideoFeedId = staticVideoFeedId,
                )
            )
        },
        onUnlinkFeeds = { feedAId, feedBId, isDismissingSuggestion ->
            onAction(
                MainAction.UnlinkFeeds(
                    feedAId = feedAId,
                    feedBId = feedBId,
                    isDismissingSuggestion = isDismissingSuggestion,
                )
            )
        },
        onScanSimulcasts = { onAction(MainAction.ScanSimulcasts) },
        onScanRebroadcasts = { onAction(MainAction.ScanRebroadcasts) },
        onRetryLoad = { onAction(MainAction.RetryLoadFeedLinks) },
        onDismiss = { onAction(MainAction.CloseFeedLinksSheet) },
        feedback = feedLinksModal.feedback,
        onDismissFeedback = { onAction(MainAction.ClearFeedLinksFeedback) },
    )
}

@Composable
private fun AddUrlOrFeedSheetSlot(
    state: ModalUiState,
    onAction: (MainAction) -> Unit,
    onImportDocument: () -> Unit,
) {
    val addModal = state.activeModal.addUrlOrFeed ?: return
    val defaultMode =
        if (addModal.preferSubscribeFeed || state.activeTab == AppTab.FEEDS) {
            AddSheetMode.SUBSCRIBE_FEED
        } else {
            AddSheetMode.WANT_TO_READ
        }
    AddUrlOrFeedBottomSheet(
        initialUrl = addModal.prefilledUrl,
        initialTitle = addModal.prefilledTitle,
        defaultMode = defaultMode,
        initialHintedFeedType = addModal.hintedFeedType,
        sheetInstanceId = addModal.instanceId,
        isSubmitting = addModal.isSubmitting,
        errorMessage = addModal.errorMessage,
        onClearError = { onAction(MainAction.ClearAddSheetError) },
        onImportDocument = onImportDocument,
        onDismiss = { onAction(MainAction.CloseAddSheet) },
        onSave = { url, title, tags, mode, feedType, showInInbox ->
            val effectiveHint =
                addModal.hintedFeedType?.takeIf {
                    url.trim() == addModal.prefilledUrl.trim() && feedType == null
                }
            onAction(
                MainAction.SaveUrlOrFeed(
                    url = url,
                    titleOverride = title,
                    tagCsv = tags,
                    mode = mode,
                    feedType = feedType,
                    showInInbox = showInInbox,
                    hintedFeedType = effectiveHint,
                )
            )
        },
    )
}

@Composable
private fun PlayerOverlaySheetSlots(
    state: ModalUiState,
    castState: ChromecastUiState,
    smartTubeState: SmartTubeUiState,
    onAction: (MainAction) -> Unit,
) {
    if (state.activeModal.isCastPickerOpen) {
        CastPickerBottomSheet(
            castState = castState,
            smartTubeState = smartTubeState,
            onAction = onAction,
            onDismiss = { onAction(MainAction.CloseCastPicker) },
        )
    }
    if (state.activeModal.isSmartTubeRemoteOpen) {
        SmartTubeRemoteBottomSheet(
            smartTubeState = smartTubeState,
            onAction = onAction,
            onDismiss = { onAction(MainAction.CloseSmartTubeRemote) },
        )
    }
    state.activeModal.smartTubeCastConflict?.let { conflict ->
        SmartTubeCastConflictBottomSheet(
            deviceName = conflict.deviceName,
            currentPlayback = conflict.currentPlayback,
            requested = conflict.requested,
            onAction = onAction,
            onDismiss = { onAction(MainAction.CloseSmartTubeCastConflict) },
        )
    }
    state.activeModal.castAudioConflict?.let { conflict ->
        CastAudioConflictBottomSheet(
            deviceName = conflict.deviceName,
            remoteMedia = conflict.remoteMedia,
            requestedEntryId = conflict.requestedEntryId,
            requestedTitle = conflict.requestedTitle,
            openFullscreenOnConfirm = conflict.openFullscreenOnConfirm,
            onAction = onAction,
            onDismiss = { onAction(MainAction.CloseCastAudioConflict) },
        )
    }
}

@Composable
private fun AntennaPodImportSheetSlot(
    state: ModalUiState,
    onImportAntennaPod: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    val antennaPodModal = state.activeModal.antennaPodImport ?: return
    AntennaPodImportSheet(
        state = antennaPodModal,
        onConfirmImport = { onAction(MainAction.ConfirmAntennaPodImport) },
        onChooseAnotherFile = {
            onAction(MainAction.DismissAntennaPodImport)
            onImportAntennaPod()
        },
        onDismissError = { onAction(MainAction.ClearAntennaPodImportError) },
        onDismiss = { onAction(MainAction.DismissAntennaPodImport) },
    )
}

@Composable
private fun CatalogOverlaySheetSlots(
    state: ModalUiState,
    isSmartTubeConnected: Boolean,
    onAction: (MainAction) -> Unit,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val drawDialog = state.activeModal.drawNoteDialog
    if (drawDialog != null) {
        CollectionDrawNoteModalSheet(
            dialog = drawDialog,
            generator = state.catalog.generatorFor(drawDialog.collectionId),
            onAction = onAction,
        )
    }
    val catalogEntryContext = state.activeModal.catalogEntryContextTarget
    if (catalogEntryContext != null) {
        CatalogEntryContextBottomSheet(
            target = catalogEntryContext,
            state = state,
            onAction = onAction,
            onShareLink = onShareLink,
            onOpenExternalUrl = onOpenExternalUrl,
            isSmartTubeConnected = isSmartTubeConnected,
        )
    }
    val editingEntryId = state.editingCatalogEntryId
    if (editingEntryId != null) {
        EditEntryBottomSheet(entryId = editingEntryId, state = state, onAction = onAction)
    }
    if (state.activeModal.isCreateCustomListOpen) {
        CreateCustomListBottomSheet(
            onDismiss = { onAction(MainAction.CloseCreateListSheet) },
            onCreate = { title ->
                onAction(MainAction.CloseCreateListSheet)
                onAction(MainAction.CreateCustomCatalogList(title))
            },
        )
    }
    QuickLogSheetSlot(state = state, onAction = onAction)
}

@Composable
private fun QuickLogSheetSlot(state: ModalUiState, onAction: (MainAction) -> Unit) {
    val quickLog = state.activeModal.quickLog ?: return
    QuickLogBottomSheet(
        defaultToWant = quickLog.defaultWant,
        targetCollectionId = quickLog.targetCollectionId,
        targetCollectionTitle = quickLog.targetCollectionTitle,
        prefillKind = quickLog.prefillKind,
        prefillTitle = quickLog.prefillTitle,
        prefillCreators = quickLog.prefillCreators,
        prefillReleaseYear = quickLog.prefillReleaseYear,
        existingEntryId = quickLog.existingEntryId,
        prefillThumbnailUrl = quickLog.prefillThumbnailUrl,
        prefillAppleMusicId = quickLog.prefillAppleMusicId,
        prefillReleaseType = quickLog.prefillReleaseType,
        defaultRankAfterLog = quickLog.defaultRankAfterLog,
        onAction = onAction,
    )
}

@Composable
private fun BoardOverlaySheetSlots(
    state: ModalUiState,
    isSmartTubeConnected: Boolean,
    onAction: (MainAction) -> Unit,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    if (state.activeModal.isAddBoardOpen) {
        AddBoardBottomSheet(
            existingBoards = state.boards,
            onDismiss = { onAction(MainAction.CloseAddBoardSheet) },
            onCreateBoard = { adapterType, sectionOrUrl, title, pollInterval ->
                onAction(
                    MainAction.CreateBoard(
                        adapterType = adapterType,
                        sectionOrUrl = sectionOrUrl,
                        title = title,
                        pollInterval = pollInterval,
                    )
                )
            },
        )
    }
    val editBoard = state.editBoardSheetBoard
    if (editBoard != null) {
        EditBoardBottomSheet(
            board = editBoard,
            isRefreshing = editBoard.id in state.refreshingBoardIds,
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    }
    val boardContextTarget = state.activeModal.boardContextTarget
    if (boardContextTarget != null) {
        BoardStoryContextSheetSlot(
            state,
            boardContextTarget,
            isSmartTubeConnected,
            onAction,
            onShareLink,
            onOpenExternalUrl,
        )
    }
}

@Composable
private fun BoardStoryContextSheetSlot(
    state: ModalUiState,
    target: BoardStoryContextTarget,
    isSmartTubeConnected: Boolean,
    onAction: (MainAction) -> Unit,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val liveContextItem =
        resolveLiveBoardReaderItem(state, target.boardId, target.externalId) ?: target.item
    val editableLists =
        remember(state.catalog.lists) { state.catalog.lists.filter(::isEditableManualUserList) }
    BoardStoryContextBottomSheet(
        item = liveContextItem,
        userLists = editableLists,
        onAction = onAction,
        onShareLink = onShareLink,
        onOpenExternalUrl = onOpenExternalUrl,
        isSmartTubeConnected = isSmartTubeConnected,
        isViewingInBoardReader = target.fromBoardReader,
    )
}
