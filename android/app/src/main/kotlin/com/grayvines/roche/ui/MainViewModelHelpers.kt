package com.grayvines.roche.ui

import android.os.Bundle
import androidx.lifecycle.SavedStateHandle
import androidx.savedstate.serialization.decodeFromSavedState
import com.grayvines.roche.core.coreJson
import com.grayvines.roche.data.RepositorySnapshot
import com.grayvines.roche.data.SyncStatusState
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.settings.redactedForUi
import com.grayvines.roche.model.EntryKind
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
        MainAction.OpenSearch -> searchFeature.openSearch()
        MainAction.CloseSearch ->
            applySearchQueryTransition(null, searchFeature, catalogCollectionFeature)
        is MainAction.UpdateSearchQuery ->
            applySearchQueryTransition(action.query, searchFeature, catalogCollectionFeature)
        is MainAction.OpenReader -> openInboxReader(action.entryId, readerFeature, boardsFeature)
        MainAction.CloseReader -> readerFeature.closeReader()
        MainAction.CloseRankSession -> rankSessionFeature.closeSession()
        MainAction.DismissRankInlineNotice -> rankSessionFeature.dismissInlineNotice()
        MainAction.NavigateBackFromScope -> closeActiveReaders(readerFeature, boardsFeature)
        is MainAction.SelectTab,
        is MainAction.FilterByTag,
        is MainAction.FilterByFeed,
        is MainAction.OpenCompanionSection ->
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
): MissingRestoredSelection =
    MissingRestoredSelection(
        readerId =
            restored.selectedReaderEntryId?.takeIf { targetId ->
                snapshot.entries.none { it.id == targetId }
            },
        feedId =
            restored.selectedFeedId?.takeIf { targetFeedId ->
                snapshot.feeds.none { it.id == targetFeedId } &&
                    snapshot.entries.none { it.feedId == targetFeedId }
            },
        boardId =
            restored.selectedBoardId?.takeIf { targetBoardId ->
                snapshot.boards.none { it.id == targetBoardId }
            },
        boardReaderId =
            restored.selectedBoardReaderBoardId?.takeIf { targetBoardId ->
                snapshot.boards.none { it.id == targetBoardId }
            },
    )

internal fun buildInitialMainUiState(
    local: TransientUiState,
    features: FeatureUiSlices,
    cachedSettings: Settings?,
    cachedSnapshot: RepositorySnapshot?,
    syncStatus: SyncStatusState,
): MainUiState {
    if (cachedSnapshot == null) {
        return MainUiState(
            activeTab = local.activeTab,
            activeFilter = local.activeFilter,
            isSearchOpen = features.search.isSearchOpen,
            searchQuery = features.search.searchQuery,
            selectedTag = local.selectedTag,
            selectedFeedId = local.selectedFeedId,
            scopeOriginTab = local.scopeOriginTab,
            selectedReaderEntryId = features.reader.selectedReaderEntryId,
            hydratingEntryIds = features.reader.hydratingEntryIds,
            syncStatus = syncStatus,
            companionSubTab = local.companionSubTab,
            selectedCatalogCollectionId = local.selectedCatalogCollectionId,
            selectedWantCollectionId = local.selectedWantCollectionId,
            selectedBoardId = features.boards.selectedBoardId,
            boardStreamFilter = features.boards.streamFilter,
            boardFilterQuery = features.boards.filterQuery,
            selectedBoardReaderBoardId = features.boards.selectedReaderBoardId,
            selectedBoardReaderExternalId = features.boards.selectedReaderExternalId,
            boardReaderState = features.boards.readerState,
            activeModal = local.activeModal,
            rankSession = features.rankSession,
            isPlayerFullscreenOpen = local.isPlayerFullscreenOpen,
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
        features = features,
        localNetworkTier = local.localNetworkTier,
        syncStatus = syncStatus,
    )
}

internal fun pruneMissingRestoredFeed(
    current: TransientUiState,
    missingFeedId: String?,
): TransientUiState {
    val clearFeed = missingFeedId != null && current.selectedFeedId == missingFeedId
    return if (clearFeed) {
        current.copy(
            selectedFeedId = null,
            scopeOriginTab = current.selectedTag?.let { current.scopeOriginTab },
        )
    } else {
        current
    }
}
