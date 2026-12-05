@file:Suppress("TooManyFunctions")

package com.grayvines.roche.ui.queue

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.extractCleanDomain
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.data.catalog.inferForCollection
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.catalog.CatalogCollectionUiState
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheCatalogEntryRow
import com.grayvines.roche.ui.components.RocheEmptyStateCard
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.components.RocheMetaPill
import com.grayvines.roche.ui.components.RocheRefreshableTabScaffold
import com.grayvines.roche.ui.components.RocheStripTab
import com.grayvines.roche.ui.components.RocheTabTopHeader
import com.grayvines.roche.ui.components.STACKED_FAB_LIST_BOTTOM_PADDING
import com.grayvines.roche.ui.components.lazyGroupedCardRow
import com.grayvines.roche.ui.components.resolveCatalogEntryOpenAction
import com.grayvines.roche.ui.home.InProgressRowDispatcher
import com.grayvines.roche.ui.shell.InProgressItem
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainUiState
import com.grayvines.roche.ui.shell.isUnpinnedDestination
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

@Composable
fun QueueTabContent(
    state: MainUiState,
    onAction: (MainAction) -> Unit,
    listState: LazyListState = rememberLazyListState(),
    activeAudioEntryId: String? = null,
    onOpenExternalUrl: (String) -> Unit = {},
) {
    val queues = state.catalog.wantQueues
    val activeQueue =
        remember(queues, state.selectedWantCollectionId) {
            resolveActiveWantQueue(queues, state.selectedWantCollectionId)
        }
    val entries = resolveLoadedWantQueueEntries(activeQueue, state.activeWantQueue)
    val prioritizeCollectionId =
        activeQueue?.collectionId?.takeIf {
            entries.size >= 2 ||
                isWantQueueLoading(activeQueue, state.activeWantQueue) &&
                    activeQueue.entryCount >= 2
        }
    val inProgressNotInWant =
        remember(state.inProgressItems, state.catalog.wantEntryIds) {
            state.inProgressItems.count { it.entryId !in state.catalog.wantEntryIds }
        }
    val countBadge = state.catalog.wantItemCount + inProgressNotInWant

    RocheRefreshableTabScaffold(
        isRefreshing = state.isManualRefreshing,
        onRefresh = { onAction(MainAction.ManualRefresh) },
        pullToRefreshTestTag = "queue_pull_to_refresh",
        header = {
            QueueHeaderBar(
                countBadge = countBadge,
                showBackToHome = state.isUnpinnedDestination(AppTab.QUEUE),
                prioritizeCollectionId = prioritizeCollectionId,
                onBackToHome = { onAction(MainAction.SelectTab(AppTab.HOME)) },
                onPrioritize = { onAction(MainAction.StartRankingSession(it)) },
            )
        },
    ) {
        UnifiedQueuePane(
            state = state,
            queues = queues,
            activeQueue = activeQueue,
            entries = entries,
            listState = listState,
            activeAudioEntryId = activeAudioEntryId,
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    }
}

@Composable
private fun QueueHeaderBar(
    countBadge: Int,
    showBackToHome: Boolean,
    prioritizeCollectionId: String?,
    onBackToHome: () -> Unit,
    onPrioritize: (String) -> Unit,
) {
    RocheTabTopHeader(
        title = "Queue",
        badgeText = countBadge.toString(),
        onBackToHome = onBackToHome.takeIf { showBackToHome },
    ) {
        if (prioritizeCollectionId != null) {
            HeaderActionButton(
                label = "Prioritize",
                style = RocheButtonStyle.PRIMARY,
                horizontalPadding = 12.dp,
                onClick = { onPrioritize(prioritizeCollectionId) },
                modifier = Modifier.testTag("want_prioritize_btn"),
            )
        }
    }
}

@Composable
@Suppress("LongParameterList")
private fun UnifiedQueuePane(
    state: MainUiState,
    queues: List<CatalogListSummary>,
    activeQueue: CatalogListSummary?,
    entries: List<RankedCatalogEntry>,
    listState: LazyListState,
    activeAudioEntryId: String?,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val inProgress = state.inProgressItems
    if (inProgress.isEmpty() && queues.all { it.entryCount == 0 }) {
        UnifiedQueueEmptyState(onAction = onAction)
        return
    }
    val isLoadingQueue = isWantQueueLoading(activeQueue, state.activeWantQueue)
    val inProgressBadges = remember(inProgress) { buildInProgressBadgeMap(inProgress) }

    UnifiedQueueLazyList(
        state = state,
        listState = listState,
        inProgress = inProgress,
        queues = queues,
        activeQueue = activeQueue,
        entries = entries,
        isLoadingQueue = isLoadingQueue,
        inProgressBadges = inProgressBadges,
        activeAudioEntryId = activeAudioEntryId,
        onAction = onAction,
        onOpenExternalUrl = onOpenExternalUrl,
    )
}

@Composable
private fun UnifiedQueueEmptyState(onAction: (MainAction) -> Unit) {
    val colors = LocalRocheColors.current
    Box(
        modifier =
            Modifier.fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(24.dp)
                .testTag("queue_empty_state"),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "Your Queue is clear",
                color = colors.textPrimary,
                fontFamily = currentHeadlineFontFamily(),
                fontSize = 18.sp,
            )
            Text(
                text =
                    "Save articles, PDFs, movies, books, albums, or games you want to experience next, or start one to track it in progress.",
                color = colors.textMuted,
                fontSize = 13.sp,
                textAlign = TextAlign.Center,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                HeaderActionButton(
                    label = "+ Save URL",
                    style = RocheButtonStyle.PRIMARY,
                    onClick = { onAction(MainAction.OpenAddSheet()) },
                    modifier = Modifier.testTag("queue_empty_add_url_btn"),
                )
                HeaderActionButton(
                    label = "+ Add Work",
                    onClick = { onAction(MainAction.OpenQuickLogSheet(defaultToWant = true)) },
                    modifier = Modifier.testTag("queue_empty_add_work_btn"),
                )
            }
        }
    }
}

private fun resolveLoadedWantQueueEntries(
    activeQueue: CatalogListSummary?,
    wantState: CatalogCollectionUiState,
): List<RankedCatalogEntry> =
    if (activeQueue != null && wantState.collectionId == activeQueue.collectionId) {
        wantState.entries
    } else {
        emptyList()
    }

private fun isWantQueueLoading(
    activeQueue: CatalogListSummary?,
    wantState: CatalogCollectionUiState,
): Boolean =
    activeQueue != null &&
        activeQueue.entryCount > 0 &&
        (!wantState.isLoaded || wantState.collectionId != activeQueue.collectionId)

private fun buildInProgressBadgeMap(inProgress: List<InProgressItem>): Map<String, String> =
    inProgress.associate { item ->
        item.entryId to
            when (item) {
                is InProgressItem.ReaderItem -> "${item.entry.formattedProgressPct}%"
                is InProgressItem.StartedCatalogItem -> "Started"
            }
    }

@Composable
@Suppress("LongParameterList")
private fun UnifiedQueueLazyList(
    state: MainUiState,
    listState: LazyListState,
    inProgress: List<InProgressItem>,
    queues: List<CatalogListSummary>,
    activeQueue: CatalogListSummary?,
    entries: List<RankedCatalogEntry>,
    isLoadingQueue: Boolean,
    inProgressBadges: Map<String, String>,
    activeAudioEntryId: String?,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    LazyColumn(
        state = listState,
        contentPadding =
            PaddingValues(
                start = 14.dp,
                end = 14.dp,
                top = 12.dp,
                bottom = STACKED_FAB_LIST_BOTTOM_PADDING,
            ),
        modifier = Modifier.fillMaxSize().testTag("queue_list"),
    ) {
        if (inProgress.isNotEmpty()) {
            inProgressQueueItems(
                inProgress = inProgress,
                readableIds = state.readableEntryIds,
                activeAudioEntryId = activeAudioEntryId,
                onAction = onAction,
                onOpenExternalUrl = onOpenExternalUrl,
                colors = colors,
            )
        }
        if (queues.size > 1) {
            item(key = "want_queue_picker") {
                WantQueuePickerRow(
                    queues = queues,
                    activeCollectionId = activeQueue?.collectionId,
                    onSelect = { onAction(MainAction.SelectWantCollection(it)) },
                )
                Spacer(modifier = Modifier.height(10.dp))
            }
        }
        if (activeQueue != null) {
            activeWantQueueItems(
                activeQueue = activeQueue,
                entries = entries,
                isLoadingQueue = isLoadingQueue,
                readableIds = state.readableEntryIds,
                inProgressBadges = inProgressBadges,
                onAction = onAction,
                onOpenExternalUrl = onOpenExternalUrl,
                colors = colors,
            )
        }
    }
}

@Suppress("LongParameterList")
private fun LazyListScope.inProgressQueueItems(
    inProgress: List<InProgressItem>,
    readableIds: Set<String>,
    activeAudioEntryId: String?,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    colors: com.grayvines.roche.ui.theme.RocheColors,
) {
    item(key = "queue_in_progress_head") {
        InProgressSectionHeader(count = inProgress.size)
        Spacer(modifier = Modifier.height(8.dp))
    }
    itemsIndexed(items = inProgress, key = { _, item -> "in_progress_${item.entryId}" }) { idx, item
        ->
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .lazyGroupedCardRow(
                        isFirst = idx == 0,
                        isLast = idx == inProgress.lastIndex,
                        surfaceColor = colors.surface,
                        borderColor = colors.border,
                    )
        ) {
            if (idx > 0) HorizontalDivider(color = colors.border, thickness = 1.dp)
            InProgressRowDispatcher(
                item = item,
                readableIds = readableIds,
                activeAudioEntryId = activeAudioEntryId,
                onAction = onAction,
                onOpenExternalUrl = onOpenExternalUrl,
                testTagPrefix = "queue_in_progress",
            )
        }
    }
    item(key = "queue_in_progress_spacer") { Spacer(modifier = Modifier.height(16.dp)) }
}

@Suppress("LongParameterList")
private fun LazyListScope.activeWantQueueItems(
    activeQueue: CatalogListSummary,
    entries: List<RankedCatalogEntry>,
    isLoadingQueue: Boolean,
    readableIds: Set<String>,
    inProgressBadges: Map<String, String>,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    colors: com.grayvines.roche.ui.theme.RocheColors,
) {
    item(key = "want_head_${activeQueue.collectionId}") {
        WantQueueSectionHeader(
            queue = activeQueue,
            hasEntries = entries.isNotEmpty(),
            onAction = onAction,
        )
        Spacer(modifier = Modifier.height(8.dp))
    }
    if (entries.isEmpty()) {
        if (!isLoadingQueue) {
            item(key = "want_empty_${activeQueue.collectionId}") {
                WantQueueEmptySection(activeQueue = activeQueue, onAction = onAction)
            }
        }
        return
    }
    itemsIndexed(
        items = entries,
        key = { _, item -> "${activeQueue.collectionId}_${item.entry.id}" },
    ) { idx, item ->
        WantQueueLazyRowItem(
            item = item,
            activeQueue = activeQueue,
            readableIds = readableIds,
            inProgressBadge = inProgressBadges[item.entry.id],
            isFirst = idx == 0,
            isLast = idx == entries.lastIndex,
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
            colors = colors,
        )
    }
}

@Composable
private fun InProgressSectionHeader(count: Int) {
    val colors = LocalRocheColors.current
    Row(
        modifier =
            Modifier.fillMaxWidth().padding(horizontal = 2.dp).testTag("queue_in_progress_section"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "IN PROGRESS",
            color = colors.textMuted,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.8.sp,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            text = count.toString(),
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
        )
    }
}

internal fun resolveActiveWantQueue(
    queues: List<CatalogListSummary>,
    selectedId: String?,
): CatalogListSummary? =
    queues.firstOrNull { it.collectionId == selectedId }
        ?: queues.firstOrNull { it.entryCount > 0 }
        ?: queues.firstOrNull()

@Composable
private fun WantQueuePickerRow(
    queues: List<CatalogListSummary>,
    activeCollectionId: String?,
    onSelect: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            queues.forEach { queue ->
                RocheStripTab(
                    label = "${queue.title} (${queue.entryCount})",
                    selected = queue.collectionId == activeCollectionId,
                    onClick = { onSelect(queue.collectionId) },
                    modifier = Modifier.testTag("want_queue_tab_${queue.slug}"),
                )
            }
        }
        HorizontalDivider(color = colors.border, thickness = 1.dp)
    }
}

@Composable
private fun WantQueueEmptySection(
    activeQueue: CatalogListSummary?,
    onAction: (MainAction) -> Unit,
) {
    val isWantToRead = activeQueue?.collectionId == WANT_TO_READ_COLLECTION_ID
    val bodyText =
        if (isWantToRead) {
            "Share any article or PDF from your browser, or tap + to save a URL directly to Want to Read."
        } else {
            "Save movies, books, albums, or games you want to experience next and prioritize them locally."
        }
    RocheEmptyStateCard(
        title = "No entries in ${activeQueue?.title ?: "Want Queue"} yet",
        body = bodyText,
        ctaLabel = if (isWantToRead) "+ Add URL to Want to Read" else "+ Add to Want Queue",
        onCta = {
            if (isWantToRead) {
                onAction(MainAction.OpenAddSheet())
            } else {
                onAction(
                    MainAction.OpenQuickLogSheet(
                        defaultToWant = true,
                        prefillKind = EntryKind.inferForCollection(activeQueue),
                    )
                )
            }
        },
    )
}

@Suppress("LongParameterList")
@Composable
private fun WantQueueLazyRowItem(
    item: RankedCatalogEntry,
    activeQueue: CatalogListSummary?,
    readableIds: Set<String>,
    inProgressBadge: String?,
    isFirst: Boolean,
    isLast: Boolean,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    colors: com.grayvines.roche.ui.theme.RocheColors,
) {
    val onOpen =
        resolveCatalogEntryOpenAction(
            entryId = item.entry.id,
            externalUrl = item.entry.url,
            readableIds = readableIds,
            onOpenReader = { onAction(MainAction.OpenReader(it)) },
            onOpenExternalUrl = onOpenExternalUrl,
            entryKind = item.entry.kind,
            onOpenCatalogDetail = { onAction(MainAction.OpenCatalogDetailSheet(it)) },
        )
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .lazyGroupedCardRow(
                    isFirst = isFirst,
                    isLast = isLast,
                    surfaceColor = colors.surface,
                    borderColor = colors.border,
                )
    ) {
        if (!isFirst) HorizontalDivider(color = colors.border, thickness = 1.dp)
        WantQueueRow(
            item = item,
            inProgressBadge = inProgressBadge,
            onOpen = onOpen,
            onFinish = {
                onAction(MainAction.CompleteWantEntry(item.entry.id, rankImmediately = false))
            },
            onFinishAndRank = {
                onAction(MainAction.CompleteWantEntry(item.entry.id, rankImmediately = true))
            },
            onRemove = {
                activeQueue?.collectionId?.let { qId ->
                    onAction(MainAction.RemoveWantEntry(qId, item.entry.id))
                }
            },
        )
    }
}

@Composable
private fun WantQueueSectionHeader(
    queue: CatalogListSummary,
    hasEntries: Boolean,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = queue.title.uppercase(),
            color = colors.textMuted,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.8.sp,
            modifier = Modifier.semantics { heading() },
        )
        if (hasEntries) {
            if (queue.collectionId == WANT_TO_READ_COLLECTION_ID) {
                TextButton(
                    onClick = { onAction(MainAction.OpenAddSheet()) },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                    modifier = Modifier.testTag("want_to_read_add_url_btn"),
                ) {
                    Text(text = "+ Add URL", color = colors.accentBlue, fontSize = 12.sp)
                }
            } else {
                TextButton(
                    onClick = {
                        onAction(
                            MainAction.OpenQuickLogSheet(
                                defaultToWant = true,
                                prefillKind = EntryKind.inferForCollection(queue),
                            )
                        )
                    },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                    modifier = Modifier.testTag("want_add_work_btn"),
                ) {
                    Text(text = "+ Add", color = colors.accentBlue, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
@Suppress("LongParameterList")
private fun WantQueueRow(
    item: RankedCatalogEntry,
    inProgressBadge: String?,
    onOpen: (() -> Unit)?,
    onFinish: () -> Unit,
    onFinishAndRank: () -> Unit,
    onRemove: () -> Unit,
) {
    val colors = LocalRocheColors.current
    var menuExpanded by rememberSaveable(item.entry.id) { mutableStateOf(false) }
    val meta = remember(item.entry) { buildWantMetaLine(item) }

    RocheCatalogEntryRow(
        title = item.entry.title,
        onClick = onOpen ?: { menuExpanded = true },
        onLongClick = { menuExpanded = true },
        onLongClickLabel = "More queue actions",
        formatTitleMath = true,
        titleMaxLines = 2,
        contentPadding = PaddingValues(start = 12.dp, end = 4.dp, top = 9.dp, bottom = 9.dp),
        horizontalSpacing = 8.dp,
        modifier = Modifier.testTag("want_row_${item.entry.id}"),
        leadingContent = {
            Text(
                text = item.rank.toString(),
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
                textAlign = TextAlign.End,
                modifier = Modifier.width(20.dp),
            )
        },
        subtitleContent = {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (inProgressBadge != null) {
                    RocheMetaPill(text = inProgressBadge, textColor = colors.accentBlue)
                }
                if (meta.isNotBlank()) {
                    Text(
                        text = meta,
                        color = colors.textSecondary,
                        fontSize = 11.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
            }
        },
        trailingContent = {
            HeaderActionButton(label = "✓ Done", onClick = onFinish, horizontalPadding = 10.dp)
            WantQueueRowOverflowMenu(
                entryId = item.entry.id,
                title = item.entry.title,
                expanded = menuExpanded,
                onExpandedChange = { menuExpanded = it },
                onFinishAndRank = onFinishAndRank,
                onRemove = onRemove,
            )
        },
    )
}

@Composable
@Suppress("LongParameterList")
private fun WantQueueRowOverflowMenu(
    entryId: String,
    title: String,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onFinishAndRank: () -> Unit,
    onRemove: () -> Unit,
) {
    val colors = LocalRocheColors.current
    Box {
        RocheIconActionButton(
            contentDescription = "Options for $title",
            outlined = false,
            onClick = { onExpandedChange(true) },
            modifier = Modifier.testTag("want_more_btn_$entryId"),
        ) {
            Text(
                text = "⋯",
                color = colors.textSecondary,
                fontSize = 18.sp,
                fontWeight = FontWeight.Medium,
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { onExpandedChange(false) },
            containerColor = colors.surfaceElevated,
        ) {
            DropdownMenuItem(
                text = { Text("Finish & Rank", color = colors.textPrimary) },
                onClick = {
                    onExpandedChange(false)
                    onFinishAndRank()
                },
            )
            DropdownMenuItem(
                text = { Text("Remove from Queue", color = colors.accentIndianRed) },
                onClick = {
                    onExpandedChange(false)
                    onRemove()
                },
                modifier = Modifier.testTag("want_remove_item_$entryId"),
            )
        }
    }
}

private fun buildWantMetaLine(item: RankedCatalogEntry): String = buildList {
    if (item.entry.creators.isNotEmpty()) add(item.entry.creators.joinToString(", "))
    val domain = item.entry.url?.let(::extractCleanDomain)?.takeIf { it.isNotBlank() }
    if (domain != null) add(domain)
    add(item.entry.kind.displayLabel)
}
    .joinToString(" · ")
