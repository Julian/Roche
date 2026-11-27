package com.grayvines.roche.ui

import com.grayvines.roche.model.AppTab

internal fun reduceUiAction(
    state: TransientUiState,
    action: MainAction.Ui,
): TransientUiState =
    when (action) {
        is MainAction.NavigationUi -> reduceNavigationUiAction(state, action)
        is MainAction.OverlayUi -> reduceOverlayUiAction(state, action)
        is MainAction.PlayerChromeUi -> reducePlayerChromeUiAction(state, action)
        is MainAction.CatalogUi -> reduceCatalogUiAction(state, action)
        is MainAction.BoardUi -> reduceBoardModalAction(state, action)
    }

private fun reduceNavigationUiAction(
    state: TransientUiState,
    action: MainAction.NavigationUi,
): TransientUiState =
    when (action) {
        is MainAction.SelectTab -> reduceSelectTab(state, action.tab)
        MainAction.ResetSettingsToHub -> state
        is MainAction.SelectFilter -> state.copy(activeFilter = action.filter)
        is MainAction.FilterByTag ->
            state.copy(
                activeTab = AppTab.INBOX,
                selectedTag = action.tagName,
                selectedFeedId = null,
                scopeOriginTab = resolveNextScopeOriginTab(state, action.tagName != null),
                activeModal = state.activeModal.keepOnlyPlayerSheet(),
            )
        is MainAction.FilterByFeed ->
            state.copy(
                activeTab = AppTab.INBOX,
                selectedFeedId = action.feedId,
                selectedTag = null,
                scopeOriginTab = resolveNextScopeOriginTab(state, action.feedId != null),
                activeModal = state.activeModal.keepOnlyPlayerSheet(),
            )
        MainAction.NavigateBackFromScope ->
            state.copy(
                activeTab = state.scopeOriginTab ?: AppTab.HOME,
                selectedFeedId = null,
                selectedTag = null,
                scopeOriginTab = null,
                activeModal = state.activeModal.keepOnlyPlayerSheet(),
            )
    }

private fun reduceSelectTab(state: TransientUiState, tab: AppTab): TransientUiState =
    state.copy(
        activeTab = tab,
        selectedCatalogCollectionId =
            if (tab == AppTab.LISTS && state.activeTab == AppTab.LISTS) {
                null
            } else {
                state.selectedCatalogCollectionId
            },
        activeModal = state.activeModal.keepOnlyPlayerSheet(),
        selectedFeedId = null,
        selectedTag = null,
        scopeOriginTab = null,
    )

internal fun resolveNextScopeOriginTab(state: TransientUiState, hasNewScope: Boolean): AppTab? =
    when {
        !hasNewScope -> null
        state.activeTab != AppTab.INBOX -> state.activeTab
        else -> state.scopeOriginTab ?: AppTab.INBOX
    }

private fun reduceOverlayUiAction(
    state: TransientUiState,
    action: MainAction.OverlayUi,
): TransientUiState =
    when (action) {
        is MainAction.UpdateSearchQuery,
        MainAction.CloseSearch,
        MainAction.CloseReader -> state
        MainAction.OpenSearch -> state.copy(activeModal = state.activeModal.keepOnlyPlayerSheet())
        is MainAction.OpenReader -> reduceOpenReader(state, action)
        is MainAction.OpenContextSheet ->
            state.copy(activeModal = ActiveModalSheet.EntryContext(action.entryId))
        MainAction.CloseContextSheet ->
            state.copy(activeModal = state.activeModal.clearEntryContext())
        is MainAction.OpenFeedContextSheet ->
            state.copy(activeModal = ActiveModalSheet.FeedContext(action.feedId))
        MainAction.CloseFeedContextSheet ->
            state.copy(activeModal = state.activeModal.clearFeedContext())
        is MainAction.OpenAddSheet ->
            state.copy(
                activeModal =
                    ActiveModalSheet.AddUrlOrFeed(
                        prefilledUrl = action.prefilledUrl,
                        prefilledTitle = action.prefilledTitle,
                        preferSubscribeFeed = action.preferSubscribeFeed,
                    )
            )
        MainAction.CloseAddSheet -> state.copy(activeModal = state.activeModal.clearAddSheet())
        MainAction.DismissMessages -> state.copy(undoEvent = null, statusBanner = null)
    }

private fun reduceOpenReader(
    state: TransientUiState,
    action: MainAction.OpenReader,
): TransientUiState =
    state.copy(
        isPlayerFullscreenOpen =
            if (action.forceArticleView) false else state.isPlayerFullscreenOpen,
        activeModal =
            if (action.forceArticleView) {
                null
            } else {
                state.activeModal.keepOnlyPlayerSheet()
            },
    )

private fun reducePlayerChromeUiAction(
    state: TransientUiState,
    action: MainAction.PlayerChromeUi,
): TransientUiState =
    when (action) {
        MainAction.OpenFullscreenPlayer -> state.copy(isPlayerFullscreenOpen = true)
        MainAction.CloseFullscreenPlayer ->
            state.copy(
                isPlayerFullscreenOpen = false,
                activeModal = state.activeModal.clearIfPlayerSheet(),
            )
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
        is MainAction.OpenCompanionSection -> reduceOpenCompanionSection(state, action)
        is MainAction.SelectCompanionSubTab -> state.copy(companionSubTab = action.subTab)
        is MainAction.SelectCatalogCollection ->
            state.copy(selectedCatalogCollectionId = action.collectionId)
        is MainAction.SelectWantCollection ->
            state.copy(selectedWantCollectionId = action.collectionId)
        is MainAction.LaunchCollectionDraw,
        is MainAction.EnrichAndLaunchMusicDraw,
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
        is MainAction.OpenCatalogDetailSheet ->
            state.copy(activeModal = state.activeModal.openCatalogDetail(action.entryId))
        MainAction.PopCatalogDetailSheet ->
            state.copy(activeModal = state.activeModal.popCatalogDetail())
        MainAction.CloseCatalogDetailSheet ->
            state.copy(activeModal = state.activeModal.closeCatalogDetail())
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
                    )
            )
        MainAction.CloseQuickLogSheet -> state.copy(activeModal = state.activeModal.clearQuickLog())
        is MainAction.OpenDrawNoteDialog ->
            state.copy(
                activeModal =
                    ActiveModalSheet.DrawNote(DrawNoteDialogState(action.collectionId, action.mode))
            )
        MainAction.CloseDrawNoteDialog ->
            state.copy(activeModal = state.activeModal.clearDrawNote())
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
                        )
                    )
            )
        MainAction.CloseBoardStoryContextSheet ->
            state.copy(activeModal = state.activeModal.clearBoardContext())
        is MainAction.OpenBoardReader ->
            state.copy(activeModal = state.activeModal.keepOnlyPlayerSheet())
        else -> state
    }

internal fun pushCatalogDetailEntry(stack: List<String>, entryId: String): List<String> {
    if (entryId.isBlank()) return stack
    if (stack.lastOrNull() == entryId) return stack
    val existingIdx = stack.indexOf(entryId)
    val next =
        if (existingIdx >= 0) {
            stack.subList(0, existingIdx + 1)
        } else {
            (stack + entryId).takeLast(MAX_CATALOG_DETAIL_STACK_DEPTH)
        }
    return next
}

private fun reduceOpenCompanionSection(
    state: TransientUiState,
    action: MainAction.OpenCompanionSection,
): TransientUiState {
    val targetTab =
        when (action.subTab) {
            CompanionSubTab.LISTS -> AppTab.LISTS
            CompanionSubTab.DIARY -> AppTab.DIARY
            CompanionSubTab.WANT -> AppTab.QUEUE
        }
    return state.copy(
        activeTab = targetTab,
        companionSubTab = action.subTab,
        selectedCatalogCollectionId =
            if (action.subTab == CompanionSubTab.LISTS) {
                action.collectionId
            } else {
                state.selectedCatalogCollectionId
            },
        selectedWantCollectionId =
            if (action.subTab == CompanionSubTab.WANT && action.collectionId != null) {
                action.collectionId
            } else {
                state.selectedWantCollectionId
            },
        activeModal = state.activeModal.keepOnlyPlayerSheet(),
        selectedFeedId = null,
        selectedTag = null,
        scopeOriginTab = null,
    )
}

private const val MAX_CATALOG_DETAIL_STACK_DEPTH = 12
