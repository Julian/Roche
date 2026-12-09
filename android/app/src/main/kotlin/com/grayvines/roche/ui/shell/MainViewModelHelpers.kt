package com.grayvines.roche.ui.shell

import android.os.Bundle
import androidx.lifecycle.SavedStateHandle
import androidx.savedstate.serialization.decodeFromSavedState
import com.grayvines.roche.core.coreJson
import com.grayvines.roche.data.RepositorySnapshot
import com.grayvines.roche.data.SyncStatusState
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.settings.redactedForUi
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.boards.BoardsFeatureModel
import com.grayvines.roche.ui.catalog.CatalogCollectionFeatureModel
import com.grayvines.roche.ui.ranking.RankSessionFeatureModel
import com.grayvines.roche.ui.reader.ReaderFeatureModel
import com.grayvines.roche.ui.search.SearchFeatureModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal fun restoreSavedNavigationState(
    savedStateHandle: SavedStateHandle
): SavedNavigationUiState? {
    val savedBundle = savedStateHandle.remove<Bundle>(MainViewModel.SAVED_NAV_STATE_KEY)
    if (savedBundle != null) {
        runCatching { decodeFromSavedState(SavedNavigationUiState.serializer(), savedBundle) }
            .getOrNull()
            ?.let {
                return it
            }
    }
    val savedJson = savedStateHandle.remove<String>(MainViewModel.SAVED_NAV_JSON_KEY)
    return savedJson?.let { raw ->
        runCatching { coreJson.decodeFromString(SavedNavigationUiState.serializer(), raw) }
            .getOrNull()
    }
}

internal fun dispatchNavigationTransition(
    action: MainAction.Ui,
    navController: RocheNavController,
    activeAudioEntryId: String?,
) {
    when (action) {
        is MainAction.SelectTab -> navController.selectTab(action.tab)
        is MainAction.OpenSettingsSubpage -> navController.openSettingsSubpage(action.page)
        MainAction.CloseSettingsSubpage -> navController.closeSettingsSubpage()
        MainAction.ResetSettingsToHub -> navController.resetSettingsToHub()
        is MainAction.FilterByTag -> navController.filterByTag(action.tagName)
        is MainAction.FilterByFeed -> navController.filterByFeed(action.feedId)
        MainAction.NavigateBackFromScope -> navController.navigateBackFromScope()
        is MainAction.OpenCatalogCollection -> navController.selectTab(AppTab.LISTS)
        is MainAction.OpenWantQueue -> navController.selectTab(AppTab.QUEUE)
        else -> dispatchOverlayNavigation(action, navController, activeAudioEntryId)
    }
}

private fun dispatchOverlayNavigation(
    action: MainAction.Ui,
    navController: RocheNavController,
    activeAudioEntryId: String?,
) {
    when (action) {
        MainAction.OpenSearch -> navController.openSearch()
        MainAction.CloseSearch -> navController.closeSearch()
        is MainAction.OpenReader -> navController.openReader(action.entryId)
        MainAction.CloseReader -> navController.closeReader()
        is MainAction.OpenBoardReader ->
            navController.openBoardReader(action.boardId, action.externalId)
        MainAction.CloseBoardReader -> navController.closeBoardReader()
        MainAction.OpenFullscreenPlayer ->
            activeAudioEntryId?.let { navController.openFullscreenPlayer(it) }
        MainAction.CloseFullscreenPlayer -> navController.closeFullscreenPlayer()
        else -> Unit
    }
}

@Suppress("LongParameterList")
internal fun dispatchFeatureUiTransition(
    action: MainAction.Ui,
    boardsFeature: BoardsFeatureModel,
    readerFeature: ReaderFeatureModel,
    searchFeature: SearchFeatureModel,
    rankSessionFeature: RankSessionFeatureModel,
    catalogCollectionFeature: CatalogCollectionFeatureModel,
) {
    when (action) {
        is MainAction.BoardUi -> applyBoardUiTransition(action, readerFeature, boardsFeature)
        MainAction.OpenSearch -> openSearchOverlay(readerFeature, boardsFeature, searchFeature)
        MainAction.CloseSearch ->
            applySearchQueryTransition(null, searchFeature, catalogCollectionFeature)
        is MainAction.UpdateSearchQuery ->
            applySearchQueryTransition(action.query, searchFeature, catalogCollectionFeature)
        is MainAction.OpenReader -> openInboxReader(action.entryId, readerFeature, boardsFeature)
        MainAction.CloseReader -> readerFeature.closeReader()
        MainAction.CloseRankSession -> rankSessionFeature.closeSession()
        MainAction.DismissRankInlineNotice -> rankSessionFeature.dismissInlineNotice()
        is MainAction.SelectTab,
        is MainAction.OpenSettingsSubpage,
        is MainAction.FilterByTag,
        is MainAction.FilterByFeed,
        MainAction.NavigateBackFromScope,
        is MainAction.OpenCatalogCollection,
        is MainAction.OpenWantQueue ->
            closeActiveReaders(
                readerFeature = readerFeature,
                boardsFeature = boardsFeature,
                searchFeature = searchFeature,
                catalogCollectionFeature = catalogCollectionFeature,
            )
        else -> Unit
    }
}

private fun applyBoardUiTransition(
    action: MainAction.BoardUi,
    readerFeature: ReaderFeatureModel,
    boardsFeature: BoardsFeatureModel,
) {
    if (action is MainAction.OpenBoardReader) {
        readerFeature.closeReader()
    }
    boardsFeature.handleUiAction(action)
}

private fun applySearchQueryTransition(
    query: String?,
    searchFeature: SearchFeatureModel,
    catalogCollectionFeature: CatalogCollectionFeatureModel,
) {
    catalogCollectionFeature.resetBrowseCatalogLimit()
    if (query == null) {
        searchFeature.closeSearch()
    } else {
        searchFeature.updateSearchQuery(query)
    }
}

private fun openSearchOverlay(
    readerFeature: ReaderFeatureModel,
    boardsFeature: BoardsFeatureModel,
    searchFeature: SearchFeatureModel,
) {
    closeActiveReaders(readerFeature, boardsFeature)
    searchFeature.openSearch()
}

private fun openInboxReader(
    entryId: String,
    readerFeature: ReaderFeatureModel,
    boardsFeature: BoardsFeatureModel,
) {
    boardsFeature.cancelBoardReaderLoad()
    boardsFeature.clearBoardReaderState()
    readerFeature.openReader(entryId)
}

private fun closeActiveReaders(
    readerFeature: ReaderFeatureModel,
    boardsFeature: BoardsFeatureModel,
    searchFeature: SearchFeatureModel? = null,
    catalogCollectionFeature: CatalogCollectionFeatureModel? = null,
) {
    if (searchFeature != null && catalogCollectionFeature != null) {
        applySearchQueryTransition(null, searchFeature, catalogCollectionFeature)
    }
    readerFeature.closeReader()
    boardsFeature.cancelBoardReaderLoad()
    boardsFeature.clearBoardReaderState()
}

internal suspend fun observeSettledStarEntries(
    snapshotFlow: Flow<RepositorySnapshot>,
    onSettled: (Map<String, Boolean>) -> Unit,
) {
    snapshotFlow
        .map { snap -> snap.entries.associate { it.id to it.isFavorite } }
        .distinctUntilChanged()
        .collect(onSettled)
}

internal suspend fun prewarmAlbumDraws(
    snapshotFlow: Flow<RepositorySnapshot>,
    onPrewarm: suspend (CollectionDrawSnapshot) -> Unit,
) {
    snapshotFlow
        .map { snap ->
            snap.catalog.generators
                .filter { it.enabled }
                .mapNotNull { it.currentDraw }
                .filter { it.kind == EntryKind.ALBUM }
        }
        .distinctUntilChanged()
        .collect { draws -> draws.forEach { draw -> onPrewarm(draw) } }
}

internal fun findMissingRestoredSelection(
    restored: SavedNavigationUiState,
    snapshot: RepositorySnapshot,
): MissingRestoredSelection {
    val stack = restored.resolveInitialBackStack()
    val boardReader = stack.selectedBoardReader
    return MissingRestoredSelection(
        readerId =
            stack.selectedReaderEntryId?.takeIf { targetId ->
                snapshot.entries.none { it.id == targetId }
            },
        feedId =
            stack.selectedFeedId?.takeIf { targetFeedId ->
                snapshot.feeds.none { it.id == targetFeedId } &&
                    snapshot.entries.none { it.feedId == targetFeedId }
            },
        boardId =
            restored.selectedBoardId?.takeIf { targetBoardId ->
                snapshot.boards.none { it.id == targetBoardId }
            },
        boardReaderId =
            boardReader?.boardId?.takeIf { targetBoardId ->
                snapshot.boards.none { it.id == targetBoardId }
            },
    )
}

@Suppress("LongParameterList")
internal fun buildInitialMainUiState(
    local: TransientUiState,
    navBackStack: List<RocheNavKey>,
    features: FeatureUiSlices,
    cachedSettings: Settings?,
    cachedSnapshot: RepositorySnapshot?,
    syncStatus: SyncStatusState,
): MainUiState {
    val boardReader = navBackStack.selectedBoardReader
    val activeBoardReaderState =
        features.boards.readerState?.takeIf {
            boardReader != null &&
                it.boardId == boardReader.boardId &&
                it.externalId == boardReader.externalId
        }
    if (cachedSnapshot == null) {
        return MainUiState(
            activeTab = navBackStack.activeTab,
            activeFilter = local.activeFilter,
            activeFormatFilter = local.activeFormatFilter,
            isSearchOpen = navBackStack.isSearchOpen,
            searchQuery = features.search.searchQuery,
            selectedTag = navBackStack.selectedTag,
            selectedFeedId = navBackStack.selectedFeedId,
            scopeOriginTab = navBackStack.scopeOriginTab,
            selectedReaderEntryId = navBackStack.selectedReaderEntryId,
            hydratingEntryIds = features.reader.activeHydratingIds,
            readerContentResetSeq = features.reader.contentResetSeq,
            syncStatus = syncStatus,
            selectedCatalogCollectionId = local.selectedCatalogCollectionId,
            selectedWantCollectionId = local.selectedWantCollectionId,
            selectedBoardId = features.boards.selectedBoardId,
            boardStreamFilter = features.boards.streamFilter,
            boardFilterQuery = features.boards.filterQuery,
            selectedBoardReaderBoardId = boardReader?.boardId,
            selectedBoardReaderExternalId = boardReader?.externalId,
            boardReaderState = activeBoardReaderState,
            retainedBoardReader = features.boards.retainedBoardReader,
            activeModal = local.activeModal,
            rankSession = features.rankSession,
            isPlayerFullscreenOpen = navBackStack.isPlayerFullscreenOpen,
            navBackStack = navBackStack,
            localNetworkTier = local.localNetworkTier,
            settings = (cachedSettings ?: Settings()).redactedForUi(),
            hasBearerToken = cachedSettings?.bearerToken?.isNotBlank() == true,
            isInitialLoading = true,
        )
    }
    return buildMainUiState(
        snapshot = cachedSnapshot,
        settings = cachedSettings ?: Settings(),
        local = local,
        navBackStack = navBackStack,
        features = features,
        localNetworkTier = local.localNetworkTier,
        syncStatus = syncStatus,
    )
}
