package com.grayvines.roche.ui.inbox

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.InboxFormatFilter
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.HiddenFromInboxBadge
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.formatIntegerCount
import com.grayvines.roche.ui.shell.InboxUiState
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes

private const val LABEL_REFRESHING = "Refreshing…"

internal fun resolveInboxRefreshAction(selectedFeedId: String?): MainAction =
    if (selectedFeedId != null) {
        MainAction.RefreshFeed(selectedFeedId)
    } else {
        MainAction.ManualRefresh
    }

internal fun isInboxScopeRefreshing(state: InboxUiState, selectedFeedId: String?): Boolean =
    if (selectedFeedId != null) {
        selectedFeedId in state.refreshingFeedIds
    } else {
        state.isManualRefreshing
    }

internal fun resolveInboxHeaderBadgeText(
    state: InboxUiState,
    entries: List<InboxEntry>,
    selectedFeedId: String?,
    selectedFeed: FeedItem?,
    selectedTag: String?,
): String? {
    if (state.isInitialLoading && entries.isEmpty()) return null
    val effectiveHasMore =
        selectedFeedId == state.selectedFeedId && selectedTag == state.selectedTag && state.hasMore
    val noFormatFilter = state.activeFormatFilter == InboxFormatFilter.ALL
    return when {
        selectedFeedId != null && selectedTag == null ->
            resolveSingleFeedHeaderBadgeText(
                state = state,
                entriesSize = entries.size,
                selectedFeed = selectedFeed,
                noFormatFilter = noFormatFilter,
                effectiveHasMore = effectiveHasMore,
            )
        selectedFeedId == null && selectedTag == null ->
            resolveUnscopedInboxBadgeText(
                state = state,
                entriesSize = entries.size,
                noFormatFilter = noFormatFilter,
                effectiveHasMore = effectiveHasMore,
            )
        else -> formatBoundedEntryCount(entries.size, effectiveHasMore)
    }
}

private fun resolveSingleFeedHeaderBadgeText(
    state: InboxUiState,
    entriesSize: Int,
    selectedFeed: FeedItem?,
    noFormatFilter: Boolean,
    effectiveHasMore: Boolean,
): String? =
    when {
        selectedFeed != null ->
            resolveScopedFeedBadgeText(
                selectedFeed = selectedFeed,
                activeFilter = state.activeFilter,
                noFormatFilter = noFormatFilter,
                entriesSize = entriesSize,
                hasMore = effectiveHasMore,
            )
        state.isInitialLoading -> null
        else -> formatBoundedEntryCount(entriesSize, effectiveHasMore)
    }

private fun resolveUnscopedInboxBadgeText(
    state: InboxUiState,
    entriesSize: Int,
    noFormatFilter: Boolean,
    effectiveHasMore: Boolean,
): String =
    if (state.activeFilter == InboxFilter.UNREAD && noFormatFilter) {
        state.inboxUnreadCount?.let(::formatIntegerCount)
            ?: formatBoundedEntryCount(entriesSize, effectiveHasMore)
    } else {
        formatBoundedEntryCount(entriesSize, effectiveHasMore)
    }

internal fun shouldShowScopedFeedStatusBanners(
    entriesEmpty: Boolean,
    isInitialLoading: Boolean,
    hasEntriesAtAll: Boolean,
): Boolean = !(entriesEmpty && !isInitialLoading && !hasEntriesAtAll)

private fun resolveScopedFeedBadgeText(
    selectedFeed: FeedItem,
    activeFilter: InboxFilter,
    noFormatFilter: Boolean,
    entriesSize: Int,
    hasMore: Boolean,
): String {
    if (!noFormatFilter) {
        return formatBoundedEntryCount(entriesSize, hasMore)
    }
    if (!hasMore) {
        return formatIntegerCount(entriesSize)
    }
    val exactTotal =
        when (activeFilter) {
            InboxFilter.UNREAD -> selectedFeed.unreadCount
            InboxFilter.ALL -> selectedFeed.entryCount
            InboxFilter.FINISHED -> selectedFeed.consumedCount
            InboxFilter.ARCHIVED,
            InboxFilter.STARRED -> null
        }
    return if (exactTotal != null && exactTotal >= entriesSize) {
        formatIntegerCount(exactTotal)
    } else {
        formatBoundedEntryCount(entriesSize, hasMore = true)
    }
}

private fun formatBoundedEntryCount(count: Int, hasMore: Boolean): String =
    if (hasMore) "${formatIntegerCount(count)}+" else formatIntegerCount(count)

internal enum class ScopedFeedEmptyPrimaryActionKind {
    RESUME_FEED,
    RETRY_REFRESH,
    SHOW_ALL_ITEMS,
    CLEAR_FILTERS,
    RESET_FILTERS,
    REFRESH_FEED,
}

internal data class ScopedFeedEmptyStateModel(
    val headline: String,
    val detail: String?,
    val primaryActionLabel: String,
    val primaryActionKind: ScopedFeedEmptyPrimaryActionKind,
    val isPrimaryActionBusy: Boolean = false,
)

internal fun resolveScopedFeedEmptyState(
    feed: FeedItem,
    hasEntriesAtAll: Boolean,
    activeFilter: InboxFilter,
    activeFormatFilter: InboxFormatFilter,
    isRefreshing: Boolean,
): ScopedFeedEmptyStateModel {
    val cleanTitle = stripInlineMathDelimiters(feed.title).trim().ifBlank { "This feed" }
    val hasFormatFilter = activeFormatFilter != InboxFormatFilter.ALL
    val hasStatusFilter = activeFilter != InboxFilter.ALL
    return when {
        hasEntriesAtAll && hasFormatFilter ->
            ScopedFeedEmptyStateModel(
                headline = "No items in $cleanTitle match these filters.",
                detail = null,
                primaryActionLabel = "Clear Filters",
                primaryActionKind = ScopedFeedEmptyPrimaryActionKind.CLEAR_FILTERS,
            )
        hasEntriesAtAll && hasStatusFilter ->
            ScopedFeedEmptyStateModel(
                headline = resolveFilteredStatusEmptyHeadline(cleanTitle, activeFilter),
                detail = null,
                primaryActionLabel = "Show All Items",
                primaryActionKind = ScopedFeedEmptyPrimaryActionKind.SHOW_ALL_ITEMS,
            )
        !feed.isActive ->
            ScopedFeedEmptyStateModel(
                headline = "$cleanTitle is paused.",
                detail = "Resume this feed to check for new items.",
                primaryActionLabel = "Resume Feed",
                primaryActionKind = ScopedFeedEmptyPrimaryActionKind.RESUME_FEED,
            )
        feed.hasPollError ->
            ScopedFeedEmptyStateModel(
                headline = "Couldn't refresh $cleanTitle.",
                detail = feed.lastError?.trim()?.takeIf { it.isNotEmpty() },
                primaryActionLabel = if (isRefreshing) LABEL_REFRESHING else "Retry Refresh",
                primaryActionKind = ScopedFeedEmptyPrimaryActionKind.RETRY_REFRESH,
                isPrimaryActionBusy = isRefreshing,
            )
        hasFormatFilter ->
            ScopedFeedEmptyStateModel(
                headline = "No ${activeFormatFilter.label.lowercase()} in $cleanTitle.",
                detail = null,
                primaryActionLabel = "Clear Filters",
                primaryActionKind = ScopedFeedEmptyPrimaryActionKind.RESET_FILTERS,
            )
        else ->
            ScopedFeedEmptyStateModel(
                headline = "No items in $cleanTitle yet.",
                detail = null,
                primaryActionLabel = if (isRefreshing) LABEL_REFRESHING else "Refresh Feed",
                primaryActionKind = ScopedFeedEmptyPrimaryActionKind.REFRESH_FEED,
                isPrimaryActionBusy = isRefreshing,
            )
    }
}

private fun resolveFilteredStatusEmptyHeadline(
    cleanTitle: String,
    activeFilter: InboxFilter,
): String =
    when (activeFilter) {
        InboxFilter.UNREAD -> "No new items in $cleanTitle."
        InboxFilter.FINISHED -> "No finished items in $cleanTitle."
        InboxFilter.ARCHIVED -> "No dismissed items in $cleanTitle."
        InboxFilter.STARRED -> "No starred items in $cleanTitle."
        InboxFilter.ALL -> "No items in $cleanTitle yet."
    }

@Composable
internal fun ScopedFeedStatusBanners(
    feed: FeedItem,
    isRefreshing: Boolean,
    showPausedAndErrorBanners: Boolean = true,
    onAction: (MainAction) -> Unit,
) {
    if (!feed.showInInbox) {
        ScopedFeedHiddenIndicator(feedId = feed.id)
    }
    if (!showPausedAndErrorBanners) return
    if (!feed.isActive) {
        ScopedFeedPausedBanner(
            feedId = feed.id,
            onResume = { onAction(MainAction.ToggleFeedArchive(feed.id)) },
        )
    } else if (feed.hasPollError) {
        val errorText = feed.lastError?.trim().orEmpty()
        if (errorText.isNotEmpty()) {
            ScopedFeedErrorBanner(
                feedId = feed.id,
                errorText = errorText,
                isRefreshing = isRefreshing,
                onRetry = { onAction(MainAction.RefreshFeed(feed.id)) },
            )
        }
    }
}

@Composable
private fun ScopedFeedHiddenIndicator(feedId: String) {
    val colors = LocalRocheColors.current
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, bottom = 4.dp)
                .testTag("scoped_feed_hidden_indicator_$feedId"),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HiddenFromInboxBadge(
            fontSize = 10.sp,
            lineHeight = 14.sp,
            horizontalPadding = 6.dp,
        )
        Text(
            text = "Items stay in this feed",
            color = colors.textMuted,
            fontSize = 11.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ScopedFeedPausedBanner(
    feedId: String,
    onResume: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Control
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
                .clip(shape)
                .background(colors.surfaceElevated)
                .border(1.dp, colors.border, shape)
                .padding(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 6.dp)
                .testTag("scoped_feed_paused_banner_$feedId"),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                text = "Feed paused",
                color = colors.textPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "Updates are paused for this feed.",
                color = colors.textMuted,
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        HeaderActionButton(
            label = "Resume",
            onClick = onResume,
            style = RocheButtonStyle.PRIMARY,
            modifier = Modifier.testTag("scoped_feed_resume_btn_$feedId"),
        )
    }
}

@Composable
private fun ScopedFeedErrorBanner(
    feedId: String,
    errorText: String,
    isRefreshing: Boolean,
    onRetry: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Control
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
                .clip(shape)
                .background(colors.surfaceElevated)
                .border(1.dp, colors.accentIndianRed.copy(alpha = 0.45f), shape)
                .padding(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 6.dp)
                .testTag("scoped_feed_error_banner_$feedId"),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                text = "Refresh failed",
                color = colors.accentIndianRed,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = errorText,
                color = colors.textSecondary,
                fontSize = 11.5.sp,
                lineHeight = 15.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        HeaderActionButton(
            label = if (isRefreshing) LABEL_REFRESHING else "Retry",
            onClick = onRetry,
            enabled = !isRefreshing,
            style = RocheButtonStyle.PRIMARY,
            modifier = Modifier.testTag("scoped_feed_retry_btn_$feedId"),
        )
    }
}

@Composable
internal fun ScopedFeedEmptyState(
    feed: FeedItem,
    model: ScopedFeedEmptyStateModel,
    onAction: (MainAction) -> Unit,
    content: (@Composable () -> Unit)? = null,
) {
    val colors = LocalRocheColors.current
    Box(
        modifier =
            Modifier.fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(32.dp)
                .testTag("scoped_feed_empty_state_${feed.id}"),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = model.headline,
                color = colors.textSecondary,
                fontSize = 14.sp,
                fontWeight = FontWeight.Normal,
                textAlign = TextAlign.Center,
            )
            ScopedFeedEmptyStateDetail(model = model)
            ScopedFeedEmptyStateActions(feed = feed, model = model, onAction = onAction)
            content?.invoke()
        }
    }
}

@Composable
private fun ScopedFeedEmptyStateDetail(model: ScopedFeedEmptyStateModel) {
    val detail = model.detail?.takeIf { it.isNotBlank() } ?: return
    val colors = LocalRocheColors.current
    val detailColor =
        if (model.primaryActionKind == ScopedFeedEmptyPrimaryActionKind.RETRY_REFRESH) {
            colors.accentIndianRed
        } else {
            colors.textMuted
        }
    Text(
        text = detail,
        color = detailColor,
        fontSize = 12.sp,
        lineHeight = 17.sp,
        textAlign = TextAlign.Center,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScopedFeedEmptyStateActions(
    feed: FeedItem,
    model: ScopedFeedEmptyStateModel,
    onAction: (MainAction) -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        HeaderActionButton(
            label = model.primaryActionLabel,
            onClick = {
                dispatchScopedFeedEmptyPrimaryAction(feed.id, model.primaryActionKind, onAction)
            },
            enabled = !model.isPrimaryActionBusy,
            style = RocheButtonStyle.PRIMARY,
            modifier = Modifier.testTag("scoped_feed_empty_primary_btn"),
        )
        HeaderActionButton(
            label = "Feed Settings",
            onClick = { onAction(MainAction.OpenFeedContextSheet(feed.id)) },
            modifier = Modifier.testTag("scoped_feed_empty_settings_btn"),
        )
    }
}

internal fun dispatchScopedFeedEmptyPrimaryAction(
    feedId: String,
    kind: ScopedFeedEmptyPrimaryActionKind,
    onAction: (MainAction) -> Unit,
) {
    when (kind) {
        ScopedFeedEmptyPrimaryActionKind.RESUME_FEED -> {
            onAction(MainAction.ToggleFeedArchive(feedId))
        }
        ScopedFeedEmptyPrimaryActionKind.RETRY_REFRESH,
        ScopedFeedEmptyPrimaryActionKind.REFRESH_FEED -> {
            onAction(MainAction.RefreshFeed(feedId))
        }
        ScopedFeedEmptyPrimaryActionKind.SHOW_ALL_ITEMS,
        ScopedFeedEmptyPrimaryActionKind.CLEAR_FILTERS -> {
            onAction(MainAction.SelectFilter(InboxFilter.ALL))
            onAction(MainAction.SelectInboxFormatFilter(InboxFormatFilter.ALL))
        }
        ScopedFeedEmptyPrimaryActionKind.RESET_FILTERS -> {
            onAction(MainAction.SelectFilter(InboxFilter.UNREAD))
            onAction(MainAction.SelectInboxFormatFilter(InboxFormatFilter.ALL))
        }
    }
}
