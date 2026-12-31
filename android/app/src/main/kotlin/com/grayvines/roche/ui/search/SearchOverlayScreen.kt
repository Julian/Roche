@file:Suppress("MagicNumber")

package com.grayvines.roche.ui.search

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldDecorator
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.grayvines.roche.core.cleanSearchSnippetText
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.SearchScopeFilter
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.CatalogSearchEntryMatch
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.data.extractSearchMatchSnippet
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.playback.smarttube.SmartTubeVideoRequest
import com.grayvines.roche.playback.smarttube.shouldCastVideoToSmartTube
import com.grayvines.roche.ui.catalog.CatalogEntryContextTarget
import com.grayvines.roche.ui.components.CatalogCoverThumbnail
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.LocalOnOpenVideo
import com.grayvines.roche.ui.components.LocalSmartTubeConnected
import com.grayvines.roche.ui.components.RocheCatalogEntryRow
import com.grayvines.roche.ui.components.RocheHairlineDivider
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.components.RocheStripTab
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.SearchIcon
import com.grayvines.roche.ui.components.TierBadgePill
import com.grayvines.roche.ui.components.formatIntegerCount
import com.grayvines.roche.ui.components.lazyGroupedCardRow
import com.grayvines.roche.ui.components.rememberDeArrowUi
import com.grayvines.roche.ui.components.rememberSyncedTextFieldState
import com.grayvines.roche.ui.components.resolveInboxEntryOpenAction
import com.grayvines.roche.ui.components.resolveVideoOpenCallback
import com.grayvines.roche.ui.components.rocheAnimateItem
import com.grayvines.roche.ui.components.shouldAutoLoadMore
import com.grayvines.roche.ui.inbox.COMPACT_ROW_BREAKPOINT
import com.grayvines.roche.ui.inbox.InboxEntryRowItem
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first

@Composable
private fun rememberSearchOverlayComputed(
    displayState: SearchUiState,
    scopeFilter: SearchScopeFilter,
): SearchOverlayComputed =
    remember(
        displayState.searchResults,
        displayState.feeds,
        displayState.feedsLoaded,
        displayState.workspaceSearch,
        displayState.catalogBrowseSearch,
        displayState.catalog,
        displayState.searchQuery,
        scopeFilter,
    ) {
        buildSearchOverlayComputed(
            searchQuery = displayState.searchQuery,
            searchResults = displayState.searchResults,
            workspaceSearch = displayState.workspaceSearch,
            catalogBrowseSearch = displayState.catalogBrowseSearch,
            catalog = displayState.catalog,
            scopeFilter = scopeFilter,
            feeds = displayState.feeds,
            feedsLoaded = displayState.feedsLoaded,
        )
    }

@Composable
fun SearchOverlay(
    state: SearchUiState,
    onAction: (MainAction) -> Unit,
    listState: LazyListState = rememberLazyListState(),
    isSearchActive: Boolean = state.isSearchOpen,
    activeAudioEntryId: String? = null,
    onOpenExternalUrl: (String) -> Unit = {},
) {
    val colors = LocalRocheColors.current
    val focusRequester = remember { FocusRequester() }
    var scopeFilter by rememberSaveable { mutableStateOf(SearchScopeFilter.ALL) }
    val computed = rememberSearchOverlayComputed(state, scopeFilter)

    LaunchedEffect(isSearchActive) {
        if (isSearchActive && state.searchQuery.isBlank()) {
            runCatchingIgnoring { focusRequester.requestFocus() }
        }
    }

    Column(
        modifier =
            Modifier.fillMaxSize()
                .background(colors.background)
                .statusBarsPadding()
                .testTag("search_overlay")
    ) {
        Column(modifier = Modifier.fillMaxWidth().zIndex(1f)) {
            SearchIntegratedTopBar(
                query = state.searchQuery,
                totalEntryCount = state.totalLiveEntryCount ?: state.allEntries.size,
                canEditQuery = isSearchActive,
                focusRequester = focusRequester,
                onAction = onAction,
            )
            SearchScopeFilterStrip(
                selectedScope = scopeFilter,
                catalogMatchCount = computed.catalogTotalCount,
                scopeCounts = computed.scopeCounts,
                onSelectScope = { scopeFilter = it },
            )
            HorizontalDivider(color = colors.border, thickness = 1.dp)
        }
        SearchResultsBody(
            results = computed.visibleResults,
            feedMatches = computed.shownFeedMatches,
            feedTotalCount = computed.feedTotalCount,
            catalogMatches = computed.shownCatalogMatches,
            catalogTotalCount = computed.catalogTotalCount,
            listMatches = computed.shownListMatches,
            listTotalCount = computed.listTotalCount,
            diaryMatches = computed.shownDiaryMatches,
            diaryTotalCount = computed.diaryTotalCount,
            onShowMoreCatalog = { onAction(MainAction.LoadMoreCatalogSearch) },
            onSelectAllScope = { scopeFilter = SearchScopeFilter.ALL },
            onSelectFeedsScope = { scopeFilter = SearchScopeFilter.FEEDS },
            state = state,
            selectedScope = scopeFilter,
            playingEntryId = activeAudioEntryId,
            nextQueuedAudioEntryId = state.resolveNextQueuedAudioEntry(activeAudioEntryId)?.id,
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
            listState = listState,
        )
    }
}

@Composable
private fun SearchIntegratedTopBar(
    query: String,
    totalEntryCount: Int,
    canEditQuery: Boolean,
    focusRequester: FocusRequester,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier =
            Modifier.fillMaxWidth().padding(start = 8.dp, end = 14.dp, top = 8.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        RocheIconActionButton(
            contentDescription = "Close search",
            outlined = false,
            onClick = { onAction(MainAction.CloseSearch) },
            modifier = Modifier.testTag("close_search_btn"),
        ) {
            Text(text = "←", color = colors.textSecondary, fontSize = 18.sp)
        }
        SearchInputPillRow(
            query = query,
            totalEntryCount = totalEntryCount,
            canEditQuery = canEditQuery,
            focusRequester = focusRequester,
            onQueryChange = { onAction(MainAction.UpdateSearchQuery(it)) },
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun SearchInputPillRow(
    query: String,
    totalEntryCount: Int,
    canEditQuery: Boolean,
    focusRequester: FocusRequester,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val pillShape = RocheShapes.Control
    Row(
        modifier =
            modifier
                .heightIn(min = 48.dp)
                .clip(pillShape)
                .background(colors.surface)
                .border(1.dp, colors.border, pillShape)
                .pointerInput(canEditQuery, focusRequester, keyboardController) {
                    if (canEditQuery) {
                        detectTapGestures {
                            focusRequester.requestFocus()
                            keyboardController?.show()
                        }
                    }
                }
                .padding(start = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SearchIcon(tint = colors.textMuted, size = 16.dp)
        SearchPillTextField(
            query = query,
            placeholder = "Search $totalEntryCount entries, feeds, albums, #tags…",
            canEditQuery = canEditQuery,
            focusRequester = focusRequester,
            onQueryChange = onQueryChange,
            modifier = Modifier.weight(1f),
        )
        if (query.isNotEmpty()) {
            RocheIconActionButton(
                contentDescription = "Clear search",
                outlined = false,
                onClick = { onQueryChange("") },
                modifier = Modifier.testTag("clear_search_input_btn"),
            ) {
                Text(
                    text = "✕",
                    color = colors.textMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                )
            }
        }
    }
}

@Composable
private fun SearchPillTextField(
    query: String,
    placeholder: String,
    canEditQuery: Boolean,
    focusRequester: FocusRequester,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val textFieldState =
        rememberSyncedTextFieldState(
            value = query,
            onValueChange = { next ->
                if (canEditQuery) {
                    onQueryChange(next)
                }
            },
        )
    BasicTextField(
        state = textFieldState,
        readOnly = !canEditQuery,
        lineLimits = TextFieldLineLimits.SingleLine,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        onKeyboardAction = KeyboardActionHandler { keyboardController?.hide() },
        textStyle = TextStyle(color = colors.textPrimary, fontSize = 14.sp),
        cursorBrush = SolidColor(colors.accentBlue),
        modifier = modifier.focusRequester(focusRequester).testTag("search_input"),
        decorator =
            TextFieldDecorator { innerTextField ->
                Box(
                    contentAlignment = Alignment.CenterStart,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    if (textFieldState.text.isEmpty()) {
                        Text(
                            text = placeholder,
                            color = colors.textMuted,
                            fontSize = 13.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    innerTextField()
                }
            },
    )
}

@Composable
internal fun SearchScopeFilterStrip(
    selectedScope: SearchScopeFilter,
    onSelectScope: (SearchScopeFilter) -> Unit,
    catalogMatchCount: Int = 0,
    scopeCounts: Map<SearchScopeFilter, Int> = emptyMap(),
) {
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SearchScopeFilter.entries.forEach { scope ->
            val count =
                scopeCounts[scope]
                    ?: if (scope == SearchScopeFilter.CATALOG) catalogMatchCount else 0
            val label = if (count > 0) "${scope.label} ($count)" else scope.label
            RocheStripTab(
                label = label,
                selected = selectedScope == scope,
                onClick = { onSelectScope(scope) },
                modifier = Modifier.testTag("search_scope_${scope.name.lowercase()}"),
            )
        }
    }
}

private data class SearchUpperSectionsData(
    val state: SearchUiState,
    val feedMatches: List<FeedItem>,
    val feedTotalCount: Int,
    val showSeeAllFeeds: Boolean,
    val listMatches: List<CatalogListSummary>,
    val catalogMatches: List<CatalogSearchEntryMatch>,
    val catalogTotalCount: Int,
    val diaryMatches: List<DiaryEntryItem>,
)

@Composable
internal fun SearchResultsBody(
    results: List<InboxEntry>,
    catalogMatches: List<CatalogSearchEntryMatch>,
    state: SearchUiState,
    selectedScope: SearchScopeFilter = SearchScopeFilter.ALL,
    feedMatches: List<FeedItem> = emptyList(),
    feedTotalCount: Int = feedMatches.size,
    catalogTotalCount: Int = catalogMatches.size,
    listMatches: List<CatalogListSummary> = emptyList(),
    listTotalCount: Int = listMatches.size,
    diaryMatches: List<DiaryEntryItem> = emptyList(),
    diaryTotalCount: Int = diaryMatches.size,
    onShowMoreCatalog: (() -> Unit)? = null,
    onSelectAllScope: (() -> Unit)? = null,
    onSelectFeedsScope: (() -> Unit)? = null,
    playingEntryId: String? = null,
    nextQueuedAudioEntryId: String? = null,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit = {},
    listState: LazyListState = rememberLazyListState(),
) {
    val hasAnyResults =
        results.isNotEmpty() ||
            feedMatches.isNotEmpty() ||
            catalogMatches.isNotEmpty() ||
            listMatches.isNotEmpty() ||
            diaryMatches.isNotEmpty()
    if (!hasAnyResults) {
        val totalElsewhere =
            state.searchResults.size +
                feedTotalCount +
                catalogTotalCount +
                listTotalCount +
                diaryTotalCount
        val hasOtherScopeMatches = selectedScope != SearchScopeFilter.ALL && totalElsewhere > 0
        SearchEmptyState(
            searchQuery = state.searchQuery,
            selectedScope = selectedScope,
            hasOtherScopeMatches = hasOtherScopeMatches,
            onSelectAllScope = onSelectAllScope,
            state = state,
            onAction = onAction,
        )
        return
    }
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isCompactWidth = maxWidth < COMPACT_ROW_BREAKPOINT
        val showSeeAllFeeds =
            feedMatches.isNotEmpty() &&
                feedTotalCount > feedMatches.size &&
                onSelectFeedsScope != null
        SearchResultsList(
            results = results,
            sections =
                SearchUpperSectionsData(
                    state = state,
                    feedMatches = feedMatches,
                    feedTotalCount = feedTotalCount,
                    showSeeAllFeeds = showSeeAllFeeds,
                    listMatches = listMatches,
                    catalogMatches = catalogMatches,
                    catalogTotalCount = catalogTotalCount,
                    diaryMatches = diaryMatches,
                ),
            onShowMoreCatalog = onShowMoreCatalog,
            onSelectFeedsScope = onSelectFeedsScope ?: {},
            isCompactWidth = isCompactWidth,
            playingEntryId = playingEntryId,
            nextQueuedAudioEntryId = nextQueuedAudioEntryId,
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
            listState = listState,
        )
    }
}

@Composable
private fun SearchResultsList(
    results: List<InboxEntry>,
    sections: SearchUpperSectionsData,
    onShowMoreCatalog: (() -> Unit)?,
    onSelectFeedsScope: () -> Unit,
    isCompactWidth: Boolean,
    playingEntryId: String?,
    nextQueuedAudioEntryId: String?,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    listState: LazyListState,
) {
    val colors = LocalRocheColors.current
    val hasUpperSections =
        sections.feedMatches.isNotEmpty() ||
            sections.catalogMatches.isNotEmpty() ||
            sections.listMatches.isNotEmpty() ||
            sections.diaryMatches.isNotEmpty()
    val lastCatalogIndex =
        resolveCatalogEndIndex(
            hasTags = sections.state.tags.isNotEmpty(),
            shownFeedCount = sections.feedMatches.size,
            hasSeeAllFeeds = sections.showSeeAllFeeds,
            hasLists = sections.listMatches.isNotEmpty(),
            catalogSize = sections.catalogMatches.size,
        )
    SearchCatalogAutoLoadEffect(
        listState = listState,
        loadedCount = sections.catalogMatches.size,
        lastCatalogIndex = lastCatalogIndex,
        hasMore =
            sections.catalogMatches.isNotEmpty() &&
                sections.catalogTotalCount > sections.catalogMatches.size,
        onShowMore = onShowMoreCatalog,
    )
    val isSmartTubeConnected = LocalSmartTubeConnected.current
    val onOpenVideo = LocalOnOpenVideo.current
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize().testTag("search_results_list"),
        contentPadding = PaddingValues(bottom = 88.dp),
    ) {
        searchUpperMatchSections(
            sections = sections,
            surfaceColor = colors.surface,
            borderColor = colors.border,
            isSmartTubeConnected = isSmartTubeConnected,
            onOpenVideo = onOpenVideo,
            onSelectFeedsScope = onSelectFeedsScope,
            onAction = onAction,
        )
        searchInboxMatchItems(
            results = results,
            showHeader = hasUpperSections,
            state = sections.state,
            isCompactWidth = isCompactWidth,
            playingEntryId = playingEntryId,
            nextQueuedAudioEntryId = nextQueuedAudioEntryId,
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    }
}

private fun LazyListScope.searchUpperMatchSections(
    sections: SearchUpperSectionsData,
    surfaceColor: Color,
    borderColor: Color,
    isSmartTubeConnected: Boolean,
    onOpenVideo: ((SmartTubeVideoRequest) -> Unit)?,
    onSelectFeedsScope: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    if (sections.state.tags.isNotEmpty()) {
        item(key = "search_tags_strip") { SearchQuickTagStrip(sections.state, onAction) }
    }
    if (sections.feedMatches.isNotEmpty()) {
        searchFeedMatchItems(
            feeds = sections.feedMatches,
            totalCount = sections.feedTotalCount,
            showSeeAllFooter = sections.showSeeAllFeeds,
            surfaceColor = surfaceColor,
            borderColor = borderColor,
            onSelectFeed = { onAction(MainAction.FilterByFeed(it.id)) },
            onOpenFeedMenu = { onAction(MainAction.OpenFeedContextSheet(it.id)) },
            onSeeAllFeeds = onSelectFeedsScope,
        )
    }
    if (sections.listMatches.isNotEmpty()) {
        item(key = "search_lists_section") {
            SearchListMatchesSection(sections.listMatches, onAction)
        }
    }
    if (sections.catalogMatches.isNotEmpty()) {
        searchCatalogMatchItems(
            matches = sections.catalogMatches,
            totalCount = sections.catalogTotalCount,
            surfaceColor = surfaceColor,
            borderColor = borderColor,
            onOpenEntry = { match ->
                openSearchCatalogMatch(
                    entry = match.entry,
                    readableEntryIds = sections.state.readableEntryIds,
                    subscribedFeedIds = sections.state.subscribedFeedIds,
                    isSmartTubeConnected = isSmartTubeConnected,
                    onOpenVideo = onOpenVideo,
                    onAction = onAction,
                )
            },
            onLongPressEntry = { onAction(searchCatalogContextAction(it)) },
        )
    }
    if (sections.diaryMatches.isNotEmpty()) {
        item(key = "search_diary_section") {
            SearchDiaryMatchesSection(
                diaryMatches = sections.diaryMatches,
                state = sections.state,
                isSmartTubeConnected = isSmartTubeConnected,
                onOpenVideo = onOpenVideo,
                onAction = onAction,
            )
        }
    }
}

internal fun resolveCatalogEndIndex(
    hasTags: Boolean,
    shownFeedCount: Int,
    hasSeeAllFeeds: Boolean,
    hasLists: Boolean,
    catalogSize: Int,
): Int {
    val feedSlots =
        if (shownFeedCount > 0) 1 + shownFeedCount + (if (hasSeeAllFeeds) 1 else 0) else 0
    val offset = (if (hasTags) 1 else 0) + feedSlots + (if (hasLists) 1 else 0) + 1
    return offset + catalogSize - 1
}

private fun LazyListScope.searchInboxMatchItems(
    results: List<InboxEntry>,
    showHeader: Boolean,
    state: SearchUiState,
    isCompactWidth: Boolean,
    playingEntryId: String?,
    nextQueuedAudioEntryId: String?,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    if (results.isEmpty()) return
    if (showHeader) {
        item(key = "search_inbox_section_head") {
            SearchSectionLabelRow(title = "Feed Inbox", count = results.size)
        }
    }
    items(items = results, key = { it.id }) { entry ->
        Column(modifier = Modifier.fillMaxWidth().rocheAnimateItem(this)) {
            SearchInboxMatchRow(
                entry = entry,
                state = state,
                isCompactWidth = isCompactWidth,
                playingEntryId = playingEntryId,
                nextQueuedAudioEntryId = nextQueuedAudioEntryId,
                onAction = onAction,
                onOpenExternalUrl = onOpenExternalUrl,
            )
            RocheHairlineDivider(inset = 14.dp)
        }
    }
}

@Composable
private fun SearchListMatchesSection(
    lists: List<CatalogListSummary>,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        SearchSectionLabelRow(title = "Lists", count = lists.size, horizontalPadding = 2.dp)
        RocheSurfaceCard {
            lists.forEachIndexed { idx, list ->
                if (idx > 0) HorizontalDivider(color = colors.border, thickness = 1.dp)
                SearchListMatchRow(
                    list = list,
                    onClick = {
                        val action =
                            if (list.role == CollectionRole.WANT) {
                                MainAction.OpenWantQueue()
                            } else {
                                MainAction.OpenCatalogCollection(list.collectionId)
                            }
                        onAction(action)
                    },
                )
            }
        }
    }
}

@Composable
private fun SearchListMatchRow(
    list: CatalogListSummary,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(onClick = onClick)
                .semantics { role = Role.Button }
                .padding(horizontal = 12.dp, vertical = 9.dp)
                .testTag("search_list_match_${list.collectionId}"),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = remember(list.title) { stripInlineMathDelimiters(list.title) },
            color = colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = 14.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(end = 8.dp),
        )
        val countText =
            if (list.hasGenerator && list.poolTotalCount > 0) {
                val completed = list.poolCompletedCount.coerceIn(0, list.poolTotalCount)
                "${formatIntegerCount(completed)} / ${formatIntegerCount(list.poolTotalCount)}"
            } else {
                "${formatIntegerCount(list.entryCount)} items"
            }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (list.previewThumbnails.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    list.previewThumbnails.take(3).forEach { preview ->
                        CatalogCoverThumbnail(
                            thumbnailUrl = preview.thumbnailUrl,
                            kind = preview.kind,
                            size = 24.dp,
                        )
                    }
                }
            }
            Text(
                text = countText,
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
        }
    }
}

@Composable
private fun SearchDiaryMatchesSection(
    diaryMatches: List<DiaryEntryItem>,
    state: SearchUiState,
    isSmartTubeConnected: Boolean,
    onOpenVideo: ((SmartTubeVideoRequest) -> Unit)?,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    val shown = remember(diaryMatches) { diaryMatches.take(MAX_DIARY_SEARCH_RESULTS) }
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        SearchSectionLabelRow(
            title = "Diary",
            countLabel =
                if (diaryMatches.size > shown.size) {
                    "Showing ${shown.size} of ${diaryMatches.size}"
                } else {
                    diaryMatches.size.toString()
                },
            horizontalPadding = 2.dp,
        )
        RocheSurfaceCard {
            shown.forEachIndexed { idx, log ->
                if (idx > 0) HorizontalDivider(color = colors.border, thickness = 1.dp)
                SearchDiaryMatchRow(
                    log = log,
                    onClick = {
                        openSearchDiaryMatch(
                            log = log,
                            readableEntryIds = state.readableEntryIds,
                            subscribedFeedIds = state.subscribedFeedIds,
                            isSmartTubeConnected = isSmartTubeConnected,
                            onOpenVideo = onOpenVideo,
                            onAction = onAction,
                        )
                    },
                )
            }
        }
    }
}

@Composable
private fun SearchDiaryMatchRow(
    log: DiaryEntryItem,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val deArrow = rememberDeArrowUi(log.url, log.title, log.thumbnailUrl)
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 50.dp)
                .clickable(onClick = onClick)
                .semantics { role = Role.Button }
                .padding(horizontal = 12.dp, vertical = 9.dp)
                .testTag("search_diary_match_${log.id}"),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CatalogCoverThumbnail(
            thumbnailUrl = deArrow.primaryThumbnailUrl,
            fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
            preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
            kind = log.kind,
            size = 36.dp,
        )
        Text(
            text = log.dateLabel,
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text =
                    remember(deArrow.displayTitle) {
                        formatInlineMathAnnotated(deArrow.displayTitle)
                    },
                color = colors.textPrimary,
                fontFamily = currentHeadlineFontFamily(),
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!log.notes.isNullOrBlank()) {
                Text(
                    text = log.notes,
                    color = colors.accentEcru,
                    fontSize = 11.5.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Text(
            text = log.status.displayLabel,
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
        )
    }
}

@Composable
private fun SearchEmptyState(
    searchQuery: String,
    selectedScope: SearchScopeFilter,
    hasOtherScopeMatches: Boolean,
    onSelectAllScope: (() -> Unit)?,
    state: SearchUiState,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    val queryLabel = searchQuery.ifBlank { "current filter" }
    val emptyMessage =
        if (selectedScope == SearchScopeFilter.ALL) {
            "No entries match \"$queryLabel\"."
        } else {
            "No results in ${selectedScope.label} for \"$queryLabel\"."
        }
    Column(modifier = Modifier.fillMaxSize()) {
        if (state.tags.isNotEmpty()) {
            SearchQuickTagStrip(state = state, onAction = onAction)
        }
        Box(
            modifier = Modifier.fillMaxSize().padding(32.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(text = emptyMessage, color = colors.textMuted, fontSize = 13.sp)
                if (hasOtherScopeMatches && onSelectAllScope != null) {
                    HeaderActionButton(
                        label = "Show All Results",
                        onClick = onSelectAllScope,
                        modifier = Modifier.testTag("search_show_all_btn"),
                    )
                }
            }
        }
    }
}

@Composable
private fun SearchCatalogAutoLoadEffect(
    listState: LazyListState,
    loadedCount: Int,
    lastCatalogIndex: Int,
    hasMore: Boolean,
    onShowMore: (() -> Unit)?,
) {
    val currentOnShowMore by rememberUpdatedState(onShowMore)
    LaunchedEffect(listState, loadedCount, lastCatalogIndex, hasMore) {
        if (hasMore && loadedCount > 0) {
            snapshotFlow {
                val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
                shouldAutoLoadMore(
                    lastVisibleIndex = lastVisible,
                    totalItemsCount = lastCatalogIndex + 1,
                    hasMore = hasMore,
                    isLoadingMore = false,
                )
            }
                .distinctUntilChanged()
                .first { it }
            currentOnShowMore?.invoke()
        }
    }
}

private fun LazyListScope.searchCatalogMatchItems(
    matches: List<CatalogSearchEntryMatch>,
    totalCount: Int,
    surfaceColor: androidx.compose.ui.graphics.Color,
    borderColor: androidx.compose.ui.graphics.Color,
    onOpenEntry: (CatalogSearchEntryMatch) -> Unit,
    onLongPressEntry: (CatalogSearchEntryMatch) -> Unit,
) {
    val isTruncated = totalCount > matches.size
    val countLabel =
        if (isTruncated) "Showing ${matches.size} of $totalCount" else totalCount.toString()
    item(key = "search_catalog_head") {
        Box(
            modifier =
                Modifier.fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 7.dp)
        ) {
            SearchSectionLabelRow(
                title = "Catalog",
                countLabel = countLabel,
                horizontalPadding = 0.dp,
            )
        }
    }
    itemsIndexed(items = matches, key = { _, match -> "search_catalog_${match.entry.id}" }) {
        idx,
        match ->
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .rocheAnimateItem(this)
                    .padding(horizontal = 14.dp)
                    .lazyGroupedCardRow(
                        isFirst = idx == 0,
                        isLast = idx == matches.lastIndex,
                        surfaceColor = surfaceColor,
                        borderColor = borderColor,
                    )
        ) {
            if (idx > 0) {
                HorizontalDivider(color = borderColor, thickness = 1.dp)
            }
            SearchCatalogMatchRow(
                match = match,
                onClick = { onOpenEntry(match) },
                onLongClick = { onLongPressEntry(match) },
            )
        }
    }
}

@Composable
private fun SearchCatalogMatchRow(
    match: CatalogSearchEntryMatch,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val entry = match.entry
    val deArrow =
        rememberDeArrowUi(
            url = entry.url,
            originalTitle = entry.title,
            originalThumbnailUrl = entry.thumbnailUrl,
        )
    val sub =
        remember(entry) {
            listOf(entry.kind.displayLabel, entry.subtitleLine)
                .filter { it.isNotBlank() }
                .joinToString(" · ")
        }
    RocheCatalogEntryRow(
        title = deArrow.displayTitle,
        subtitle = sub,
        onClick = onClick,
        onLongClick = onLongClick,
        onLongClickLabel = "More entry actions",
        formatTitleMath = true,
        modifier = Modifier.testTag("search_catalog_match_${entry.id}"),
        leadingContent = {
            CatalogCoverThumbnail(
                thumbnailUrl = deArrow.primaryThumbnailUrl,
                fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
                preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
                kind = entry.kind,
                size = 38.dp,
            )
        },
        trailingContent = match.tier?.let { tier -> { TierBadgePill(tier = tier) } },
    )
}

@Composable
internal fun SearchSectionLabelRow(
    title: String,
    count: Int = 0,
    countLabel: String = count.toString(),
    horizontalPadding: androidx.compose.ui.unit.Dp = 16.dp,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = horizontalPadding, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title.uppercase(),
            color = colors.textMuted,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.8.sp,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            text = countLabel,
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
        )
    }
}

@Composable
private fun SearchInboxMatchRow(
    entry: InboxEntry,
    state: SearchUiState,
    isCompactWidth: Boolean,
    playingEntryId: String?,
    nextQueuedAudioEntryId: String?,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val onOpenVideo = resolveVideoOpenCallback(onOpenExternalUrl)
    val openEntry =
        resolveInboxEntryOpenAction(
            entry = entry,
            onOpenReader = { onAction(MainAction.OpenReader(it)) },
            onOpenExternalUrl = onOpenExternalUrl,
            onOpenVideo = onOpenVideo,
        )
    InboxEntryRowItem(
        entry = entry,
        ultraDense = state.settings.ultraDenseRows,
        swipeToArchiveEnabled = state.settings.swipeToArchive,
        isCompactWidth = isCompactWidth,
        isDownloadingOffline = entry.id in state.inFlightOfflineEntryIds,
        downloadProgress = state.offlineDownloadProgressByEntryId[entry.id],
        isPlayingAudio = playingEntryId == entry.id,
        isQueuedNextAudio = nextQueuedAudioEntryId == entry.id && playingEntryId != entry.id,
        onOpen = openEntry,
        onLongPress = { onAction(MainAction.OpenContextSheet(entry.id)) },
        onToggleStar = { onAction(MainAction.ToggleStar(entry.id)) },
        onToggleArchive = { onAction(MainAction.ToggleArchive(entry)) },
        onDownloadOffline = { onAction(MainAction.ToggleOfflineCache(entry.id)) },
        onCancelDownloadOffline = { onAction(MainAction.CancelOfflineDownload(entry.id)) },
        onPlayAudio = { onAction(MainAction.PlayAudioEntry(entry.id, openFullscreen = false)) },
    )
    val ftsSnippet = state.workspaceSearch.snippetsByEntryId[entry.id]
    val matchSnippet =
        remember(
            entry.id,
            entry.summary,
            entry.contentText,
            entry.contentHtml,
            state.searchQuery,
            ftsSnippet,
        ) {
            ftsSnippet?.takeIf { it.isNotBlank() }
                ?: extractSearchMatchSnippet(entry = entry, rawQuery = state.searchQuery)
        }
    if (matchSnippet != null) {
        SearchMatchContextBanner(
            entryId = entry.id,
            snippet = matchSnippet,
            query = state.searchQuery,
            onClick = openEntry,
        )
    }
}

@Composable
internal fun SearchMatchContextBanner(
    entryId: String,
    snippet: String,
    query: String,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val highlighted =
        remember(snippet, query, colors.accentEcru) {
            buildHighlightedSearchSnippet(
                rawSnippet = snippet,
                rawQuery = query,
                highlightColor = colors.accentEcru,
            )
        }
    if (highlighted.text.isBlank()) return

    Box(
        contentAlignment = Alignment.CenterStart,
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(onClick = onClick)
                .semantics { role = Role.Button }
                .padding(start = 16.dp, end = 16.dp, bottom = 10.dp)
                .clip(RocheShapes.Card)
                .background(colors.surface)
                .padding(horizontal = 10.dp, vertical = 7.dp)
                .testTag("search_match_snippet_$entryId"),
    ) {
        Text(
            text = highlighted,
            color = colors.textSecondary,
            fontSize = 11.5.sp,
            lineHeight = 16.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

internal fun buildHighlightedSearchSnippet(
    rawSnippet: String,
    rawQuery: String,
    highlightColor: Color,
): AnnotatedString {
    val cleaned = cleanSearchSnippetText(rawSnippet)
    if (cleaned.isEmpty()) return AnnotatedString("")
    val highlightStyle = SpanStyle(color = highlightColor, fontWeight = FontWeight.Medium)
    if (FTS_HIGHLIGHT_START in cleaned && FTS_HIGHLIGHT_END in cleaned) {
        return buildSentinelHighlightedSnippet(cleaned, highlightStyle)
    }
    val plain =
        cleaned
            .replace(FTS_HIGHLIGHT_START.toString(), "")
            .replace(FTS_HIGHLIGHT_END.toString(), "")
    val matchRange = findHighlightQueryRange(plain, rawQuery)
    return buildAnnotatedString {
        if (matchRange == null) {
            append(plain)
        } else {
            append(plain.substring(0, matchRange.first))
            withStyle(highlightStyle) {
                append(plain.substring(matchRange.first, matchRange.second))
            }
            append(plain.substring(matchRange.second))
        }
    }
}

private fun buildSentinelHighlightedSnippet(
    cleaned: String,
    highlightStyle: SpanStyle,
): AnnotatedString = buildAnnotatedString {
    var cursor = 0
    while (cursor < cleaned.length) {
        val openIdx = cleaned.indexOf(FTS_HIGHLIGHT_START, startIndex = cursor)
        val closeIdx =
            if (openIdx != -1) cleaned.indexOf(FTS_HIGHLIGHT_END, startIndex = openIdx + 1) else -1
        if (openIdx != -1 && closeIdx != -1) {
            append(cleaned.substring(cursor, openIdx).replace(FTS_HIGHLIGHT_END.toString(), ""))
            withStyle(highlightStyle) {
                append(
                    cleaned
                        .substring(openIdx + 1, closeIdx)
                        .replace(FTS_HIGHLIGHT_START.toString(), "")
                )
            }
            cursor = closeIdx + 1
        } else {
            append(
                cleaned
                    .substring(cursor)
                    .replace(FTS_HIGHLIGHT_START.toString(), "")
                    .replace(FTS_HIGHLIGHT_END.toString(), "")
            )
            cursor = cleaned.length
        }
    }
}

private fun findHighlightQueryRange(text: String, rawQuery: String): Pair<Int, Int>? {
    val cleanQuery = rawQuery.trim().trimStart('#').trim()
    if (cleanQuery.isEmpty()) return null
    val direct = text.indexOf(cleanQuery, ignoreCase = true)
    if (direct != -1) return direct to direct + cleanQuery.length
    val token =
        cleanQuery
            .split(SNIPPET_QUERY_WHITESPACE_REGEX)
            .filter { it.length >= MIN_HIGHLIGHT_TOKEN_LEN }
            .sortedByDescending { it.length }
            .firstNotNullOfOrNull { needle ->
                val idx = text.indexOf(needle, ignoreCase = true)
                if (idx != -1) idx to idx + needle.length else null
            }
    return token
}

@Composable
private fun SearchQuickTagStrip(state: SearchUiState, onAction: (MainAction) -> Unit) {
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        state.tags.forEach { tag ->
            val tagToken = "#${tag.name}"
            val isSelected = state.searchQuery.trim().equals(tagToken, ignoreCase = true)
            SearchQuickTagChip(
                tagToken = tagToken,
                isSelected = isSelected,
                onClick = {
                    onAction(MainAction.UpdateSearchQuery(if (isSelected) "" else tagToken))
                },
            )
        }
    }
}

@Composable
private fun SearchQuickTagChip(
    tagToken: String,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Control
    val bg = if (isSelected) colors.accentBlue.copy(alpha = 0.16f) else colors.surface
    val borderColor = if (isSelected) colors.accentBlue else colors.border
    val textColor = if (isSelected) colors.accentBlue else colors.textSecondary
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.minimumInteractiveComponentSize()
                .clip(shape)
                .clickable(onClick = onClick)
                .semantics {
                    role = Role.Checkbox
                    selected = isSelected
                },
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.heightIn(min = 30.dp)
                    .clip(shape)
                    .background(bg)
                    .border(1.dp, borderColor, shape)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
        ) {
            Text(
                text = tagToken,
                color = textColor,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
        }
    }
}

internal fun openSearchCatalogMatch(
    entry: CatalogEntryItem,
    readableEntryIds: Set<String>,
    subscribedFeedIds: Set<String>,
    isSmartTubeConnected: Boolean,
    onOpenVideo: ((SmartTubeVideoRequest) -> Unit)?,
    onAction: (MainAction) -> Unit,
) {
    val cleanUrl = entry.url?.trim()?.takeIf { it.isNotEmpty() }
    if (
        onOpenVideo != null &&
            shouldCastVideoToSmartTube(isSmartTubeConnected, cleanUrl, entry.kind)
    ) {
        onOpenVideo(
            SmartTubeVideoRequest(
                entryId = entry.id.takeIf { it in readableEntryIds },
                url = requireNotNull(cleanUrl),
                title = entry.title,
                channel = entry.creators.firstOrNull(),
            )
        )
        return
    }
    onAction(resolveSearchCatalogOpenAction(entry, subscribedFeedIds))
}

internal fun openSearchDiaryMatch(
    log: DiaryEntryItem,
    readableEntryIds: Set<String>,
    subscribedFeedIds: Set<String>,
    isSmartTubeConnected: Boolean,
    onOpenVideo: ((SmartTubeVideoRequest) -> Unit)?,
    onAction: (MainAction) -> Unit,
) {
    val cleanUrl = log.url?.trim()?.takeIf { it.isNotEmpty() }
    if (
        onOpenVideo != null && shouldCastVideoToSmartTube(isSmartTubeConnected, cleanUrl, log.kind)
    ) {
        onOpenVideo(
            SmartTubeVideoRequest(
                entryId = log.entryId.takeIf { it in readableEntryIds },
                url = requireNotNull(cleanUrl),
                title = log.title,
                channel = log.creators.firstOrNull(),
            )
        )
        return
    }
    onAction(resolveSearchDiaryOpenAction(log, readableEntryIds, subscribedFeedIds))
}

internal fun resolveSearchCatalogOpenAction(
    entry: CatalogEntryItem,
    subscribedFeedIds: Set<String>,
): MainAction = resolveSearchCatalogOpenAction(entry.id, entry.kind, subscribedFeedIds)

internal fun resolveSearchCatalogOpenAction(
    entryId: String,
    entryKind: EntryKind,
    subscribedFeedIds: Set<String>,
): MainAction =
    if (entryKind == EntryKind.PODCAST && entryId in subscribedFeedIds) {
        MainAction.FilterByFeed(entryId)
    } else {
        MainAction.OpenCatalogDetail(entryId)
    }

internal fun resolveSearchDiaryOpenAction(
    log: DiaryEntryItem,
    readableEntryIds: Set<String>,
    subscribedFeedIds: Set<String>,
): MainAction =
    when {
        log.kind == EntryKind.PODCAST && log.entryId in subscribedFeedIds ->
            MainAction.FilterByFeed(log.entryId)
        log.entryId in readableEntryIds ->
            MainAction.OpenReader(log.entryId, forceArticleView = true, exactEdition = true)
        else -> MainAction.OpenCatalogDetail(log.entryId)
    }

private fun searchCatalogContextAction(
    match: CatalogSearchEntryMatch
): MainAction.OpenCatalogEntryContextSheet =
    MainAction.OpenCatalogEntryContextSheet(
        CatalogEntryContextTarget(entry = match.entry, tier = match.tier)
    )

private const val MAX_DIARY_SEARCH_RESULTS = 20
internal const val FTS_HIGHLIGHT_START = '\uE000'
internal const val FTS_HIGHLIGHT_END = '\uE001'
private const val MIN_HIGHLIGHT_TOKEN_LEN = 2
private val SNIPPET_QUERY_WHITESPACE_REGEX = Regex("""\s+""")
