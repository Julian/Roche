package com.grayvines.roche.ui.inbox

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.BATCH_DISMISS_OLDER_THAN_30_DAYS
import com.grayvines.roche.data.BATCH_DISMISS_OLDER_THAN_7_DAYS
import com.grayvines.roche.data.InboxBatchDismissSummary
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.VolumeBoost
import com.grayvines.roche.ui.components.DismissIcon
import com.grayvines.roche.ui.components.FeedListAvatar
import com.grayvines.roche.ui.components.RocheActionPillVisual
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheFormModalBottomSheet
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.components.RocheSheetActionCardGroup
import com.grayvines.roche.ui.components.RocheSheetActionSpec
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.SheetUnsavedGuardScope
import com.grayvines.roche.ui.components.formatRelativeTimeAgo
import com.grayvines.roche.ui.shell.FeedDraftSettlement
import com.grayvines.roche.ui.shell.FeedSheetFeedback
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FeedContextBottomSheet(
    feed: FeedItem,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    batchDismissSummary: InboxBatchDismissSummary? = null,
    availableTags: List<String> = emptyList(),
    defaultVolumeBoost: VolumeBoost = VolumeBoost.DEFAULT_FOR_PODCAST,
    isViewingFeed: Boolean = false,
    isRefreshing: Boolean = false,
    isBackfilling: Boolean = false,
    hasMoreBackfill: Boolean = true,
    isBackfillEnabled: Boolean = !isBackfilling && hasMoreBackfill,
    feedback: FeedSheetFeedback? = null,
    draftSettlement: FeedDraftSettlement? = null,
    onDismissFeedback: () -> Unit = { onAction(MainAction.ClearFeedContextFeedback) },
    onShareLink: (title: String, url: String) -> Unit = { _, _ -> },
) {
    RocheFormModalBottomSheet(
        hasUnsavedChanges = false,
        guardKey = feed.id,
        onDismiss = { onAction(MainAction.CloseFeedContextSheet) },
    ) { guard ->
        FeedContextSheetBody(
            feed = feed,
            batchDismissSummary = batchDismissSummary,
            guard = guard,
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
            onShareLink = onShareLink,
            availableTags = availableTags,
            defaultVolumeBoost = defaultVolumeBoost,
            isViewingFeed = isViewingFeed,
            isRefreshing = isRefreshing,
            isBackfilling = isBackfilling,
            hasMoreBackfill = hasMoreBackfill,
            isBackfillEnabled = isBackfillEnabled,
            feedback = feedback,
            draftSettlement = draftSettlement,
            onDismissFeedback = onDismissFeedback,
        )
    }
}

@Composable
private fun FeedContextSheetBody(
    feed: FeedItem,
    batchDismissSummary: InboxBatchDismissSummary?,
    guard: SheetUnsavedGuardScope,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onShareLink: (title: String, url: String) -> Unit,
    availableTags: List<String>,
    defaultVolumeBoost: VolumeBoost,
    isViewingFeed: Boolean,
    isRefreshing: Boolean,
    isBackfilling: Boolean,
    hasMoreBackfill: Boolean,
    isBackfillEnabled: Boolean,
    feedback: FeedSheetFeedback?,
    draftSettlement: FeedDraftSettlement?,
    onDismissFeedback: () -> Unit,
) {
    var confirmDeleteFeed by rememberSaveable(feed.id) { mutableStateOf(false) }
    var pendingDismissConfirm by
        rememberSaveable(feed.id, stateSaver = pendingBatchDismissConfirmSaver) {
            mutableStateOf(null)
        }
    val effectiveSummary =
        batchDismissSummary ?: InboxBatchDismissSummary(dismissibleCount = feed.unreadCount)
    val plan =
        rememberFeedContextSheetPlan(
            feed = feed,
            effectiveSummary = effectiveSummary,
            isViewingFeed = isViewingFeed,
            isRefreshing = isRefreshing,
            isBackfilling = isBackfilling,
            hasMoreBackfill = hasMoreBackfill,
            isBackfillEnabled = isBackfillEnabled,
        )
    val dispatcher =
        rememberGuardedSheetDispatcher(
            guard = guard,
            closeAction = MainAction.CloseFeedContextSheet,
            closesSheet = ::closesFeedContextSheet,
            onAction = onAction,
        )
    FeedContextSheetLayout(
        feed = feed,
        plan = plan,
        feedback = feedback,
        draftSettlement = draftSettlement,
        availableTags = availableTags,
        defaultVolumeBoost = defaultVolumeBoost,
        dispatcher = dispatcher,
        onAction = onAction,
        onDismissFeedback = onDismissFeedback,
        onShareLink = onShareLink,
        onOpenExternalUrl = onOpenExternalUrl,
        onRequestBatchDismiss = { days ->
            pendingDismissConfirm = effectiveSummary.toPendingConfirm(days)
        },
        onRequestUnsubscribe = { confirmDeleteFeed = true },
    )
    FeedContextConfirmDialogs(
        feed = feed,
        pendingDismissConfirm = pendingDismissConfirm,
        confirmDeleteFeed = confirmDeleteFeed,
        onDismissArchiveUnread = { pendingDismissConfirm = null },
        onDismissDeleteFeed = { confirmDeleteFeed = false },
        onAction = dispatcher::dispatch,
    )
}

@Composable
private fun rememberFeedContextSheetPlan(
    feed: FeedItem,
    effectiveSummary: InboxBatchDismissSummary,
    isViewingFeed: Boolean,
    isRefreshing: Boolean,
    isBackfilling: Boolean,
    hasMoreBackfill: Boolean,
    isBackfillEnabled: Boolean,
): FeedContextSheetPlan =
    remember(
        feed,
        effectiveSummary,
        isViewingFeed,
        isRefreshing,
        isBackfilling,
        hasMoreBackfill,
        isBackfillEnabled,
    ) {
        buildFeedContextSheetPlan(
            feed = feed,
            batchDismissSummary = effectiveSummary,
            isViewingFeed = isViewingFeed,
            isRefreshing = isRefreshing,
            isBackfilling = isBackfilling,
            hasMoreBackfill = hasMoreBackfill,
            isBackfillEnabled = isBackfillEnabled,
        )
    }

@Composable
private fun FeedContextSheetLayout(
    feed: FeedItem,
    plan: FeedContextSheetPlan,
    feedback: FeedSheetFeedback?,
    draftSettlement: FeedDraftSettlement?,
    availableTags: List<String>,
    defaultVolumeBoost: VolumeBoost,
    dispatcher: GuardedSheetDispatcher,
    onAction: (MainAction) -> Unit,
    onDismissFeedback: () -> Unit,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onRequestBatchDismiss: (Int?) -> Unit,
    onRequestUnsubscribe: () -> Unit,
) {
    val scrollState = rememberScrollState()
    Column(modifier = Modifier.fillMaxWidth().imePadding().testTag("feed_context_bottom_sheet")) {
        FeedContextPinnedHeader(
            feed = feed,
            feedback = feedback,
            showBottomDivider = scrollState.canScrollBackward,
            onDismissFeedback = onDismissFeedback,
        )
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(scrollState)
                    .padding(horizontal = 20.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            FeedHealthDetailsCard(
                feed = feed,
                health = plan.health,
                onRetryRefresh = { dispatcher.dismissAndDispatch(MainAction.RefreshFeed(feed.id)) },
            )
            FeedContextPrimaryActionsCard(
                feed = feed,
                plan = plan,
                dispatcher = dispatcher,
                onShareLink = onShareLink,
                onOpenExternalUrl = onOpenExternalUrl,
            )
            FeedContextSettingsBlock(
                feed = feed,
                availableTags = availableTags,
                defaultVolumeBoost = defaultVolumeBoost,
                draftSettlement = draftSettlement,
                onAction = onAction,
            )
            FeedContextCleanupAndLifecycleBlock(
                feed = feed,
                plan = plan,
                onAction = dispatcher::dispatch,
                onRequestBatchDismiss = onRequestBatchDismiss,
                onRequestUnsubscribe = onRequestUnsubscribe,
            )
            Spacer(modifier = Modifier.height(14.dp))
        }
    }
}

@Composable
private fun FeedContextPinnedHeader(
    feed: FeedItem,
    feedback: FeedSheetFeedback?,
    showBottomDivider: Boolean,
    onDismissFeedback: () -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        FeedContextHeaderRow(feed = feed)
        if (feedback != null) {
            key(feedback.sequence) {
                FeedContextFeedbackBanner(feedback = feedback, onDismiss = onDismissFeedback)
            }
        }
    }
    if (showBottomDivider) {
        HorizontalDivider(color = colors.border, thickness = 1.dp)
    }
}

@Composable
internal fun FeedContextHeaderRow(feed: FeedItem) {
    val colors = LocalRocheColors.current
    val cleanFeedTitle = remember(feed.title) { stripInlineMathDelimiters(feed.title) }
    val subtitle =
        remember(feed.feedType, feed.isPaused, feed.displayDomain) {
            formatFeedContextSubtitle(feed)
        }
    val affinitySummary =
        remember(feed.consumedCount, feed.unreadCount, feed.entryCount) {
            feed.computeAffinity().summary
        }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        FeedListAvatar(
            feed = feed,
            coverSize = 40.dp,
            fallbackFaviconSize = 28.dp,
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = cleanFeedTitle,
                color = colors.textPrimary,
                fontFamily = currentHeadlineFontFamily(),
                fontSize = 17.5.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = subtitle,
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (affinitySummary != null) {
                Text(
                    text = affinitySummary,
                    color = colors.textMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.5.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("feed_context_affinity_stat"),
                )
            }
        }
    }
}

@Composable
internal fun FeedContextFeedbackBanner(
    feedback: FeedSheetFeedback,
    onDismiss: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val accent = if (feedback.isError) colors.accentIndianRed else colors.accentVerdigris
    val textColor = if (feedback.isError) colors.accentIndianRed else colors.textPrimary
    val shape = RocheShapes.Control
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .clip(shape)
                .background(colors.surfaceElevated)
                .border(1.dp, accent.copy(alpha = 0.5f), shape)
                .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp)
                .testTag("feed_context_feedback_banner"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = feedback.message,
            color = textColor,
            fontSize = 12.5.sp,
            lineHeight = 17.sp,
            maxLines = 4,
            overflow = TextOverflow.Ellipsis,
            modifier =
                Modifier.weight(1f)
                    .padding(vertical = 4.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite }
                    .testTag("feed_context_feedback_text"),
        )
        RocheIconActionButton(
            contentDescription = "Dismiss message",
            outlined = false,
            onClick = onDismiss,
            modifier = Modifier.testTag("feed_context_feedback_dismiss_btn"),
        ) {
            DismissIcon(tint = accent, size = 16.dp)
        }
    }
}

@Composable
private fun FeedContextPrimaryActionsCard(
    feed: FeedItem,
    plan: FeedContextSheetPlan,
    dispatcher: GuardedSheetDispatcher,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    val specs =
        plan.primaryActions.map { item ->
            item.toSheetActionSpec(colors) {
                dispatchFeedPrimaryAction(
                    id = item.id,
                    feed = feed,
                    externalUrl = plan.externalUrl,
                    dispatcher = dispatcher,
                    onShareLink = onShareLink,
                    onOpenExternalUrl = onOpenExternalUrl,
                )
            }
        }
    RocheSheetActionCardGroup(specs)
}

private fun dispatchFeedPrimaryAction(
    id: FeedContextActionId,
    feed: FeedItem,
    externalUrl: String,
    dispatcher: GuardedSheetDispatcher,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    when (id) {
        FeedContextActionId.VIEW_FEED_ITEMS -> dispatcher.dispatch(MainAction.FilterByFeed(feed.id))
        FeedContextActionId.REFRESH_FEED ->
            dispatcher.dismissAndDispatch(MainAction.RefreshFeed(feed.id))
        FeedContextActionId.YOUTUBE_BACKFILL ->
            dispatcher.dismissAndDispatch(MainAction.BackfillYoutubeFeed(feed.id))
        FeedContextActionId.MANAGE_LINKED_FEEDS ->
            dispatcher.dispatch(MainAction.OpenFeedLinksSheet(preselectedFeedId = feed.id))
        FeedContextActionId.SHARE_FEED_URL ->
            dispatcher.dismissAndRun {
                onShareLink(stripInlineMathDelimiters(feed.title), feed.url.trim())
            }
        FeedContextActionId.OPEN_EXTERNAL ->
            dispatcher.dismissAndRun { onOpenExternalUrl(externalUrl.trim()) }
        FeedContextActionId.DISMISS_OLDER_7D,
        FeedContextActionId.DISMISS_OLDER_30D,
        FeedContextActionId.DISMISS_ALL_NEW,
        FeedContextActionId.TOGGLE_PAUSE,
        FeedContextActionId.UNSUBSCRIBE -> Unit
    }
}

@Composable
private fun FeedContextCleanupAndLifecycleBlock(
    feed: FeedItem,
    plan: FeedContextSheetPlan,
    onAction: (MainAction) -> Unit,
    onRequestBatchDismiss: (Int?) -> Unit,
    onRequestUnsubscribe: () -> Unit,
) {
    val colors = LocalRocheColors.current
    HorizontalDivider(color = colors.border, thickness = 1.dp)
    FeedContextSectionHeader(title = "CLEANUP & LIFECYCLE")
    if (plan.batchDismissActions.isNotEmpty()) {
        RocheSheetActionCardGroup(
            plan.batchDismissActions.map { item ->
                item.toSheetActionSpec(colors) {
                    val days =
                        when (item.id) {
                            FeedContextActionId.DISMISS_OLDER_7D -> BATCH_DISMISS_OLDER_THAN_7_DAYS
                            FeedContextActionId.DISMISS_OLDER_30D ->
                                BATCH_DISMISS_OLDER_THAN_30_DAYS
                            else -> null
                        }
                    onRequestBatchDismiss(days)
                }
            }
        )
    }
    RocheSheetActionCardGroup(
        plan.lifecycleActions.map { item ->
            item.toSheetActionSpec(colors) {
                when (item.id) {
                    FeedContextActionId.TOGGLE_PAUSE ->
                        onAction(MainAction.ToggleFeedArchive(feed.id))
                    FeedContextActionId.UNSUBSCRIBE -> onRequestUnsubscribe()
                    else -> Unit
                }
            }
        }
    )
}

private fun FeedContextActionItem.toSheetActionSpec(
    colors: RocheColors,
    onClick: () -> Unit,
): RocheSheetActionSpec {
    val resolvedColor: Color? =
        when (tone) {
            FeedContextActionTone.DEFAULT -> null
            FeedContextActionTone.MUTED -> colors.textSecondary
            FeedContextActionTone.DESTRUCTIVE -> colors.accentIndianRed
        }
    val mod = if (testTag != null) Modifier.testTag(testTag) else Modifier
    return RocheSheetActionSpec(
        label = label,
        onClick = {
            if (enabled && !isLoading) {
                onClick()
            }
        },
        textColor = resolvedColor,
        isLoading = isLoading,
        enabled = enabled,
        modifier = mod,
    )
}

@Composable
private fun FeedContextConfirmDialogs(
    feed: FeedItem,
    pendingDismissConfirm: PendingBatchDismissConfirm?,
    confirmDeleteFeed: Boolean,
    onDismissArchiveUnread: () -> Unit,
    onDismissDeleteFeed: () -> Unit,
    onAction: (MainAction) -> Unit,
) {
    val cleanFeedTitle = remember(feed.title) { stripInlineMathDelimiters(feed.title) }
    pendingDismissConfirm?.let { confirm ->
        val copy = buildBatchDismissDialogCopy(confirm, cleanFeedTitle)
        BulkDismissConfirmDialog(
            count = confirm.count,
            protectedCount = confirm.protectedCount,
            title = copy.title,
            message = copy.message,
            confirmLabel = copy.confirmLabel,
            confirmTestTag = "confirm_archive_feed_unread_${feed.id}",
            onDismiss = onDismissArchiveUnread,
            onConfirm = {
                onDismissArchiveUnread()
                onAction(
                    MainAction.ArchiveFeedUnread(
                        feedId = feed.id,
                        olderThanDays = confirm.olderThanDays,
                        cutoffIso = confirm.cutoffIso,
                        expectedMaxCount = confirm.count,
                    )
                )
            },
        )
    }
    if (confirmDeleteFeed) {
        DestructiveConfirmDialog(
            title = "Unsubscribe from feed?",
            message =
                "Unsubscribe from \"$cleanFeedTitle\" and remove its entries from your Inbox?",
            confirmLabel = "Unsubscribe",
            confirmTestTag = "confirm_delete_feed_${feed.id}",
            onDismiss = onDismissDeleteFeed,
            onConfirm = {
                onDismissDeleteFeed()
                onAction(MainAction.DeleteFeed(feed.id))
            },
        )
    }
}

private fun closesFeedContextSheet(action: MainAction): Boolean =
    action is MainAction.FilterByFeed ||
        action is MainAction.OpenFeedLinksSheet ||
        action is MainAction.ToggleFeedArchive ||
        action is MainAction.ArchiveFeedUnread ||
        action is MainAction.CloseFeedContextSheet

@Composable
private fun FeedHealthDetailsCard(
    feed: FeedItem,
    health: FeedContextHealthPlan,
    onRetryRefresh: () -> Unit,
) {
    if (!health.isVisible) return
    val lastPolledLabel = remember(feed.lastPolled) { formatFeedPolledLabel(feed.lastPolled) }
    val clickMod =
        if (health.showRetryButton) {
            Modifier.heightIn(min = 48.dp)
                .clickable(
                    enabled = health.isRetryEnabled,
                    role = Role.Button,
                    onClickLabel = "Retry refresh",
                    onClick = onRetryRefresh,
                )
                .semantics {
                    if (!health.isRetryEnabled) {
                        disabled()
                    }
                    if (health.isRetryLoading) {
                        stateDescription = "Refreshing"
                    }
                }
                .testTag("feed_retry_now_btn")
        } else {
            Modifier
        }

    RocheSurfaceCard(modifier = Modifier.testTag("feed_health_card_${feed.id}")) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .then(clickMod)
                    .padding(horizontal = 14.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FeedHealthHeaderRow(
                lastPolledLabel = lastPolledLabel,
                consecutiveFailures = feed.consecutiveFailures,
            )
            if (health.errorText != null) {
                FeedHealthErrorBlock(errorText = health.errorText, health = health)
            }
        }
    }
}

@Composable
private fun FeedHealthHeaderRow(
    lastPolledLabel: String,
    consecutiveFailures: Int,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "Last polled: $lastPolledLabel",
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
        )
        if (consecutiveFailures > 0) {
            val failWord = if (consecutiveFailures == 1) "failure" else "failures"
            Text(
                text = "$consecutiveFailures $failWord",
                color = colors.accentIndianRed,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
        }
    }
}

@Composable
private fun FeedHealthErrorBlock(
    errorText: String,
    health: FeedContextHealthPlan,
) {
    val colors = LocalRocheColors.current
    Text(
        text = errorText,
        color = colors.accentIndianRed,
        fontSize = 12.sp,
        lineHeight = 17.sp,
        modifier = Modifier.testTag("feed_full_error_text"),
    )
    if (health.showRetryButton) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (health.isRetryLoading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = colors.accentBlue,
                )
            }
            RocheActionPillVisual(
                label = health.retryLabel,
                style = RocheButtonStyle.PRIMARY,
                enabled = health.isRetryEnabled,
                clearSemantics = true,
            )
        }
    }
}

private fun formatFeedPolledLabel(lastPolledIso: String?): String =
    formatRelativeTimeAgo(isoTimestamp = lastPolledIso, fallback = "Never")
