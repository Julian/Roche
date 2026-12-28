package com.grayvines.roche.ui.home

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.extractCleanDomain
import com.grayvines.roche.core.extractFoundInSources
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.parseDurationToSecondsLong
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.catalog.CollectionGeneratorState
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.playback.smarttube.SmartTubeVideoRequest
import com.grayvines.roche.ui.catalog.CatalogEntryContextTarget
import com.grayvines.roche.ui.catalog.HomeCollectionDrawWidget
import com.grayvines.roche.ui.components.BottomTabIcon
import com.grayvines.roche.ui.components.CatalogCoverThumbnail
import com.grayvines.roche.ui.components.EntryLandscapeThumbnail
import com.grayvines.roche.ui.components.EntrySourceMetadataRow
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.RocheCardLoadingState
import com.grayvines.roche.ui.components.RocheHairlineDivider
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.components.RocheRefreshableTabScaffold
import com.grayvines.roche.ui.components.RocheSectionHeader
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.RocheTabTopHeader
import com.grayvines.roche.ui.components.STACKED_FAB_LIST_BOTTOM_PADDING
import com.grayvines.roche.ui.components.drawLeftAccentBar
import com.grayvines.roche.ui.components.formatIntegerCount
import com.grayvines.roche.ui.components.rememberDeArrowUi
import com.grayvines.roche.ui.components.rememberInboxEntryDeArrow
import com.grayvines.roche.ui.components.resolveCatalogEntryOpenAction
import com.grayvines.roche.ui.components.resolveInboxEntryOpenAction
import com.grayvines.roche.ui.components.resolveVideoOpenCallback
import com.grayvines.roche.ui.inbox.hasThumbnailSource
import com.grayvines.roche.ui.reader.formatFoundInQueueSummary
import com.grayvines.roche.ui.shell.HomeUiState
import com.grayvines.roche.ui.shell.InProgressItem
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheCornerRadius
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import kotlin.math.roundToInt

@Composable
fun HomeTabContent(
    state: HomeUiState,
    onAction: (MainAction) -> Unit,
    scrollState: ScrollState = rememberScrollState(),
    activeAudioEntryId: String? = null,
    onOpenExternalUrl: (String) -> Unit = {},
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit = { draw ->
        onAction(MainAction.LaunchCollectionDraw(draw))
    },
) {
    val fontScale = LocalDensity.current.fontScale
    RocheRefreshableTabScaffold(
        isRefreshing = state.isManualRefreshing,
        onRefresh = { onAction(MainAction.ManualRefresh) },
        pullToRefreshTestTag = "home_pull_to_refresh",
        modifier = Modifier.testTag("home_screen"),
        header = { HomeTopHeaderBar(onAction = onAction) },
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val inboxMaxItems =
                computeHomeInboxMaxItems(
                    viewportWidth = maxWidth,
                    viewportHeight = maxHeight,
                    fontScale = fontScale,
                )
            HomeScrollableGrid(
                state = state,
                scrollState = scrollState,
                viewportWidth = maxWidth,
                fontScale = fontScale,
                inboxMaxItems = inboxMaxItems,
                activeAudioEntryId = activeAudioEntryId,
                onAction = onAction,
                onOpenExternalUrl = onOpenExternalUrl,
                onOpenCollectionDraw = onOpenCollectionDraw,
            )
        }
    }
}

@Composable
private fun HomeTopHeaderBar(onAction: (MainAction) -> Unit) {
    val colors = LocalRocheColors.current
    RocheTabTopHeader(title = "Roche") {
        RocheIconActionButton(
            contentDescription = "Settings",
            outlined = false,
            onClick = { onAction(MainAction.SelectTab(AppTab.SETTINGS)) },
            modifier = Modifier.testTag("home_spare_settings_btn"),
        ) {
            BottomTabIcon(tab = AppTab.SETTINGS, tint = colors.textSecondary, size = 17.dp)
        }
    }
}

@Composable
internal fun HomeScrollableGrid(
    state: HomeUiState,
    scrollState: ScrollState,
    viewportWidth: Dp,
    inboxMaxItems: Int,
    activeAudioEntryId: String?,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit,
    fontScale: Float = 1f,
) {
    val activeDraws = state.activeCollectionDraws
    val bottomLayout =
        resolveHomeBottomLayout(
            viewportWidth = viewportWidth,
            hasActiveDraws = activeDraws.isNotEmpty(),
            fontScale = fontScale,
        )
    val homeContinueItems =
        remember(state.inProgressItems) { state.inProgressItems.take(HOME_CONTINUE_ITEMS) }
    val shownContinueIds =
        remember(homeContinueItems) { homeContinueItems.mapTo(HashSet()) { it.entryId } }
    Column(
        modifier =
            Modifier.fillMaxSize()
                .verticalScroll(scrollState)
                .padding(horizontal = HOME_HORIZONTAL_PADDING, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (homeContinueItems.isNotEmpty()) {
            HomeContinueWidget(
                items = homeContinueItems,
                totalInProgressCount = state.inProgressItems.size,
                readableIds = state.readableEntryIds,
                activeAudioEntryId = activeAudioEntryId,
                onAction = onAction,
                onOpenExternalUrl = onOpenExternalUrl,
                entryById = state.entryById,
                subscribedFeedIds = state.subscribedFeedIds,
            )
        }
        HomeInboxWidget(
            state = state,
            maxItems = inboxMaxItems,
            excludeEntryIds = shownContinueIds,
            activeAudioEntryId = activeAudioEntryId,
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
        )
        HomeBottomWidgetsSection(
            state = state,
            activeDraws = activeDraws,
            bottomLayout = bottomLayout,
            shownContinueIds = shownContinueIds,
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
            onOpenCollectionDraw = onOpenCollectionDraw,
        )
        Spacer(
            modifier =
                Modifier.fillMaxWidth()
                    .height(STACKED_FAB_LIST_BOTTOM_PADDING - 26.dp)
                    .testTag("home_bottom_spacer")
        )
    }
}

@Composable
private fun HomeBottomWidgetsSection(
    state: HomeUiState,
    activeDraws: List<CollectionGeneratorState>,
    bottomLayout: HomeBottomLayout,
    shownContinueIds: Set<String>,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit,
) {
    val renderQueue: @Composable (Modifier) -> Unit = { queueModifier ->
        HomeWantQueueWidget(
            state = state,
            maxItems = HOME_QUEUE_PREVIEW_ITEMS,
            excludeEntryIds = shownContinueIds,
            isCompactColumn = bottomLayout.isCompactColumn,
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
            modifier = queueModifier,
        )
    }
    val renderDraws: @Composable () -> Unit = {
        activeDraws.forEach { gen ->
            HomeCollectionDrawWidget(
                generator = gen,
                resolvingMusicEntryId = state.resolvingMusicEntryId,
                isCompactColumn = bottomLayout.isCompactColumn,
                subscribedFeedIds = state.subscribedFeedIds,
                onAction = onAction,
                onOpenExternalUrl = onOpenExternalUrl,
                onOpenCollectionDraw = onOpenCollectionDraw,
            )
        }
    }
    if (bottomLayout.useTwoColumns) {
        Row(
            modifier = Modifier.fillMaxWidth().testTag("home_bottom_two_column_row"),
            horizontalArrangement = Arrangement.spacedBy(bottomLayout.columnGap),
            verticalAlignment = Alignment.Top,
        ) {
            renderQueue(Modifier.weight(1f))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                renderDraws()
            }
        }
    } else {
        renderQueue(Modifier)
        renderDraws()
    }
}

@Composable
internal fun HomeContinueWidget(
    items: List<InProgressItem>,
    totalInProgressCount: Int,
    readableIds: Set<String>,
    activeAudioEntryId: String?,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    modifier: Modifier = Modifier,
    entryById: Map<String, InboxEntry> = emptyMap(),
    subscribedFeedIds: Set<String> = emptySet(),
) {
    Column(
        modifier = modifier.fillMaxWidth().testTag("home_widget_continue"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        RocheSectionHeader(
            label = "Continue",
            badgeText =
                if (totalInProgressCount > 0) formatIntegerCount(totalInProgressCount) else null,
            actionLabel = "Queue →",
            actionTestTag = "home_continue_open_queue_btn",
            onActionClick = { onAction(MainAction.SelectTab(AppTab.QUEUE)) },
        )
        RocheSurfaceCard {
            items.forEachIndexed { index, item ->
                if (index > 0) {
                    RocheHairlineDivider()
                }
                InProgressRowDispatcher(
                    item = item,
                    readableIds = readableIds,
                    activeAudioEntryId = activeAudioEntryId,
                    onAction = onAction,
                    onOpenExternalUrl = onOpenExternalUrl,
                    testTagPrefix = "home_continue_item",
                    entryById = entryById,
                    subscribedFeedIds = subscribedFeedIds,
                )
            }
        }
    }
}

@Composable
internal fun HomeInboxWidget(
    state: HomeUiState,
    maxItems: Int,
    onAction: (MainAction) -> Unit,
    modifier: Modifier = Modifier,
    excludeEntryIds: Set<String> = emptySet(),
    activeAudioEntryId: String? = null,
    onOpenExternalUrl: (String) -> Unit = {},
) {
    val newFeedEntries =
        remember(state.allEntries) { state.allEntries.filter { it.visibleInFeedInbox && it.isNew } }
    val recentFeedEntries =
        remember(state.allEntries) { state.allEntries.filter { it.visibleInFeedInbox } }
    val newCount = state.inboxUnreadCount ?: newFeedEntries.size
    val filteredNew =
        remember(newFeedEntries, excludeEntryIds) {
            newFeedEntries.filter { it.id !in excludeEntryIds }
        }
    val allNewInContinue = newCount > 0 && filteredNew.isEmpty()
    val previewEntries =
        remember(filteredNew, recentFeedEntries, excludeEntryIds, allNewInContinue, maxItems) {
            if (allNewInContinue) {
                emptyList()
            } else {
                val filteredRecent = recentFeedEntries.filter { it.id !in excludeEntryIds }
                filteredNew.ifEmpty { filteredRecent }.take(maxItems)
            }
        }
    val headerBadge =
        if (state.isInitialLoading && previewEntries.isEmpty()) {
            null
        } else {
            resolveHomeInboxHeaderBadge(newCount, previewEntries.isNotEmpty())
        }
    val openInbox = { onAction(MainAction.SelectTab(AppTab.INBOX)) }

    Column(
        modifier = modifier.fillMaxWidth().testTag("home_widget_inbox"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        RocheSectionHeader(
            label = "Inbox",
            badgeText = headerBadge,
            actionLabel = "All →",
            actionTestTag = "home_open_inbox_btn",
            onActionClick = openInbox,
        )
        RocheSurfaceCard {
            HomeInboxCardContent(
                isInitialLoading = state.isInitialLoading,
                allNewInContinue = allNewInContinue,
                previewEntries = previewEntries,
                activeAudioEntryId = activeAudioEntryId,
                onOpenInbox = openInbox,
                onAction = onAction,
                onOpenExternalUrl = onOpenExternalUrl,
            )
        }
    }
}

@Composable
private fun HomeInboxCardContent(
    isInitialLoading: Boolean,
    allNewInContinue: Boolean,
    previewEntries: List<InboxEntry>,
    activeAudioEntryId: String?,
    onOpenInbox: () -> Unit,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val onOpenVideo = resolveVideoOpenCallback(onOpenExternalUrl)
    when {
        isInitialLoading && previewEntries.isEmpty() ->
            RocheCardLoadingState(
                label = "Loading inbox…",
                testTag = "home_inbox_loading_state",
            )
        allNewInContinue ->
            HomeActionNoteCardBody(
                message = "All unread items are currently in Continue above.",
                actionLabel = "Open Inbox",
                onActionClick = onOpenInbox,
            )
        previewEntries.isEmpty() ->
            HomeInboxEmptyBody(onOpenInbox = onOpenInbox, onAction = onAction)
        else ->
            HomeInboxPreviewList(
                previewEntries = previewEntries,
                activeAudioEntryId = activeAudioEntryId,
                onOpenEntry = { entry ->
                    openHomeInboxEntry(entry, onAction, onOpenExternalUrl, onOpenVideo)
                },
                onLongPressEntry = { onAction(MainAction.OpenContextSheet(it)) },
            )
    }
}

private fun resolveHomeInboxHeaderBadge(newCount: Int, hasPreviewEntries: Boolean): String? =
    when {
        newCount > 0 -> formatIntegerCount(newCount)
        hasPreviewEntries -> "Caught up · Recent"
        else -> null
    }

private fun openHomeInboxEntry(
    entry: InboxEntry,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onOpenVideo: (SmartTubeVideoRequest) -> Unit,
) {
    resolveInboxEntryOpenAction(
        entry = entry,
        onOpenReader = { onAction(MainAction.OpenReader(it)) },
        onOpenExternalUrl = onOpenExternalUrl,
        onOpenVideo = onOpenVideo,
    )()
}

@Composable
private fun HomeActionNoteCardBody(
    message: String,
    actionLabel: String,
    onActionClick: () -> Unit,
    stackVertically: Boolean = false,
    actionTestTag: String? = null,
) {
    val colors = LocalRocheColors.current
    val buttonModifier = if (actionTestTag != null) Modifier.testTag(actionTestTag) else Modifier
    if (stackVertically) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = message,
                color = colors.textMuted,
                fontSize = 12.sp,
                lineHeight = 16.sp,
            )
            HeaderActionButton(
                label = actionLabel,
                onClick = onActionClick,
                modifier = buttonModifier,
            )
        }
    } else {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = message,
                color = colors.textMuted,
                fontSize = 12.5.sp,
                modifier = Modifier.weight(1f).padding(end = 8.dp),
            )
            HeaderActionButton(
                label = actionLabel,
                onClick = onActionClick,
                modifier = buttonModifier,
            )
        }
    }
}

@Composable
private fun HomeInboxPreviewList(
    previewEntries: List<InboxEntry>,
    activeAudioEntryId: String?,
    onOpenEntry: (InboxEntry) -> Unit,
    onLongPressEntry: (String) -> Unit,
) {
    previewEntries.forEachIndexed { index, entry ->
        if (index > 0) {
            RocheHairlineDivider()
        }
        HomeInboxPreviewRow(
            entry = entry,
            isPlayingAudio = entry.id == activeAudioEntryId,
            onClick = { onOpenEntry(entry) },
            onLongClick = { onLongPressEntry(entry.id) },
        )
    }
}

@Composable
private fun HomeInboxEmptyBody(
    onOpenInbox: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(
        modifier = Modifier.fillMaxWidth().padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "Your feed inbox is caught up.",
            color = colors.textMuted,
            fontSize = 12.5.sp,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HeaderActionButton(label = "Open Inbox", onClick = onOpenInbox)
            HeaderActionButton(
                label = "Manage Feeds",
                onClick = { onAction(MainAction.SelectTab(AppTab.FEEDS)) },
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HomeInboxPreviewRow(
    entry: InboxEntry,
    isPlayingAudio: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    testTagPrefix: String = "home_inbox_item",
) {
    val colors = LocalRocheColors.current
    val deArrow = rememberInboxEntryDeArrow(entry)
    val hasThumbSource = entry.hasThumbnailSource() || !deArrow.primaryThumbnailUrl.isNullOrBlank()
    val rowBg = if (isPlayingAudio) colors.accentBlue.copy(alpha = 0.12f) else Color.Transparent

    Row(
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 56.dp)
                .background(rowBg)
                .drawLeftAccentBar(if (isPlayingAudio) colors.accentBlue else null)
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = onLongClick,
                    onLongClickLabel = "More entry actions",
                )
                .padding(horizontal = 12.dp, vertical = 9.dp)
                .testTag("${testTagPrefix}_${entry.id}"),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (hasThumbSource) {
            EntryLandscapeThumbnail(
                entry = entry,
                width = 80.dp,
                height = 54.dp,
                cornerRadius = RocheCornerRadius.Small,
                showBorder = true,
                deArrow = deArrow,
            )
        }
        HomeInboxPreviewTextColumn(
            entry = entry,
            displayTitle = deArrow.displayTitle,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun HomeInboxPreviewTextColumn(
    entry: InboxEntry,
    displayTitle: String,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val headlineFamily = currentHeadlineFontFamily()
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(
            text = remember(displayTitle) { formatInlineMathAnnotated(displayTitle) },
            color = if (entry.isNew) colors.textPrimary else colors.textSecondary,
            fontFamily = headlineFamily,
            fontSize = 14.5.sp,
            lineHeight = 19.sp,
            fontWeight = if (entry.isNew) FontWeight.Medium else FontWeight.Normal,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        val durationSuffix =
            entry.duration
                ?.trim()
                ?.takeIf { entry.isVideo && it.isNotEmpty() }
                ?.let { " · $it" }
                .orEmpty()
        EntrySourceMetadataRow(
            entry = entry,
            trailingMetaText = "· ${entry.formattedPublishedLabel}$durationSuffix",
            showOfflineIndicator = true,
            showStarDot = entry.isFavorite,
        )
    }
}

@Composable
internal fun HomeWantQueueWidget(
    state: HomeUiState,
    maxItems: Int,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    modifier: Modifier = Modifier,
    excludeEntryIds: Set<String> = emptySet(),
    isCompactColumn: Boolean = false,
) {
    val previewItems =
        remember(state.catalog.wantToReadPreview, excludeEntryIds, maxItems) {
            state.catalog.wantToReadPreview
                .filter { it.entry.id !in excludeEntryIds }
                .take(maxItems)
        }
    val totalCount = state.catalog.wantItemCount
    val otherWantCount =
        remember(state.catalog.wantQueues) {
            state.catalog.wantQueues
                .filter { it.collectionId != WANT_TO_READ_COLLECTION_ID }
                .sumOf { it.entryCount }
        }
    val offlineCount = state.offlineEntryCount
    val offlineLabel = if (offlineCount > 0) "Offline ($offlineCount)" else "Offline"

    Column(
        modifier = modifier.fillMaxWidth().testTag("home_widget_queue_want"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        RocheSectionHeader(
            label = "Queue",
            badgeText = if (totalCount > 0) formatIntegerCount(totalCount) else null,
            secondaryActionLabel = if (isCompactColumn) null else offlineLabel,
            secondaryActionTestTag = if (isCompactColumn) null else "home_open_offline_btn",
            onSecondaryActionClick =
                if (isCompactColumn) {
                    null
                } else {
                    { onAction(MainAction.SelectTab(AppTab.OFFLINE)) }
                },
            actionLabel = "All →",
            actionTestTag = "home_open_queue_btn",
            onActionClick = { onAction(MainAction.SelectTab(AppTab.QUEUE)) },
        )
        RocheSurfaceCard {
            HomeWantQueueCardBody(
                previewItems = previewItems,
                totalCount = totalCount,
                otherWantCount = otherWantCount,
                offlineLabel = offlineLabel,
                isCompactColumn = isCompactColumn,
                state = state,
                onAction = onAction,
                onOpenExternalUrl = onOpenExternalUrl,
            )
        }
    }
}

@Composable
private fun HomeWantQueueCardBody(
    previewItems: List<RankedCatalogEntry>,
    totalCount: Int,
    otherWantCount: Int,
    offlineLabel: String,
    isCompactColumn: Boolean,
    state: HomeUiState,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val horizontalPadding = if (isCompactColumn) 10.dp else 12.dp
    val hasNoVisibleItems = previewItems.isEmpty() && otherWantCount == 0
    when {
        hasNoVisibleItems && state.isInitialLoading ->
            RocheCardLoadingState(
                label = "Loading queue…",
                testTag = "home_queue_loading_state",
            )
        hasNoVisibleItems ->
            HomeWantQueueEmptyCardBody(
                totalCount = totalCount,
                isCompactColumn = isCompactColumn,
                onAction = onAction,
            )
        else ->
            HomeWantQueuePopulatedBody(
                previewItems = previewItems,
                otherWantCount = otherWantCount,
                isCompactColumn = isCompactColumn,
                horizontalPadding = horizontalPadding,
                state = state,
                onAction = onAction,
                onOpenExternalUrl = onOpenExternalUrl,
            )
    }
    if (isCompactColumn) {
        HomeQueueFooterRow(
            label = offlineLabel,
            showTopDivider = true,
            horizontalPadding = horizontalPadding,
            testTag = "home_open_offline_btn",
            onClick = { onAction(MainAction.SelectTab(AppTab.OFFLINE)) },
        )
    }
}

@Composable
private fun HomeWantQueueEmptyCardBody(
    totalCount: Int,
    isCompactColumn: Boolean,
    onAction: (MainAction) -> Unit,
) {
    if (totalCount > 0) {
        HomeActionNoteCardBody(
            message = "All saved items are currently in Continue above.",
            actionLabel = "Open Queue",
            onActionClick = { onAction(MainAction.SelectTab(AppTab.QUEUE)) },
            stackVertically = isCompactColumn,
        )
    } else {
        HomeActionNoteCardBody(
            message = "Save URLs or add works to your synced Queue to read, watch, or listen next.",
            actionLabel = "+ Save URL",
            onActionClick = { onAction(MainAction.OpenAddSheet()) },
            stackVertically = isCompactColumn,
            actionTestTag = "home_queue_save_url_btn",
        )
    }
}

@Composable
private fun HomeWantQueuePopulatedBody(
    previewItems: List<RankedCatalogEntry>,
    otherWantCount: Int,
    isCompactColumn: Boolean,
    horizontalPadding: Dp,
    state: HomeUiState,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    HomeWantQueuePreviewList(
        items = previewItems,
        isCompactColumn = isCompactColumn,
        state = state,
        onAction = onAction,
        onOpenExternalUrl = onOpenExternalUrl,
    )
    if (otherWantCount > 0) {
        val summaryLabel =
            if (isCompactColumn) {
                "+${formatIntegerCount(otherWantCount)} more"
            } else {
                "+${formatIntegerCount(otherWantCount)} in other Want queues"
            }
        HomeQueueFooterRow(
            label = summaryLabel,
            showTopDivider = previewItems.isNotEmpty(),
            horizontalPadding = horizontalPadding,
            testTag = "home_other_want_queues_row",
            onClick = { onAction(MainAction.SelectTab(AppTab.QUEUE)) },
        )
    }
}

@Composable
private fun HomeQueueFooterRow(
    label: String,
    showTopDivider: Boolean,
    horizontalPadding: Dp,
    testTag: String,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    if (showTopDivider) {
        RocheHairlineDivider()
    }
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(role = Role.Button, onClick = onClick)
                .padding(horizontal = horizontalPadding, vertical = 10.dp)
                .testTag(testTag),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            color = colors.textSecondary,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(end = 6.dp),
        )
        Text(text = "Open →", color = colors.accentBlue, fontSize = 12.sp, maxLines = 1)
    }
}

@Composable
private fun HomeWantQueuePreviewList(
    items: List<RankedCatalogEntry>,
    isCompactColumn: Boolean,
    state: HomeUiState,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val onOpenVideo = resolveVideoOpenCallback(onOpenExternalUrl)
    items.forEachIndexed { index, item ->
        if (index > 0) {
            RocheHairlineDivider()
        }
        HomeWantCatalogPreviewRow(
            item = item,
            videoDuration = state.entryById[item.entry.id]?.takeIf { it.isVideo }?.duration,
            isCompactColumn = isCompactColumn,
            onClick =
                resolveHomeWantItemClick(item, state, onAction, onOpenExternalUrl, onOpenVideo),
            onLongClick = {
                if (item.entry.id in state.readableEntryIds) {
                    onAction(MainAction.OpenContextSheet(item.entry.id))
                } else {
                    onAction(
                        MainAction.OpenCatalogEntryContextSheet(
                            CatalogEntryContextTarget(entry = item.entry)
                        )
                    )
                }
            },
        )
    }
}

private fun resolveHomeWantItemClick(
    want: RankedCatalogEntry,
    state: HomeUiState,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onOpenVideo: (SmartTubeVideoRequest) -> Unit,
): () -> Unit {
    val inboxMatch = state.entryById[want.entry.id]
    return resolveCatalogEntryOpenAction(
        entryId = want.entry.id,
        externalUrl = want.entry.url,
        readableIds = state.readableEntryIds,
        onOpenReader = { onAction(MainAction.OpenReader(it)) },
        onOpenExternalUrl = onOpenExternalUrl,
        entryKind = want.entry.kind,
        onOpenCatalogDetail = { onAction(MainAction.OpenCatalogDetailSheet(it)) },
        title = want.entry.title,
        channel = inboxMatch?.feedTitle ?: want.entry.creators.firstOrNull(),
        readProgress = inboxMatch?.readProgress ?: 0.0,
        durationSeconds = parseDurationToSecondsLong(inboxMatch?.duration),
        onOpenVideo = onOpenVideo,
        subscribedFeedIds = state.subscribedFeedIds,
        onOpenFeed = { onAction(MainAction.FilterByFeed(it)) },
    ) ?: { onAction(MainAction.OpenWantQueue()) }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HomeWantCatalogPreviewRow(
    item: RankedCatalogEntry,
    videoDuration: String? = null,
    isCompactColumn: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val deArrow = rememberDeArrowUi(item.entry.url, item.entry.title, item.entry.thumbnailUrl)
    val horizontalPadding = if (isCompactColumn) 10.dp else 12.dp
    val meta = remember(item.entry, videoDuration) { formatHomeWantMeta(item, videoDuration) }
    val foundInSummary =
        remember(item.entry.metadataJson) {
            formatFoundInQueueSummary(extractFoundInSources(item.entry.metadataJson))
        }
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = onLongClick,
                    onLongClickLabel = "More entry actions",
                )
                .padding(horizontal = horizontalPadding, vertical = 9.dp)
                .testTag("home_want_item_${item.entry.id}"),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CatalogCoverThumbnail(
            thumbnailUrl = deArrow.primaryThumbnailUrl,
            fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
            preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
            kind = item.entry.kind,
            size = 38.dp,
        )
        HomeWantCatalogPreviewTextColumn(
            entryId = item.entry.id,
            displayTitle = deArrow.displayTitle,
            meta = meta,
            foundInSummary = foundInSummary,
            isCompactColumn = isCompactColumn,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun HomeWantCatalogPreviewTextColumn(
    entryId: String,
    displayTitle: String,
    meta: String,
    foundInSummary: String?,
    isCompactColumn: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val headlineFamily = currentHeadlineFontFamily()
    val titleFontSize = if (isCompactColumn) 13.5.sp else 14.sp
    val titleLineHeight = if (isCompactColumn) 18.sp else 19.sp
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = remember(displayTitle) { formatInlineMathAnnotated(displayTitle) },
            color = colors.textPrimary,
            fontFamily = headlineFamily,
            fontSize = titleFontSize,
            lineHeight = titleLineHeight,
            fontWeight = FontWeight.Normal,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (meta.isNotBlank()) {
            Text(
                text = meta,
                color = colors.textMuted,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (foundInSummary != null) {
            Text(
                text = foundInSummary,
                color = colors.textMuted,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("home_want_found_in_$entryId"),
            )
        }
    }
}

private fun formatHomeWantMeta(item: RankedCatalogEntry, videoDuration: String?): String =
    buildList {
        item.entry.url?.let(::extractCleanDomain)?.takeIf { it.isNotBlank() }?.let(::add)
        videoDuration?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
        add(item.entry.kind.displayLabel)
    }
    .joinToString(" · ")

internal data class HomeBottomLayout(
    val useTwoColumns: Boolean,
    val isCompactColumn: Boolean,
    val columnGap: Dp,
)

internal fun resolveHomeBottomLayout(
    viewportWidth: Dp,
    hasActiveDraws: Boolean,
    fontScale: Float = 1f,
): HomeBottomLayout {
    val safeFontScale = fontScale.coerceAtLeast(1f)
    val safeWidth =
        if (viewportWidth.isSpecified && viewportWidth.value.isFinite()) {
            viewportWidth
        } else {
            DEFAULT_VIEWPORT_WIDTH
        }
    val useTwoColumns = hasActiveDraws && safeWidth / safeFontScale >= TWO_COLUMN_BOTTOM_BREAKPOINT
    val columnGap = if (safeWidth >= WIDE_HOME_BREAKPOINT) WIDE_COLUMN_GAP else COMPACT_COLUMN_GAP
    val columnWidth =
        if (useTwoColumns) {
            (safeWidth - HOME_HORIZONTAL_PADDING * 2 - columnGap) / 2
        } else {
            safeWidth - HOME_HORIZONTAL_PADDING * 2
        }
    return HomeBottomLayout(
        useTwoColumns = useTwoColumns,
        isCompactColumn = columnWidth / safeFontScale < COMPACT_COLUMN_BREAKPOINT,
        columnGap = columnGap,
    )
}

internal fun computeHomeInboxMaxItems(
    viewportWidth: Dp,
    viewportHeight: Dp,
    fontScale: Float = 1f,
): Int {
    if (!viewportHeight.isSpecified || !viewportHeight.value.isFinite()) {
        return DEFAULT_HOME_INBOX_ITEMS
    }
    val safeFontScale = fontScale.coerceAtLeast(1f)
    val isWideWidth =
        viewportWidth.isSpecified &&
            viewportWidth.value.isFinite() &&
            viewportWidth >= WIDE_HOME_BREAKPOINT
    val baseRowHeightDp =
        if (isWideWidth) {
            WIDE_INBOX_ROW_HEIGHT_DP
        } else {
            COMPACT_INBOX_ROW_HEIGHT_DP
        }
    val estimatedRowHeightDp =
        baseRowHeightDp * (1f + (safeFontScale - 1f) * FONT_SCALE_ROW_GROWTH_FACTOR)
    val targetCardHeightDp =
        (viewportHeight.value * HOME_INBOX_TARGET_HEIGHT_FRACTION - HOME_INBOX_CHROME_HEIGHT_DP)
            .coerceAtLeast(MIN_INBOX_CARD_HEIGHT_DP)
    return (targetCardHeightDp / estimatedRowHeightDp)
        .roundToInt()
        .coerceIn(MIN_HOME_INBOX_ITEMS, MAX_HOME_INBOX_ITEMS)
}

private val HOME_HORIZONTAL_PADDING = 14.dp
private val DEFAULT_VIEWPORT_WIDTH = 412.dp
private val WIDE_COLUMN_GAP = 14.dp
private val COMPACT_COLUMN_GAP = 12.dp
private val TWO_COLUMN_BOTTOM_BREAKPOINT = 340.dp
private val COMPACT_COLUMN_BREAKPOINT = 250.dp
private val WIDE_HOME_BREAKPOINT = 540.dp
private const val FONT_SCALE_ROW_GROWTH_FACTOR = 0.7f
private const val HOME_INBOX_TARGET_HEIGHT_FRACTION = 2f / 3f
private const val HOME_INBOX_CHROME_HEIGHT_DP = 78f
private const val MIN_INBOX_CARD_HEIGHT_DP = 180f
private const val WIDE_INBOX_ROW_HEIGHT_DP = 64f
private const val COMPACT_INBOX_ROW_HEIGHT_DP = 70f
private const val DEFAULT_HOME_INBOX_ITEMS = 6
private const val MIN_HOME_INBOX_ITEMS = 3
private const val MAX_HOME_INBOX_ITEMS = 12
private const val HOME_CONTINUE_ITEMS = 4
private const val HOME_QUEUE_PREVIEW_ITEMS = 4
