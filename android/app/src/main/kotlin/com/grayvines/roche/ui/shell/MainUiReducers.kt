package com.grayvines.roche.ui.shell

import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.InboxFormatFilter
import com.grayvines.roche.ui.boards.BoardStoryContextTarget
import com.grayvines.roche.ui.feeds.FeedsFilterState

internal fun reduceUiAction(
    state: TransientUiState,
    action: MainAction.Ui,
    currentTab: AppTab = AppTab.HOME,
    isFeedScoped: Boolean = false,
): TransientUiState =
    when (action) {
        is MainAction.NavigationUi ->
            reduceNavigationUiAction(state, action, currentTab, isFeedScoped)
        is MainAction.OverlayUi -> reduceOverlayUiAction(state, action)
        is MainAction.PlayerChromeUi -> reducePlayerChromeUiAction(state, action)
        is MainAction.CatalogUi -> reduceCatalogUiAction(state, action)
        is MainAction.BoardUi -> reduceBoardModalAction(state, action)
        is MainAction.FeedsUi -> reduceFeedsUiAction(state, action)
    }

private fun reduceFeedsUiAction(
    state: TransientUiState,
    action: MainAction.FeedsUi,
): TransientUiState =
    when (action) {
        is MainAction.SelectFeedStatusFilter ->
            state.copy(feedsFilter = state.feedsFilter.copy(statusFilter = action.filter))
        is MainAction.SelectFeedTypeFilter ->
            state.copy(feedsFilter = state.feedsFilter.copy(typeFilter = action.filter))
        is MainAction.SetShowArchivedFeeds ->
            state.copy(feedsFilter = state.feedsFilter.copy(showArchived = action.show))
        is MainAction.SetShowFinishedPodcasts ->
            state.copy(feedsFilter = state.feedsFilter.copy(showFinished = action.show))
        is MainAction.UpdateFeedsSearchQuery ->
            state.copy(feedsFilter = state.feedsFilter.copy(searchQuery = action.query))
        MainAction.ClearFeedsFilters -> state.copy(feedsFilter = FeedsFilterState())
    }

private fun reduceNavigationUiAction(
    state: TransientUiState,
    action: MainAction.NavigationUi,
    currentTab: AppTab,
    isFeedScoped: Boolean,
): TransientUiState =
    when (action) {
        is MainAction.SelectTab ->
            state.copy(
                selectedCatalogCollectionId =
                    if (action.tab == AppTab.LISTS && currentTab == AppTab.LISTS) {
                        null
                    } else {
                        state.selectedCatalogCollectionId
                    },
                activeModal = null,
                scopedFeedFilter = null,
                scopedFeedFormatFilter = null,
            )
        is MainAction.OpenSettingsSubpage ->
            state.copy(
                activeModal = null,
                scopedFeedFilter = null,
                scopedFeedFormatFilter = null,
            )
        MainAction.CloseSettingsSubpage,
        MainAction.ResetSettingsToHub,
        MainAction.LoadMoreInbox -> state
        is MainAction.SelectFilter ->
            if (isFeedScoped) {
                state.copy(scopedFeedFilter = action.filter)
            } else {
                state.copy(activeFilter = action.filter)
            }
        is MainAction.SelectInboxFormatFilter ->
            if (isFeedScoped) {
                state.copy(scopedFeedFormatFilter = action.formatFilter)
            } else {
                state.copy(activeFormatFilter = action.formatFilter)
            }
        is MainAction.FilterByFeed ->
            state.copy(
                activeModal = null,
                scopedFeedFilter = null,
                scopedFeedFormatFilter = action.feedId?.let { InboxFormatFilter.ALL },
            )
        is MainAction.FilterByTag,
        MainAction.NavigateBackFromScope ->
            state.copy(
                activeModal = null,
                scopedFeedFilter = null,
                scopedFeedFormatFilter = null,
            )
    }

private fun reduceOverlayUiAction(
    state: TransientUiState,
    action: MainAction.OverlayUi,
): TransientUiState =
    when (action) {
        is MainAction.UpdateSearchQuery,
        MainAction.CloseSearch,
        MainAction.CloseReader -> state
        MainAction.OpenSearch,
        is MainAction.OpenReader -> state.copy(activeModal = null)
        MainAction.DismissMessages -> state.copy(undoEvent = null, statusBanner = null)
        is MainAction.ShowStatusMessage ->
            state.copy(
                undoEvent = null,
                statusBanner = action.message,
                messageSequence = state.messageSequence + 1,
            )
        is MainAction.OpenLinkEntrySheet ->
            state.copy(activeModal = ActiveModalSheet.LinkEntry(action.entryId, mode = action.mode))
        MainAction.CloseLinkEntrySheet ->
            state.copy(activeModal = state.activeModal.clearLinkEntry())
        is MainAction.UpdateLinkEntryQuery -> reduceUpdateLinkEntryQuery(state, action.query)
        is MainAction.SetLinkEntryHasUpdates ->
            reduceSetLinkEntryHasUpdates(state, action.hasUpdates)
        is MainAction.OpenFeedLinksSheet ->
            state.copy(activeModal = ActiveModalSheet.FeedLinks(action.preselectedFeedId))
        MainAction.ClearFeedLinksFeedback -> reduceClearFeedLinksFeedback(state)
        MainAction.CloseFeedLinksSheet ->
            state.copy(activeModal = state.activeModal.clearFeedLinks())
        MainAction.RetryLoadFeedLinks -> reduceRetryLoadFeedLinks(state)
        else -> reduceCoreOverlayModalAction(state, action)
    }

private fun reduceUpdateLinkEntryQuery(state: TransientUiState, query: String): TransientUiState {
    val current = state.activeModal as? ActiveModalSheet.LinkEntry
    return if (current != null && current.query != query) {
        state.copy(activeModal = current.copy(query = query))
    } else {
        state
    }
}

private fun reduceSetLinkEntryHasUpdates(
    state: TransientUiState,
    hasUpdates: Boolean,
): TransientUiState {
    val current = state.activeModal as? ActiveModalSheet.LinkEntry
    return if (current != null && current.hasUpdates != hasUpdates) {
        state.copy(activeModal = current.copy(hasUpdates = hasUpdates))
    } else {
        state
    }
}

private fun reduceRetryLoadFeedLinks(state: TransientUiState): TransientUiState {
    val current = state.activeModal as? ActiveModalSheet.FeedLinks
    return if (current != null) {
        state.copy(activeModal = current.copy(retryToken = current.retryToken + 1, feedback = null))
    } else {
        state
    }
}

private fun reduceClearFeedLinksFeedback(state: TransientUiState): TransientUiState {
    val current = state.activeModal as? ActiveModalSheet.FeedLinks
    return if (current != null && current.feedback != null) {
        state.copy(activeModal = current.copy(feedback = null))
    } else {
        state
    }
}

private fun reduceClearAntennaPodImportError(state: TransientUiState): TransientUiState {
    val current = state.activeModal as? ActiveModalSheet.AntennaPodImport
    return if (current != null && current.errorMessage != null) {
        state.copy(activeModal = current.copy(errorMessage = null))
    } else {
        state
    }
}

private fun reduceClearAddSheetError(state: TransientUiState): TransientUiState {
    val current = state.activeModal as? ActiveModalSheet.AddUrlOrFeed
    return if (current != null && current.errorMessage != null) {
        state.copy(activeModal = current.copy(errorMessage = null))
    } else {
        state
    }
}

private fun reduceClearFeedContextFeedback(state: TransientUiState): TransientUiState {
    val current = state.activeModal as? ActiveModalSheet.FeedContext
    return if (current != null && current.feedback != null) {
        state.copy(activeModal = current.copy(feedback = null))
    } else {
        state
    }
}

private fun reduceCoreOverlayModalAction(
    state: TransientUiState,
    action: MainAction.OverlayUi,
): TransientUiState =
    when (action) {
        is MainAction.OpenContextSheet ->
            state.copy(activeModal = ActiveModalSheet.EntryContext(action.entryId))
        MainAction.CloseContextSheet ->
            state.copy(activeModal = state.activeModal.clearEntryContext())
        is MainAction.OpenFeedContextSheet ->
            state.copy(activeModal = ActiveModalSheet.FeedContext(action.feedId))
        MainAction.ClearFeedContextFeedback -> reduceClearFeedContextFeedback(state)
        MainAction.CloseFeedContextSheet ->
            state.copy(activeModal = state.activeModal.clearFeedContext())
        is MainAction.OpenAddSheet ->
            state.copy(
                activeModal =
                    ActiveModalSheet.AddUrlOrFeed(
                        prefilledUrl = action.prefilledUrl,
                        prefilledTitle = action.prefilledTitle,
                        preferSubscribeFeed = action.preferSubscribeFeed,
                        hintedFeedType = action.hintedFeedType,
                        errorMessage = action.initialErrorMessage,
                        instanceId = state.nextAddSheetInstanceId,
                    ),
                nextAddSheetInstanceId = state.nextAddSheetInstanceId + 1L,
            )
        MainAction.ClearAddSheetError -> reduceClearAddSheetError(state)
        MainAction.ClearAntennaPodImportError -> reduceClearAntennaPodImportError(state)
        MainAction.CloseAddSheet -> state.copy(activeModal = state.activeModal.clearAddSheet())
        else -> reduceCastOverlayModalAction(state, action)
    }

private fun reduceCastOverlayModalAction(
    state: TransientUiState,
    action: MainAction.OverlayUi,
): TransientUiState =
    when (action) {
        MainAction.OpenCastPicker -> state.copy(activeModal = ActiveModalSheet.CastPicker)
        MainAction.CloseCastPicker -> state.copy(activeModal = state.activeModal.clearCastPicker())
        MainAction.OpenSmartTubeRemote -> state.copy(activeModal = ActiveModalSheet.SmartTubeRemote)
        MainAction.CloseSmartTubeRemote ->
            state.copy(activeModal = state.activeModal.clearSmartTubeRemote())
        MainAction.CloseSmartTubeCastConflict ->
            state.copy(activeModal = state.activeModal.clearSmartTubeCastConflict())
        MainAction.CloseCastAudioConflict ->
            state.copy(activeModal = state.activeModal.clearCastAudioConflict())
        else -> state
    }

private fun reducePlayerChromeUiAction(
    state: TransientUiState,
    action: MainAction.PlayerChromeUi,
): TransientUiState =
    when (action) {
        MainAction.OpenFullscreenPlayer ->
            state.copy(activeModal = state.activeModal.keepOnlyPlayerSheet())
        MainAction.CloseFullscreenPlayer ->
            state.copy(activeModal = state.activeModal.clearIfPlayerSheet())
        is MainAction.SetPlayerSpeedSheetOpen ->
            state.copy(
                activeModal =
                    if (action.open) {
                        ActiveModalSheet.PlayerSpeed
                    } else if (state.activeModal is ActiveModalSheet.PlayerSpeed) {
                        null
                    } else {
                        state.activeModal
                    }
            )
        is MainAction.SelectPlayerDrawerTab ->
            state.copy(
                activeModal =
                    action.tab?.let(ActiveModalSheet::PlayerDrawer)
                        ?: if (state.activeModal is ActiveModalSheet.PlayerDrawer) {
                            null
                        } else {
                            state.activeModal
                        }
            )
    }

private fun reduceCatalogUiAction(
    state: TransientUiState,
    action: MainAction.CatalogUi,
): TransientUiState =
    when (action) {
        is MainAction.OpenCatalogCollection ->
            state.copy(
                selectedCatalogCollectionId = action.collectionId,
                activeModal = null,
                scopedFeedFilter = null,
                scopedFeedFormatFilter = null,
            )
        is MainAction.OpenWantQueue ->
            state.copy(
                activeModal = null,
                scopedFeedFilter = null,
                scopedFeedFormatFilter = null,
            )
        is MainAction.SelectCatalogCollection ->
            state.copy(selectedCatalogCollectionId = action.collectionId)
        is MainAction.LaunchCollectionDraw,
        is MainAction.EnrichAndLaunchMusicDraw,
        is MainAction.PlayMusicTrack,
        is MainAction.SetDiaryStatusFilter,
        is MainAction.SetDiaryYearFilter,
        is MainAction.SetDiaryKindFilter,
        MainAction.LoadMoreDiary,
        MainAction.LoadMoreCatalogDetailLogs,
        is MainAction.SetCatalogCollectionKindFilter,
        is MainAction.SetStarredKindFilter,
        MainAction.LoadMoreStarredCollection -> state
        else -> reduceCatalogSheetUiAction(state, action)
    }

private fun reduceCatalogSheetUiAction(
    state: TransientUiState,
    action: MainAction.CatalogUi,
): TransientUiState =
    when (action) {
        is MainAction.OpenCatalogDetail -> state.copy(activeModal = null)
        MainAction.PopCatalogDetail,
        MainAction.CloseCatalogDetail -> state
        is MainAction.OpenCatalogEntryContextSheet ->
            state.copy(activeModal = ActiveModalSheet.CatalogEntryContext(action.target))
        MainAction.CloseCatalogEntryContextSheet ->
            state.copy(activeModal = state.activeModal.clearCatalogEntryContext())
        is MainAction.OpenEditEntrySheet ->
            state.copy(activeModal = state.activeModal.openEditEntry(action.entryId))
        MainAction.CloseEditEntrySheet ->
            state.copy(activeModal = state.activeModal.closeEditEntry())
        is MainAction.OpenQuickLogSheet ->
            state.copy(
                activeModal =
                    ActiveModalSheet.QuickLog(
                        defaultWant = action.defaultToWant,
                        targetCollectionId = action.targetCollectionId,
                        targetCollectionTitle = action.targetCollectionTitle,
                        prefillKind = action.prefillKind,
                        prefillTitle = action.prefillTitle,
                        prefillCreators = action.prefillCreators,
                        prefillReleaseYear = action.prefillReleaseYear,
                        existingEntryId = action.existingEntryId,
                        prefillThumbnailUrl = action.prefillThumbnailUrl,
                        prefillAppleMusicId = action.prefillAppleMusicId,
                        prefillReleaseType = action.prefillReleaseType,
                        defaultRankAfterLog = action.defaultRankAfterLog,
                    )
            )
        MainAction.CloseQuickLogSheet -> state.copy(activeModal = state.activeModal.clearQuickLog())
        else -> reduceCatalogDialogUiAction(state, action)
    }

private fun reduceCatalogDialogUiAction(
    state: TransientUiState,
    action: MainAction.CatalogUi,
): TransientUiState =
    when (action) {
        is MainAction.OpenDrawNoteDialog ->
            state.copy(
                activeModal =
                    ActiveModalSheet.DrawNote(DrawNoteDialogState(action.collectionId, action.mode))
            )
        MainAction.CloseDrawNoteDialog ->
            state.copy(activeModal = state.activeModal.clearDrawNote())
        MainAction.OpenCreateListSheet ->
            state.copy(activeModal = ActiveModalSheet.CreateCustomList)
        MainAction.CloseCreateListSheet ->
            state.copy(activeModal = state.activeModal.clearCreateCustomList())
        else -> state
    }

private fun reduceBoardModalAction(
    state: TransientUiState,
    action: MainAction.BoardUi,
): TransientUiState =
    when (action) {
        is MainAction.SelectBoard -> state.copy(activeModal = state.activeModal.clearBoardContext())
        MainAction.OpenAddBoardSheet -> state.copy(activeModal = ActiveModalSheet.AddBoard)
        MainAction.CloseAddBoardSheet -> state.copy(activeModal = state.activeModal.clearAddBoard())
        is MainAction.OpenEditBoardSheet ->
            state.copy(activeModal = ActiveModalSheet.EditBoard(action.boardId))
        MainAction.CloseEditBoardSheet ->
            state.copy(activeModal = state.activeModal.clearEditBoard())
        is MainAction.OpenBoardStoryContextSheet ->
            state.copy(
                activeModal =
                    ActiveModalSheet.BoardStoryContext(
                        BoardStoryContextTarget(
                            boardId = action.boardId,
                            externalId = action.externalId,
                            item = action.item,
                            fromBoardReader = action.fromBoardReader,
                        )
                    )
            )
        MainAction.CloseBoardStoryContextSheet ->
            state.copy(activeModal = state.activeModal.clearBoardContext())
        is MainAction.OpenBoardReader -> state.copy(activeModal = null)
        else -> state
    }
