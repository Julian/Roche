@file:Suppress("MagicNumber")

package com.grayvines.roche.ui.feeds

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.model.FeedLinkOrigin
import com.grayvines.roche.model.FeedLinkSuggestionModel
import com.grayvines.roche.model.FeedLinkViewModel
import com.grayvines.roche.model.FeedLinksOverviewState
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.simulcastTypeLabel
import com.grayvines.roche.ui.components.FeedListAvatar
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.RocheActionPillVisual
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheFormModalBottomSheet
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.SettingToggleRow
import com.grayvines.roche.ui.components.SheetInlineFeedbackBanner
import com.grayvines.roche.ui.shell.FeedSheetFeedback
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FeedLinksBottomSheet(
    overview: FeedLinksOverviewState,
    preselectedFeedId: String?,
    isLoading: Boolean,
    isScanning: Boolean,
    errorMessage: String?,
    onLinkFeeds: (feedAId: String, feedBId: String, staticVideoFeedId: String?) -> Unit,
    onUpdateStaticVideo: (feedAId: String, feedBId: String, staticVideoFeedId: String?) -> Unit,
    onUnlinkFeeds: (feedAId: String, feedBId: String, isDismissingSuggestion: Boolean) -> Unit,
    onScanSimulcasts: () -> Unit,
    onDismiss: () -> Unit,
    onScanRebroadcasts: () -> Unit = {},
    isScanningRebroadcasts: Boolean = false,
    isBusy: Boolean = isScanning || isScanningRebroadcasts,
    onRetryLoad: () -> Unit = {},
    feedback: FeedSheetFeedback? = null,
    onDismissFeedback: () -> Unit = {},
) {
    RocheFormModalBottomSheet(
        hasUnsavedChanges = false,
        guardKey = preselectedFeedId ?: Unit,
        onDismiss = onDismiss,
    ) { _ ->
        val scrollState = rememberScrollState()
        Column(modifier = Modifier.fillMaxWidth().imePadding().testTag("feed_links_bottom_sheet")) {
            FeedLinksPinnedHeader(
                isScanning = isScanning,
                isScanningRebroadcasts = isScanningRebroadcasts,
                isBusy = isBusy,
                feedback = feedback,
                showBottomDivider = scrollState.canScrollBackward,
                onScanSimulcasts = onScanSimulcasts,
                onScanRebroadcasts = onScanRebroadcasts,
                onDismissFeedback = onDismissFeedback,
            )
            Column(
                modifier =
                    Modifier.fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(scrollState)
                        .padding(horizontal = 20.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                FeedLinksSheetBody(
                    overview = overview,
                    preselectedFeedId = preselectedFeedId,
                    isLoading = isLoading,
                    isBusy = isBusy,
                    errorMessage = errorMessage,
                    onLinkFeeds = onLinkFeeds,
                    onUpdateStaticVideo = onUpdateStaticVideo,
                    onUnlinkFeeds = onUnlinkFeeds,
                    onRetryLoad = onRetryLoad,
                )
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun FeedLinksPinnedHeader(
    isScanning: Boolean,
    isScanningRebroadcasts: Boolean,
    isBusy: Boolean,
    feedback: FeedSheetFeedback?,
    showBottomDivider: Boolean,
    onScanSimulcasts: () -> Unit,
    onScanRebroadcasts: () -> Unit,
    onDismissFeedback: () -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        FeedLinksSheetHeader(
            isScanning = isScanning,
            isScanningRebroadcasts = isScanningRebroadcasts,
            isBusy = isBusy,
            onScanSimulcasts = onScanSimulcasts,
            onScanRebroadcasts = onScanRebroadcasts,
        )
        if (feedback != null) {
            SheetInlineFeedbackBanner(
                feedback = feedback,
                onDismiss = onDismissFeedback,
                bannerTestTag = "feed_links_feedback_banner",
                textTestTag = "feed_links_feedback_text",
                dismissTestTag = "feed_links_feedback_dismiss_btn",
            )
        }
    }
    if (showBottomDivider) {
        HorizontalDivider(color = colors.border, thickness = 1.dp)
    }
}

@Composable
private fun FeedLinksSheetHeader(
    isScanning: Boolean,
    isScanningRebroadcasts: Boolean,
    isBusy: Boolean,
    onScanSimulcasts: () -> Unit,
    onScanRebroadcasts: () -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = "Linked Feeds",
            color = colors.textPrimary,
            fontFamily = currentHeadlineFontFamily(),
            fontSize = 18.sp,
            fontWeight = FontWeight.Normal,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            text =
                "Link podcast, YouTube, and blog feeds from the same creator to unify simulcast episodes.",
            color = colors.textMuted,
            fontSize = 12.5.sp,
        )
        FeedLinksScanActionRow(
            isScanning = isScanning,
            isScanningRebroadcasts = isScanningRebroadcasts,
            isBusy = isBusy,
            onScanSimulcasts = onScanSimulcasts,
            onScanRebroadcasts = onScanRebroadcasts,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FeedLinksScanActionRow(
    isScanning: Boolean,
    isScanningRebroadcasts: Boolean,
    isBusy: Boolean,
    onScanSimulcasts: () -> Unit,
    onScanRebroadcasts: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val simulcastLabel = if (isScanning) "Scanning…" else "Scan for simulcasts"
    val rebroadcastLabel = if (isScanningRebroadcasts) "Scanning…" else "Scan for rebroadcasts"
    val rebroadcastDesc =
        if (isScanningRebroadcasts) {
            "Scanning podcast feeds for rebroadcasts"
        } else {
            "Scan podcast feeds for rebroadcasts"
        }
    FlowRow(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        HeaderActionButton(
            label = simulcastLabel,
            contentDescription =
                if (isScanning) "Scanning for simulcasts" else "Scan for simulcasts",
            style = RocheButtonStyle.PRIMARY,
            enabled = !isBusy,
            onClick = onScanSimulcasts,
            modifier = Modifier.testTag("feed_links_scan_btn"),
        )
        HeaderActionButton(
            label = rebroadcastLabel,
            contentDescription = rebroadcastDesc,
            style = RocheButtonStyle.SECONDARY,
            enabled = !isBusy,
            onClick = onScanRebroadcasts,
            modifier = Modifier.testTag("feed_links_rebroadcast_scan_btn"),
        )
        if (isScanning || isScanningRebroadcasts) {
            CircularProgressIndicator(
                modifier = Modifier.size(16.dp).testTag("feed_links_scan_spinner"),
                strokeWidth = 2.dp,
                color = colors.accentBlue,
            )
        }
    }
}

@Composable
private fun FeedLinksSheetBody(
    overview: FeedLinksOverviewState,
    preselectedFeedId: String?,
    isLoading: Boolean,
    isBusy: Boolean,
    errorMessage: String?,
    onLinkFeeds: (feedAId: String, feedBId: String, staticVideoFeedId: String?) -> Unit,
    onUpdateStaticVideo: (feedAId: String, feedBId: String, staticVideoFeedId: String?) -> Unit,
    onUnlinkFeeds: (feedAId: String, feedBId: String, isDismissingSuggestion: Boolean) -> Unit,
    onRetryLoad: () -> Unit,
) {
    val colors = LocalRocheColors.current
    when {
        isLoading && overview.availableFeeds.isEmpty() && overview.links.isEmpty() ->
            Text(
                text = "Loading linked feeds…",
                color = colors.textMuted,
                fontSize = 13.sp,
                modifier = Modifier.padding(vertical = 8.dp).testTag("feed_links_loading"),
            )
        errorMessage != null ->
            FeedLinksErrorState(errorMessage = errorMessage, onRetryLoad = onRetryLoad)
        else ->
            FeedLinksLoadedSections(
                overview = overview,
                preselectedFeedId = preselectedFeedId,
                isBusy = isBusy,
                onLinkFeeds = onLinkFeeds,
                onUpdateStaticVideo = onUpdateStaticVideo,
                onUnlinkFeeds = onUnlinkFeeds,
            )
    }
}

@Composable
private fun FeedLinksErrorState(
    errorMessage: String,
    onRetryLoad: () -> Unit,
) {
    val colors = LocalRocheColors.current
    RocheSurfaceCard {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .clickable(
                        role = Role.Button,
                        onClickLabel = "Retry loading linked feeds",
                        onClick = onRetryLoad,
                    )
                    .padding(14.dp)
                    .testTag("feed_links_retry_btn"),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = errorMessage,
                color = colors.accentIndianRed,
                fontSize = 13.sp,
                modifier = Modifier.testTag("feed_links_error"),
            )
            RocheActionPillVisual(
                label = "↻ Retry",
                style = RocheButtonStyle.SECONDARY,
                clearSemantics = true,
            )
        }
    }
}

@Composable
private fun FeedLinksLoadedSections(
    overview: FeedLinksOverviewState,
    preselectedFeedId: String?,
    isBusy: Boolean,
    onLinkFeeds: (feedAId: String, feedBId: String, staticVideoFeedId: String?) -> Unit,
    onUpdateStaticVideo: (feedAId: String, feedBId: String, staticVideoFeedId: String?) -> Unit,
    onUnlinkFeeds: (feedAId: String, feedBId: String, isDismissingSuggestion: Boolean) -> Unit,
) {
    ActiveFeedLinksSection(
        links = overview.links,
        isBusy = isBusy,
        onUpdateStaticVideo = onUpdateStaticVideo,
        onUnlink = { a, b -> onUnlinkFeeds(a, b, false) },
    )
    if (overview.suggestions.isNotEmpty()) {
        SuggestedFeedLinksSection(
            suggestions = overview.suggestions,
            isBusy = isBusy,
            onAccept = { a, b -> onLinkFeeds(a, b, null) },
            onDismiss = { a, b -> onUnlinkFeeds(a, b, true) },
        )
    }
    ManualFeedLinkSection(
        overview = overview,
        preselectedFeedId = preselectedFeedId,
        isBusy = isBusy,
        onLinkFeeds = onLinkFeeds,
    )
}

@Composable
private fun ActiveFeedLinksSection(
    links: List<FeedLinkViewModel>,
    isBusy: Boolean,
    onUpdateStaticVideo: (feedAId: String, feedBId: String, staticVideoFeedId: String?) -> Unit,
    onUnlink: (feedAId: String, feedBId: String) -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FeedLinksSectionHeading(text = "LINKED FEEDS (${links.size})")
        if (links.isEmpty()) {
            Text(
                text = "No linked feeds yet. Accept a suggestion below or link two feeds manually.",
                color = colors.textMuted,
                fontSize = 12.5.sp,
                modifier = Modifier.testTag("feed_links_empty_state"),
            )
        } else {
            links.forEach { link ->
                ActiveFeedLinkCard(
                    link = link,
                    isBusy = isBusy,
                    onUpdateStaticVideo = onUpdateStaticVideo,
                    onUnlink = onUnlink,
                )
            }
        }
    }
}

@Composable
private fun ActiveFeedLinkCard(
    link: FeedLinkViewModel,
    isBusy: Boolean,
    onUpdateStaticVideo: (feedAId: String, feedBId: String, staticVideoFeedId: String?) -> Unit,
    onUnlink: (feedAId: String, feedBId: String) -> Unit,
) {
    val cleanA = remember(link.feedATitle) { stripInlineMathDelimiters(link.feedATitle) }
    val cleanB = remember(link.feedBTitle) { stripInlineMathDelimiters(link.feedBTitle) }
    val originLabel = if (link.origin == FeedLinkOrigin.AUTO) "Auto" else "Manual"
    RocheSurfaceCard(
        modifier = Modifier.fillMaxWidth().testTag("feed_link_card_${link.feedAId}_${link.feedBId}")
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FeedPairSummaryColumn(
                    feedATitle = cleanA,
                    feedAType = link.feedAType,
                    feedAThumbnailUrl = link.feedAThumbnailUrl,
                    feedAFaviconCandidates = link.feedAFaviconCandidates,
                    feedADomain = link.feedADomain,
                    feedBTitle = cleanB,
                    feedBType = link.feedBType,
                    feedBThumbnailUrl = link.feedBThumbnailUrl,
                    feedBFaviconCandidates = link.feedBFaviconCandidates,
                    feedBDomain = link.feedBDomain,
                    badgeLabel = originLabel,
                    highlightBadge = link.origin == FeedLinkOrigin.AUTO,
                    modifier = Modifier.weight(1f),
                )
                HeaderActionButton(
                    label = "Unlink",
                    contentDescription = "Unlink $cleanA and $cleanB",
                    style = RocheButtonStyle.SECONDARY,
                    enabled = !isBusy,
                    onClick = { onUnlink(link.feedAId, link.feedBId) },
                    modifier = Modifier.testTag("unlink_feed_link_${link.feedAId}_${link.feedBId}"),
                )
            }
            ActiveFeedLinkStaticVideoRow(
                link = link,
                cleanA = cleanA,
                cleanB = cleanB,
                isBusy = isBusy,
                onUpdateStaticVideo = onUpdateStaticVideo,
            )
        }
    }
}

@Composable
private fun ActiveFeedLinkStaticVideoRow(
    link: FeedLinkViewModel,
    cleanA: String,
    cleanB: String,
    isBusy: Boolean,
    onUpdateStaticVideo: (feedAId: String, feedBId: String, staticVideoFeedId: String?) -> Unit,
) {
    val youtubeFeedId = link.youtubeFeedId ?: return
    val colors = LocalRocheColors.current
    val youtubeTitle = if (youtubeFeedId == link.feedAId) cleanA else cleanB
    val counterpartTitle = if (youtubeFeedId == link.feedAId) cleanB else cleanA
    val accessibilityLabel = "Static video image for $youtubeTitle with $counterpartTitle"
    HorizontalDivider(color = colors.border, thickness = 1.dp)
    SettingToggleRow(
        title = "Static video image",
        subtitle = "Use a compact video strip for $youtubeTitle with $counterpartTitle",
        checked = link.isStaticVideoEnabled,
        enabled = !isBusy,
        onCheckedChange = { enabled ->
            onUpdateStaticVideo(link.feedAId, link.feedBId, if (enabled) youtubeFeedId else null)
        },
        modifier =
            Modifier.semantics { contentDescription = accessibilityLabel }
                .testTag("static_video_toggle_${link.feedAId}_${link.feedBId}"),
    )
}

@Composable
private fun SuggestedFeedLinksSection(
    suggestions: List<FeedLinkSuggestionModel>,
    isBusy: Boolean,
    onAccept: (feedAId: String, feedBId: String) -> Unit,
    onDismiss: (feedAId: String, feedBId: String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FeedLinksSectionHeading(text = "SUGGESTED LINKS (${suggestions.size})")
        suggestions.forEach { suggestion ->
            SuggestedFeedLinkCard(
                suggestion = suggestion,
                isBusy = isBusy,
                onAccept = onAccept,
                onDismiss = onDismiss,
            )
        }
    }
}

@Composable
private fun SuggestedFeedLinkCard(
    suggestion: FeedLinkSuggestionModel,
    isBusy: Boolean,
    onAccept: (feedAId: String, feedBId: String) -> Unit,
    onDismiss: (feedAId: String, feedBId: String) -> Unit,
) {
    val cleanA =
        remember(suggestion.feedATitle) { stripInlineMathDelimiters(suggestion.feedATitle) }
    val cleanB =
        remember(suggestion.feedBTitle) { stripInlineMathDelimiters(suggestion.feedBTitle) }
    RocheSurfaceCard(
        modifier =
            Modifier.fillMaxWidth()
                .testTag("feed_suggestion_card_${suggestion.feedAId}_${suggestion.feedBId}")
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FeedPairSummaryColumn(
                feedATitle = cleanA,
                feedAType = suggestion.feedAType,
                feedAThumbnailUrl = suggestion.feedAThumbnailUrl,
                feedAFaviconCandidates = suggestion.feedAFaviconCandidates,
                feedADomain = suggestion.feedADomain,
                feedBTitle = cleanB,
                feedBType = suggestion.feedBType,
                feedBThumbnailUrl = suggestion.feedBThumbnailUrl,
                feedBFaviconCandidates = suggestion.feedBFaviconCandidates,
                feedBDomain = suggestion.feedBDomain,
                badgeLabel = suggestion.reasonLabel,
                highlightBadge = suggestion.isAutoCandidate,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HeaderActionButton(
                    label = "Link",
                    contentDescription = "Link $cleanA and $cleanB",
                    style = RocheButtonStyle.PRIMARY,
                    enabled = !isBusy,
                    onClick = { onAccept(suggestion.feedAId, suggestion.feedBId) },
                    modifier =
                        Modifier.testTag(
                            "accept_feed_suggestion_${suggestion.feedAId}_${suggestion.feedBId}"
                        ),
                )
                HeaderActionButton(
                    label = "Dismiss",
                    contentDescription = "Dismiss suggestion for $cleanA and $cleanB",
                    style = RocheButtonStyle.SECONDARY,
                    enabled = !isBusy,
                    onClick = { onDismiss(suggestion.feedAId, suggestion.feedBId) },
                    modifier =
                        Modifier.testTag(
                            "dismiss_feed_suggestion_${suggestion.feedAId}_${suggestion.feedBId}"
                        ),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FeedPairSummaryColumn(
    feedATitle: String,
    feedAType: FeedType,
    feedAThumbnailUrl: String?,
    feedAFaviconCandidates: List<String>,
    feedADomain: String,
    feedBTitle: String,
    feedBType: FeedType,
    feedBThumbnailUrl: String?,
    feedBFaviconCandidates: List<String>,
    feedBDomain: String,
    badgeLabel: String,
    highlightBadge: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        FeedTitleWithTypeRow(
            title = feedATitle,
            displayTitle = feedATitle,
            feedType = feedAType,
            thumbnailUrl = feedAThumbnailUrl,
            faviconCandidates = feedAFaviconCandidates,
            domain = feedADomain,
        )
        FeedTitleWithTypeRow(
            title = feedBTitle,
            displayTitle = "↔ $feedBTitle",
            feedType = feedBType,
            thumbnailUrl = feedBThumbnailUrl,
            faviconCandidates = feedBFaviconCandidates,
            domain = feedBDomain,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FeedMetaPill(
                text = badgeLabel,
                textColor = if (highlightBadge) colors.accentBlue else colors.textMuted,
                bgColor =
                    if (highlightBadge) {
                        colors.accentBlue.copy(alpha = 0.12f)
                    } else {
                        colors.surfaceElevated
                    },
                borderColor =
                    if (highlightBadge) colors.accentBlue.copy(alpha = 0.35f) else colors.border,
            )
        }
    }
}

@Composable
private fun FeedTitleWithTypeRow(
    title: String,
    displayTitle: String,
    feedType: FeedType,
    thumbnailUrl: String?,
    faviconCandidates: List<String>,
    domain: String,
) {
    val colors = LocalRocheColors.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        FeedListAvatar(
            feedType = feedType,
            coverUrl = thumbnailUrl,
            faviconCandidates = faviconCandidates,
            domain = domain,
            title = title,
            coverSize = 22.dp,
            fallbackFaviconSize = 18.dp,
        )
        Text(
            text = displayTitle,
            color = colors.textPrimary,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        FeedMetaPill(
            text = feedType.simulcastTypeLabel(),
            textColor = colors.textSecondary,
            bgColor = colors.surfaceElevated,
            borderColor = colors.border,
        )
    }
}

@Composable
internal fun FeedLinksSectionHeading(text: String) {
    val colors = LocalRocheColors.current
    Text(
        text = text,
        color = colors.textMuted,
        fontFamily = FontFamily.Monospace,
        fontSize = 10.5.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.7.sp,
        modifier = Modifier.semantics { heading() },
    )
}

@Composable
private fun FeedMetaPill(
    text: String,
    textColor: Color,
    bgColor: Color,
    borderColor: Color,
) {
    val shape = RocheShapes.Small
    Text(
        text = text,
        color = textColor,
        fontFamily = FontFamily.Monospace,
        fontSize = 10.5.sp,
        maxLines = 1,
        modifier =
            Modifier.clip(shape)
                .background(bgColor)
                .border(1.dp, borderColor, shape)
                .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}
