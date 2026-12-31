package com.grayvines.roche.ui.search

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.grayvines.roche.data.WorkspaceSearchResult
import com.grayvines.roche.data.catalog.CatalogSearchPageResult
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.media.OfflineDownloadProgress
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.TagItem
import com.grayvines.roche.playback.findNextQueuedAudioEntry
import com.grayvines.roche.ui.shell.MainAction
import kotlinx.coroutines.flow.StateFlow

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
    val feeds: List<FeedItem> = emptyList(),
    val feedsLoaded: Boolean = false,
    val subscribedFeedIds: Set<String> = emptySet(),
    val tags: List<TagItem> = emptyList(),
    val audioQueueEntryIds: List<String> = emptyList(),
    val inFlightOfflineEntryIds: Set<String> = emptySet(),
    val offlineDownloadProgressByEntryId: Map<String, OfflineDownloadProgress> = emptyMap(),
    val totalLiveEntryCount: Int? = null,
    val settings: Settings = Settings(),
)

@Composable
internal fun SearchDestination(
    searchStateFlow: StateFlow<SearchUiState>,
    activeAudioEntryId: String?,
    searchListState: LazyListState,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val state by searchStateFlow.collectAsStateWithLifecycle()
    val normalizedQuery = state.searchQuery.trim().lowercase()
    var lastScrolledQuery by remember { mutableStateOf(normalizedQuery) }
    LaunchedEffect(normalizedQuery) {
        if (normalizedQuery != lastScrolledQuery) {
            lastScrolledQuery = normalizedQuery
            searchListState.scrollToItem(0)
        }
    }
    SearchOverlay(
        state = state,
        onAction = onAction,
        listState = searchListState,
        isSearchActive = state.isSearchOpen,
        activeAudioEntryId = activeAudioEntryId,
        onOpenExternalUrl = onOpenExternalUrl,
    )
}

internal fun SearchUiState.resolveNextQueuedAudioEntry(activeAudioEntryId: String?): InboxEntry? =
    findNextQueuedAudioEntry(
        entriesById = entryById,
        queueItemIds = audioQueueEntryIds,
        excludeEntryId = activeAudioEntryId,
    )
