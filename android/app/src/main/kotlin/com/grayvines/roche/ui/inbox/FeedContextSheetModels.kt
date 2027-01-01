package com.grayvines.roche.ui.inbox

import com.grayvines.roche.core.isHttpOrHttpsUrl
import com.grayvines.roche.core.resolveFeedExternalLabel
import com.grayvines.roche.core.resolveFeedExternalUrl
import com.grayvines.roche.data.InboxBatchDismissSummary
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.ui.components.formatIntegerCount
import com.grayvines.roche.ui.shell.FeedDraftSettlementKind

internal const val LABEL_REFRESHING_FEED = "Refreshing Feed…"
internal const val LABEL_REFRESH_FEED_NOW = "Refresh Feed Now"
internal const val LABEL_RETRY_NOW = "↻ Retry Now"
internal const val LABEL_SHARE_FEED_URL = "Share Feed URL…"

internal enum class FeedContextActionId {
    VIEW_FEED_ITEMS,
    REFRESH_FEED,
    YOUTUBE_BACKFILL,
    MANAGE_LINKED_FEEDS,
    SHARE_FEED_URL,
    OPEN_EXTERNAL,
    DISMISS_OLDER_7D,
    DISMISS_OLDER_30D,
    DISMISS_ALL_NEW,
    TOGGLE_PAUSE,
    UNSUBSCRIBE,
}

internal enum class FeedContextActionTone {
    DEFAULT,
    MUTED,
    DESTRUCTIVE,
}

internal data class FeedContextActionItem(
    val id: FeedContextActionId,
    val label: String,
    val testTag: String? = null,
    val tone: FeedContextActionTone = FeedContextActionTone.DEFAULT,
    val isLoading: Boolean = false,
    val enabled: Boolean = true,
)

internal data class FeedContextHealthPlan(
    val isVisible: Boolean,
    val errorText: String?,
    val showRetryButton: Boolean,
    val retryLabel: String,
    val isRetryEnabled: Boolean,
    val isRetryLoading: Boolean,
)

internal data class FeedContextSheetPlan(
    val health: FeedContextHealthPlan,
    val primaryActions: List<FeedContextActionItem>,
    val batchDismissActions: List<FeedContextActionItem>,
    val lifecycleActions: List<FeedContextActionItem>,
    val externalUrl: String,
)

internal data class FeedTextDraftReconciliation(
    val syncedValue: String,
    val draftValue: String,
    val submittedDraft: String?,
)

internal data class FeedTextEditorState(
    val trimmedDraft: String,
    val canSave: Boolean,
    val hasUnsavedChanges: Boolean,
)

internal fun FeedItem.showsInlineErrorRetryCard(): Boolean = isActive && !lastError.isNullOrBlank()

internal fun formatFeedContextSubtitle(feed: FeedItem): String =
    listOfNotNull(
            feed.feedType.wireValue.uppercase(),
            "PAUSED".takeIf { feed.isPaused },
            "FINISHED".takeIf { !feed.isPaused && feed.isFinishedPodcast },
            feed.displayDomain.takeIf { it.isNotBlank() },
        )
        .joinToString(" · ")

internal fun buildFeedContextSheetPlan(
    feed: FeedItem,
    batchDismissSummary: InboxBatchDismissSummary? = null,
    isViewingFeed: Boolean = false,
    isRefreshing: Boolean = false,
    isBackfilling: Boolean = false,
    hasMoreBackfill: Boolean = true,
    isBackfillEnabled: Boolean = !isBackfilling && hasMoreBackfill,
): FeedContextSheetPlan {
    val effectiveSummary =
        batchDismissSummary ?: InboxBatchDismissSummary(dismissibleCount = feed.unreadCount)
    val externalUrl = resolveFeedExternalUrl(feedUrl = feed.url, siteUrl = feed.siteUrl)
    val health = buildFeedContextHealthPlan(feed = feed, isRefreshing = isRefreshing)
    return FeedContextSheetPlan(
        health = health,
        primaryActions =
            buildFeedContextPrimaryActions(
                feed = feed,
                externalUrl = externalUrl,
                isViewingFeed = isViewingFeed,
                isRefreshing = isRefreshing,
                showsErrorRetryCard = health.showRetryButton,
                isBackfilling = isBackfilling,
                hasMoreBackfill = hasMoreBackfill,
                isBackfillEnabled = isBackfillEnabled,
            ),
        batchDismissActions = buildFeedContextBatchDismissActions(effectiveSummary),
        lifecycleActions = buildFeedContextLifecycleActions(feed),
        externalUrl = externalUrl,
    )
}

private fun buildFeedContextHealthPlan(
    feed: FeedItem,
    isRefreshing: Boolean,
): FeedContextHealthPlan {
    val errorText = feed.lastError?.trim()?.takeIf { it.isNotEmpty() }
    val showRetryButton = feed.showsInlineErrorRetryCard()
    return FeedContextHealthPlan(
        isVisible = errorText != null || !feed.lastPolled.isNullOrBlank(),
        errorText = errorText,
        showRetryButton = showRetryButton,
        retryLabel = if (isRefreshing) LABEL_REFRESHING_FEED else LABEL_RETRY_NOW,
        isRetryEnabled = showRetryButton && !isRefreshing,
        isRetryLoading = showRetryButton && isRefreshing,
    )
}

private fun buildFeedContextPrimaryActions(
    feed: FeedItem,
    externalUrl: String,
    isViewingFeed: Boolean,
    isRefreshing: Boolean,
    showsErrorRetryCard: Boolean,
    isBackfilling: Boolean,
    hasMoreBackfill: Boolean,
    isBackfillEnabled: Boolean,
): List<FeedContextActionItem> = buildList {
    if (!isViewingFeed) {
        add(buildViewFeedItemsActionItem(feed))
    }
    if (feed.isActive && !showsErrorRetryCard) {
        add(buildRefreshFeedActionItem(isRefreshing))
    }
    if (feed.feedType == FeedType.YOUTUBE) {
        add(
            buildYoutubeBackfillActionItem(
                isBackfilling = isBackfilling,
                hasMoreBackfill = hasMoreBackfill,
                isBackfillEnabled = isBackfillEnabled,
            )
        )
    }
    if (feed.feedType != FeedType.SAVED) {
        add(
            FeedContextActionItem(
                id = FeedContextActionId.MANAGE_LINKED_FEEDS,
                label = "Manage linked feeds…",
                testTag = "feed_manage_linked_feeds_btn",
            )
        )
        if (isHttpOrHttpsUrl(feed.url)) {
            add(
                FeedContextActionItem(
                    id = FeedContextActionId.SHARE_FEED_URL,
                    label = LABEL_SHARE_FEED_URL,
                    testTag = "feed_share_url_btn",
                )
            )
        }
        if (isHttpOrHttpsUrl(externalUrl)) {
            add(
                FeedContextActionItem(
                    id = FeedContextActionId.OPEN_EXTERNAL,
                    label = resolveFeedExternalLabel(externalUrl),
                    testTag = "feed_open_external_btn",
                )
            )
        }
    }
}

private fun buildViewFeedItemsActionItem(feed: FeedItem): FeedContextActionItem {
    val label =
        if (feed.unreadCount > 0) {
            "View Feed Items (${formatIntegerCount(feed.unreadCount)} new)"
        } else {
            "View Feed Items"
        }
    return FeedContextActionItem(
        id = FeedContextActionId.VIEW_FEED_ITEMS,
        label = label,
        testTag = "feed_view_items_btn",
    )
}

private fun buildRefreshFeedActionItem(isRefreshing: Boolean): FeedContextActionItem =
    FeedContextActionItem(
        id = FeedContextActionId.REFRESH_FEED,
        label = if (isRefreshing) LABEL_REFRESHING_FEED else LABEL_REFRESH_FEED_NOW,
        testTag = "feed_refresh_now_btn",
        tone = if (isRefreshing) FeedContextActionTone.MUTED else FeedContextActionTone.DEFAULT,
        isLoading = isRefreshing,
        enabled = !isRefreshing,
    )

private fun buildYoutubeBackfillActionItem(
    isBackfilling: Boolean,
    hasMoreBackfill: Boolean,
    isBackfillEnabled: Boolean,
): FeedContextActionItem {
    val effectiveEnabled = isBackfillEnabled && !isBackfilling && hasMoreBackfill
    val label =
        when {
            isBackfilling -> "Loading Older Videos…"
            !hasMoreBackfill -> "All Available Videos Loaded"
            else -> "Load Older Videos"
        }
    return FeedContextActionItem(
        id = FeedContextActionId.YOUTUBE_BACKFILL,
        label = label,
        testTag = "feed_load_older_videos_btn",
        tone = if (effectiveEnabled) FeedContextActionTone.DEFAULT else FeedContextActionTone.MUTED,
        isLoading = isBackfilling,
        enabled = effectiveEnabled,
    )
}

private fun buildFeedContextBatchDismissActions(
    summary: InboxBatchDismissSummary
): List<FeedContextActionItem> = buildList {
    if (summary.olderThan7DaysCount > 0) {
        add(
            FeedContextActionItem(
                id = FeedContextActionId.DISMISS_OLDER_7D,
                label =
                    "Dismiss Older Than 7 Days (${formatIntegerCount(summary.olderThan7DaysCount)})",
                testTag = "feed_archive_older_7d_btn",
            )
        )
    }
    if (summary.olderThan30DaysCount > 0) {
        add(
            FeedContextActionItem(
                id = FeedContextActionId.DISMISS_OLDER_30D,
                label =
                    "Dismiss Older Than 30 Days (${formatIntegerCount(summary.olderThan30DaysCount)})",
                testTag = "feed_archive_older_30d_btn",
            )
        )
    }
    if (summary.dismissibleCount > 0) {
        add(
            FeedContextActionItem(
                id = FeedContextActionId.DISMISS_ALL_NEW,
                label = "Dismiss All New in Feed (${formatIntegerCount(summary.dismissibleCount)})",
                testTag = "feed_archive_unread_btn",
            )
        )
    }
}

private fun buildFeedContextLifecycleActions(feed: FeedItem): List<FeedContextActionItem> =
    listOf(
        FeedContextActionItem(
            id = FeedContextActionId.TOGGLE_PAUSE,
            label = if (feed.isPaused) "Resume Feed" else "Pause Feed",
            testTag = "toggle_archive_feed_${feed.id}",
        ),
        FeedContextActionItem(
            id = FeedContextActionId.UNSUBSCRIBE,
            label = "Unsubscribe from Feed",
            testTag = "delete_feed_${feed.id}",
            tone = FeedContextActionTone.DESTRUCTIVE,
        ),
    )

internal fun reconcileFeedTextDraftOnPersistedChange(
    persistedValue: String,
    previousSyncedValue: String,
    currentDraft: String,
    submittedDraft: String?,
): FeedTextDraftReconciliation {
    if (persistedValue == previousSyncedValue) {
        return FeedTextDraftReconciliation(
            syncedValue = persistedValue,
            draftValue = currentDraft,
            submittedDraft = submittedDraft,
        )
    }
    val matchesPreviousPersisted = currentDraft.trim() == previousSyncedValue.trim()
    val matchesSubmitted = submittedDraft != null && currentDraft.trim() == submittedDraft.trim()
    val nextDraft =
        if (matchesPreviousPersisted || matchesSubmitted) {
            persistedValue
        } else {
            currentDraft
        }
    return FeedTextDraftReconciliation(
        syncedValue = persistedValue,
        draftValue = nextDraft,
        submittedDraft = null,
    )
}

internal fun applyFeedTextDraftSettlement(
    persistedValue: String,
    currentDraft: String,
    submittedDraft: String?,
    settlementKind: FeedDraftSettlementKind,
): FeedTextDraftReconciliation =
    when (settlementKind) {
        FeedDraftSettlementKind.FAILED -> {
            FeedTextDraftReconciliation(
                syncedValue = persistedValue,
                draftValue = currentDraft,
                submittedDraft = null,
            )
        }
        FeedDraftSettlementKind.UNCHANGED -> {
            val matchesSubmitted =
                submittedDraft != null && currentDraft.trim() == submittedDraft.trim()
            FeedTextDraftReconciliation(
                syncedValue = persistedValue,
                draftValue = if (matchesSubmitted) persistedValue else currentDraft,
                submittedDraft = null,
            )
        }
    }

internal fun evaluateFeedTextEditorState(
    draft: String,
    persisted: String,
): FeedTextEditorState {
    val trimmed = draft.trim()
    val persistedTrimmed = persisted.trim()
    val hasChanges = trimmed != persistedTrimmed
    return FeedTextEditorState(
        trimmedDraft = trimmed,
        canSave = trimmed.isNotBlank() && hasChanges,
        hasUnsavedChanges = hasChanges,
    )
}
