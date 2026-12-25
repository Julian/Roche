package com.grayvines.roche.ui.feeds

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.ui.components.DeArrowUiResult
import com.grayvines.roche.ui.components.EntryLandscapeThumbnail
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.MoreDotsIcon
import com.grayvines.roche.ui.components.PodcastArtworkBox
import com.grayvines.roche.ui.components.RocheAlertDialog
import com.grayvines.roche.ui.components.RocheDropdownMenu
import com.grayvines.roche.ui.components.RocheHairlineDivider
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.components.RocheMetaPill
import com.grayvines.roche.ui.components.RocheRefreshableTabScaffold
import com.grayvines.roche.ui.components.RocheTabLoadingState
import com.grayvines.roche.ui.components.RocheTabTopHeader
import com.grayvines.roche.ui.components.STACKED_FAB_LIST_BOTTOM_PADDING
import com.grayvines.roche.ui.components.SiteFaviconBadge
import com.grayvines.roche.ui.components.formatHumanByteSize
import com.grayvines.roche.ui.components.rememberDeArrowUi
import com.grayvines.roche.ui.components.rocheAnimateItem
import com.grayvines.roche.ui.queue.isPlayedOrReadOfflineEntry
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.OfflineUiState
import com.grayvines.roche.ui.shell.isUnpinnedDestination
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheCornerRadius
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

@Composable
fun OfflineTabContent(
    state: OfflineUiState,
    onAction: (MainAction) -> Unit,
    listState: LazyListState = rememberLazyListState(),
) {
    val offlineEntries = state.offlineEntries
    val downloadingOnly =
        remember(state.inFlightOfflineEntryIds, state.entryById, offlineEntries) {
            val cachedIds = offlineEntries.mapTo(HashSet()) { it.id }
            state.inFlightOfflineEntryIds.mapNotNull { id ->
                if (id in cachedIds) null else state.entryById[id]
            }
        }
    val playedCount =
        remember(offlineEntries) { offlineEntries.count(::isPlayedOrReadOfflineEntry) }
    var confirmRemovePlayed by rememberSaveable { mutableStateOf(false) }

    RocheRefreshableTabScaffold(
        isRefreshing = state.isManualRefreshing,
        onRefresh = { onAction(MainAction.ManualRefresh) },
        pullToRefreshTestTag = "offline_pull_to_refresh",
        header = {
            OfflineTopHeaderBar(
                state = state,
                count = offlineEntries.size,
                playedCount = playedCount,
                onRemovePlayed = { confirmRemovePlayed = true },
                onAction = onAction,
            )
            if (offlineEntries.isNotEmpty() || state.totalOfflineCacheBytes > 0L) {
                OfflineVaultSubHeader(
                    totalBytes = state.totalOfflineCacheBytes,
                    playedCount = playedCount,
                )
            }
        },
    ) {
        OfflineVaultBody(
            state = state,
            offlineEntries = offlineEntries,
            downloadingOnly = downloadingOnly,
            listState = listState,
            onAction = onAction,
        )
    }
    if (confirmRemovePlayed) {
        OfflineRemovePlayedDialog(
            playedCount = playedCount,
            onDismiss = { confirmRemovePlayed = false },
            onConfirm = {
                confirmRemovePlayed = false
                onAction(MainAction.EvictPlayedOfflineEntries)
            },
        )
    }
}

@Composable
private fun OfflineVaultBody(
    state: OfflineUiState,
    offlineEntries: List<InboxEntry>,
    downloadingOnly: List<InboxEntry>,
    listState: LazyListState,
    onAction: (MainAction) -> Unit,
) {
    when {
        offlineEntries.isEmpty() && downloadingOnly.isEmpty() && state.isInitialLoading ->
            RocheTabLoadingState(
                label = "Loading offline vault…",
                testTag = "offline_loading_state",
            )
        offlineEntries.isEmpty() && downloadingOnly.isEmpty() -> OfflineVaultEmptyState()
        else ->
            OfflineVaultListBody(
                downloadingOnly = downloadingOnly,
                offlineEntries = offlineEntries,
                state = state,
                listState = listState,
                onAction = onAction,
            )
    }
}

@Composable
private fun OfflineVaultEmptyState() {
    val colors = LocalRocheColors.current
    Box(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            "No offline entries cached on this device.",
            color = colors.textMuted,
            fontSize = 13.sp,
        )
    }
}

@Composable
private fun OfflineVaultListBody(
    downloadingOnly: List<InboxEntry>,
    offlineEntries: List<InboxEntry>,
    state: OfflineUiState,
    listState: LazyListState,
    onAction: (MainAction) -> Unit,
) {
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(top = 4.dp, bottom = STACKED_FAB_LIST_BOTTOM_PADDING),
    ) {
        if (downloadingOnly.isNotEmpty()) {
            items(items = downloadingOnly, key = { it.id }) { entry ->
                Column(modifier = Modifier.fillMaxWidth().rocheAnimateItem(this)) {
                    OfflineVaultEntryRow(
                        entry = entry,
                        cachedBytes = null,
                        isDownloading = true,
                        isPlayedOrRead = isPlayedOrReadOfflineEntry(entry),
                        onOpen = { onAction(MainAction.OpenReader(entry.id)) },
                        onRemove = {},
                    )
                    RocheHairlineDivider(inset = 16.dp)
                }
            }
        }
        items(items = offlineEntries, key = { it.id }) { entry ->
            Column(modifier = Modifier.fillMaxWidth().rocheAnimateItem(this)) {
                OfflineVaultEntryRow(
                    entry = entry,
                    cachedBytes = state.offlineBytesByEntryId[entry.id],
                    isDownloading = entry.id in state.inFlightOfflineEntryIds,
                    isPlayedOrRead = isPlayedOrReadOfflineEntry(entry),
                    onOpen = { onAction(MainAction.OpenReader(entry.id)) },
                    onRemove = { onAction(MainAction.ToggleOfflineCache(entry.id)) },
                )
                RocheHairlineDivider(inset = 16.dp)
            }
        }
    }
}

@Composable
private fun OfflineRemovePlayedDialog(
    playedCount: Int,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val noun = if (playedCount == 1) "item" else "items"
    RocheAlertDialog(
        title = "Remove played downloads?",
        onDismissRequest = onDismiss,
        text = {
            Text(
                text = "Free device storage by removing $playedCount played or read offline $noun?",
                color = colors.textSecondary,
            )
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                modifier = Modifier.testTag("offline_confirm_remove_played_btn"),
            ) {
                Text("Remove", color = colors.accentIndianRed)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = colors.textSecondary) }
        },
    )
}

@Composable
private fun OfflineTopHeaderBar(
    state: OfflineUiState,
    count: Int,
    playedCount: Int,
    onRemovePlayed: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    RocheTabTopHeader(
        title = "Offline Vault",
        badgeText = if (state.isInitialLoading && count == 0) null else count.toString(),
        onBackToHome =
            if (state.settings.isUnpinnedDestination(AppTab.OFFLINE)) {
                { onAction(MainAction.SelectTab(AppTab.HOME)) }
            } else {
                null
            },
    ) {
        if (playedCount > 0) {
            OfflineOverflowMenuButton(playedCount = playedCount, onRemovePlayed = onRemovePlayed)
        }
    }
}

@Composable
private fun OfflineOverflowMenuButton(
    playedCount: Int,
    onRemovePlayed: () -> Unit,
) {
    val colors = LocalRocheColors.current
    var menuExpanded by rememberSaveable { mutableStateOf(false) }
    Box {
        RocheIconActionButton(
            contentDescription = "More offline actions",
            outlined = false,
            onClick = { menuExpanded = true },
            modifier = Modifier.testTag("offline_more_btn"),
        ) {
            MoreDotsIcon(tint = colors.textSecondary, size = 18.dp)
        }
        RocheDropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false },
        ) {
            DropdownMenuItem(
                text = { Text("Remove Played ($playedCount)", color = colors.accentIndianRed) },
                onClick = {
                    menuExpanded = false
                    onRemovePlayed()
                },
                modifier = Modifier.testTag("offline_remove_played_btn"),
            )
        }
    }
}

@Composable
private fun OfflineVaultSubHeader(
    totalBytes: Long,
    playedCount: Int,
) {
    val colors = LocalRocheColors.current
    val sizeSummary = buildString {
        append(if (totalBytes > 0L) "${formatHumanByteSize(totalBytes)} cached" else "Cached")
        if (playedCount > 0) {
            append(" · ")
            append("$playedCount played")
        }
    }
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp)
                .testTag("offline_vault_subheader"),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = sizeSummary,
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun OfflineVaultEntryRow(
    entry: InboxEntry,
    cachedBytes: Long?,
    isDownloading: Boolean,
    isPlayedOrRead: Boolean,
    onOpen: () -> Unit,
    onRemove: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val effectiveThumb =
        remember(entry.thumbnailUrl, entry.contentHtml, entry.url) { entry.effectiveThumbnailUrl }
    val deArrow = rememberDeArrowUi(entry.url, entry.title, effectiveThumb)
    val isAudioEntry =
        entry.isPlayableAudio ||
            entry.isPodcastEpisode ||
            entry.contentType == com.grayvines.roche.model.ContentType.AUDIO
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .clickable(onClick = onOpen)
                .semantics { role = Role.Button }
                .padding(horizontal = 16.dp, vertical = 10.dp)
                .testTag("offline_row_${entry.id}"),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (isAudioEntry) {
            PodcastArtworkBox(
                entry = entry,
                size = 44.dp,
                cornerRadius = RocheCornerRadius.Small,
            )
        } else {
            EntryLandscapeThumbnail(
                entry = entry,
                width = 76.dp,
                height = 50.dp,
                cornerRadius = RocheCornerRadius.Small,
                showBorder = true,
                deArrow = deArrow,
            )
        }
        OfflineVaultMetaColumn(
            entry = entry,
            deArrow = deArrow,
            cachedBytes = cachedBytes,
            isPlayedOrRead = isPlayedOrRead,
            modifier = Modifier.weight(1f),
        )
        if (isDownloading) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp).testTag("offline_downloading_${entry.id}"),
                strokeWidth = 2.dp,
                color = colors.accentBlue,
            )
        } else {
            HeaderActionButton(
                label = "Remove",
                onClick = onRemove,
                modifier = Modifier.testTag("offline_remove_${entry.id}"),
            )
        }
    }
}

@Composable
private fun OfflineVaultMetaColumn(
    entry: InboxEntry,
    deArrow: DeArrowUiResult,
    cachedBytes: Long?,
    isPlayedOrRead: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val sizePart =
        cachedBytes?.takeIf { it > 0L }?.let { " · ${formatHumanByteSize(it)}" }.orEmpty()
    val playedLabel =
        if (
            entry.contentType == com.grayvines.roche.model.ContentType.AUDIO ||
                entry.isPlayableAudio && !entry.isArchived
        ) {
            "Played"
        } else {
            "Read"
        }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(
            text =
                remember(deArrow.displayTitle) {
                    formatInlineMathAnnotated(deArrow.displayTitle)
                },
            color = colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = 15.sp,
            fontWeight = FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isPlayedOrRead) {
                RocheMetaPill(text = playedLabel, textColor = colors.accentVerdigris)
            }
            val cleanFeedTitle =
                remember(entry.feedTitle) { stripInlineMathDelimiters(entry.feedTitle) }
            SiteFaviconBadge(
                faviconCandidates = entry.faviconCandidates,
                domain = entry.displayDomain,
                title = cleanFeedTitle,
                size = 14.dp,
            )
            Text(
                text = "$cleanFeedTitle · ${entry.contentType.wireValue.uppercase()}$sizePart",
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
    }
}
