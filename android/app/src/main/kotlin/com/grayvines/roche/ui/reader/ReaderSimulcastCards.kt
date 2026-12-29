@file:Suppress("MagicNumber")

package com.grayvines.roche.ui.reader

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.extractCleanDomain
import com.grayvines.roche.core.extractYoutubeVideoId
import com.grayvines.roche.core.isNonThumbnailUrl
import com.grayvines.roche.core.parseDurationToSecondsLong
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ReaderLinkedSource
import com.grayvines.roche.model.ReaderSimulcastBundle
import com.grayvines.roche.playback.smarttube.SmartTubeVideoRequest
import com.grayvines.roche.playback.smarttube.shouldCastVideoToSmartTube
import com.grayvines.roche.ui.components.DeArrowUiResult
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.LocalSmartTubeConnected
import com.grayvines.roche.ui.components.RocheActionPillVisual
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheHairlineDivider
import com.grayvines.roche.ui.components.RocheModalBottomSheet
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.SiteFaviconBadge
import com.grayvines.roche.ui.components.rememberDeArrowUi
import com.grayvines.roche.ui.components.rememberEntryThumbnailState
import com.grayvines.roche.ui.components.resolveVideoOpenCallback
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReaderLinkedSourcesStrip(
    bundle: ReaderSimulcastBundle,
    onOpenLinkedSheet: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
        modifier = modifier.fillMaxWidth().testTag("reader_linked_sources_strip"),
    ) {
        bundle.linkedSources.forEach { source ->
            LinkedSourceBadgePill(
                source = source,
                groupProgress = bundle.groupProgress,
                onOpenExternalUrl = onOpenExternalUrl,
            )
        }
        val manageShape = RocheShapes.Small
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.minimumInteractiveComponentSize()
                    .clip(manageShape)
                    .clickable(onClick = onOpenLinkedSheet)
                    .semantics { role = Role.Button }
                    .testTag("reader_linked_sources_btn"),
        ) {
            Text(
                text = "Linked (${bundle.linkedSources.size}) · Split",
                color = colors.accentBlue,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                modifier =
                    Modifier.clip(manageShape)
                        .background(colors.accentBlue.copy(alpha = 0.12f))
                        .border(1.dp, colors.accentBlue.copy(alpha = 0.35f), manageShape)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
    }
}

internal fun openLinkedSourceUrl(
    source: ReaderLinkedSource,
    groupProgress: Double? = null,
    onOpenVideo: (SmartTubeVideoRequest) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onBeforeOpen: (() -> Unit)? = null,
) {
    onBeforeOpen?.invoke()
    if (source.entryKind != EntryKind.CHANNEL && extractYoutubeVideoId(source.url) != null) {
        onOpenVideo(
            SmartTubeVideoRequest(
                entryId = source.entryId,
                url = source.url,
                title = source.title,
                channel = source.feedTitle.takeIf { it.isNotBlank() },
                readProgress = groupProgress ?: 0.0,
                durationSeconds = parseDurationToSecondsLong(source.duration),
            )
        )
    } else {
        onOpenExternalUrl(source.url)
    }
}

private fun formatLinkedSourcePillLabel(cleanFeed: String, kindLabel: String): String =
    if (cleanFeed.isNotBlank()) "$cleanFeed · $kindLabel" else kindLabel

private fun formatLinkedSourcePillText(
    label: String,
    hasUrl: Boolean,
    willCastToTv: Boolean,
): String =
    when {
        !hasUrl -> label
        willCastToTv -> "$label · TV"
        else -> "$label ↗"
    }

@Composable
private fun LinkedSourceBadgePill(
    source: ReaderLinkedSource,
    groupProgress: Double?,
    onOpenExternalUrl: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    val isSmartTubeConnected = LocalSmartTubeConnected.current
    val onOpenVideo = resolveVideoOpenCallback(onOpenExternalUrl)
    val willCastToTv =
        shouldCastVideoToSmartTube(isSmartTubeConnected, source.url, source.entryKind)
    val shape = RocheShapes.Small
    val cleanFeed = remember(source.feedTitle) { stripInlineMathDelimiters(source.feedTitle) }
    val label = formatLinkedSourcePillLabel(cleanFeed, linkedSourceKindLabel(source))
    val hasUrl = source.url.isNotBlank()
    val clickMod =
        if (hasUrl) {
            Modifier.minimumInteractiveComponentSize()
                .clip(shape)
                .clickable {
                    openLinkedSourceUrl(
                        source = source,
                        groupProgress = groupProgress,
                        onOpenVideo = onOpenVideo,
                        onOpenExternalUrl = onOpenExternalUrl,
                    )
                }
                .semantics {
                    role = Role.Button
                    contentDescription = if (willCastToTv) "Cast $label to TV" else "Open $label"
                }
        } else {
            Modifier
        }
    Box(contentAlignment = Alignment.Center, modifier = clickMod) {
        Text(
            text = formatLinkedSourcePillText(label, hasUrl, willCastToTv),
            color =
                when {
                    willCastToTv -> colors.accentBlue
                    source.isCurrent -> colors.textPrimary
                    else -> colors.textSecondary
                },
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier =
                Modifier.clip(shape)
                    .background(colors.surfaceElevated)
                    .border(1.dp, colors.border, shape)
                    .padding(horizontal = 7.dp, vertical = 4.dp),
        )
    }
}

@Composable
internal fun ReaderStaticVideoStrip(
    videoEntry: InboxEntry,
    isSmartTubeConnected: Boolean,
    onWatchExternal: (String) -> Unit,
    modifier: Modifier = Modifier,
    onQueueOnSmartTube: (() -> Unit)? = null,
) {
    val externalUrl = videoEntry.url.takeIf { it.isNotBlank() }
    val canCastYoutube =
        externalUrl != null &&
            shouldCastVideoToSmartTube(isSmartTubeConnected, externalUrl, videoEntry.entryKind)
    val subtitle = rememberStaticVideoSubtitle(videoEntry)
    val deArrow = rememberDeArrowUi(videoEntry.url, videoEntry.title, null)
    val cleanTitle =
        remember(deArrow.displayTitle) { stripInlineMathDelimiters(deArrow.displayTitle) }
    val showQueueBtn = canCastYoutube && onQueueOnSmartTube != null
    RocheSurfaceCard(modifier = modifier.fillMaxWidth().testTag("reader_static_video_strip")) {
        Column(modifier = Modifier.fillMaxWidth()) {
            ReaderStaticVideoOpenRow(
                cleanTitle = cleanTitle,
                subtitle = subtitle,
                externalUrl = externalUrl,
                canCastYoutube = canCastYoutube,
                onWatchExternal = onWatchExternal,
                modifier = Modifier.fillMaxWidth(),
            )
            if (showQueueBtn) {
                RocheHairlineDivider()
                ReaderStaticVideoQueueRow(
                    cleanTitle = cleanTitle,
                    onQueueOnSmartTube = onQueueOnSmartTube,
                )
            }
        }
    }
}

@Composable
private fun ReaderStaticVideoQueueRow(
    cleanTitle: String,
    onQueueOnSmartTube: () -> Unit,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(
                    role = Role.Button,
                    onClickLabel = "Queue $cleanTitle on TV",
                    onClick = onQueueOnSmartTube,
                )
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .testTag("reader_static_video_queue_btn"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = "Play next on TV",
            color = colors.textSecondary,
            fontSize = 12.5.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        RocheActionPillVisual(
            label = "Queue on TV",
            style = RocheButtonStyle.SECONDARY,
            horizontalPadding = 10.dp,
            clearSemantics = true,
        )
    }
}

@Composable
private fun ReaderStaticVideoOpenRow(
    cleanTitle: String,
    subtitle: String,
    externalUrl: String?,
    canCastYoutube: Boolean,
    onWatchExternal: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val actionDesc = if (canCastYoutube) "Cast $cleanTitle to TV" else "Watch $cleanTitle"
    val clickMod =
        if (externalUrl != null) {
            Modifier.heightIn(min = 52.dp)
                .clickable(role = Role.Button, onClickLabel = actionDesc) {
                    onWatchExternal(externalUrl)
                }
                .testTag("reader_static_video_watch_btn")
        } else {
            Modifier
        }
    Row(
        modifier = modifier.then(clickMod).padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        ReaderStaticVideoLabelColumn(subtitle = subtitle, modifier = Modifier.weight(1f))
        if (externalUrl != null) {
            RocheActionPillVisual(
                label = if (canCastYoutube) "Cast to TV" else "Watch ↗",
                style =
                    if (canCastYoutube) RocheButtonStyle.PRIMARY else RocheButtonStyle.SECONDARY,
                horizontalPadding = 10.dp,
                clearSemantics = true,
            )
        }
    }
}

@Composable
private fun rememberStaticVideoSubtitle(videoEntry: InboxEntry): String =
    remember(videoEntry.feedTitle, videoEntry.duration) {
        listOfNotNull(
                videoEntry.feedTitle.takeIf { it.isNotBlank() }?.let(::stripInlineMathDelimiters),
                videoEntry.duration?.takeIf { it.isNotBlank() },
            )
            .joinToString(" · ")
    }

@Composable
private fun ReaderStaticVideoLabelColumn(
    subtitle: String,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = "YouTube upload · static image",
            color = colors.textPrimary,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (subtitle.isNotBlank()) {
            Text(
                text = subtitle,
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReaderLinkedSourcesBottomSheet(
    currentEntryId: String,
    bundle: ReaderSimulcastBundle,
    onDismiss: () -> Unit,
    onUnlinkPair: (String, String) -> Unit,
    onSplitGroup: () -> Unit,
    onOpenLinkCounterpart: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    RocheModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 10.dp)
                    .testTag("reader_linked_sources_sheet"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Linked Sources (${bundle.linkedSources.size})",
                color = colors.textPrimary,
                fontFamily = currentHeadlineFontFamily(),
                fontSize = 18.sp,
                fontWeight = FontWeight.Normal,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = "Non-destructive cross-feed group. Splitting restores each feed's entry.",
                color = colors.textMuted,
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
            )
            bundle.linkedSources.forEach { source ->
                LinkedSourceSheetRow(
                    source = source,
                    groupProgress = bundle.groupProgress,
                    onDismiss = onDismiss,
                    onOpenExternalUrl = onOpenExternalUrl,
                    onUnlink =
                        if (!source.isCurrent) {
                            { onUnlinkPair(currentEntryId, source.entryId) }
                        } else {
                            null
                        },
                )
            }
            HorizontalDivider(color = colors.border, thickness = 1.dp)
            LinkedSourcesSheetFooterActions(
                onOpenLinkCounterpart = {
                    onDismiss()
                    onOpenLinkCounterpart()
                },
                onSplitGroup = {
                    onDismiss()
                    onSplitGroup()
                },
            )
            Spacer(modifier = Modifier.height(14.dp))
        }
    }
}

@Composable
private fun LinkedSourceSheetRow(
    source: ReaderLinkedSource,
    groupProgress: Double?,
    onDismiss: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onUnlink: (() -> Unit)?,
) {
    val baseThumb =
        resolveSimulcastBaseThumbnail(
            thumbnailUrl = source.thumbnailUrl,
            feedThumbnailUrl = source.feedThumbnailUrl,
            entryKind = source.entryKind,
            feedType = source.feedType,
        )
    val deArrow = rememberDeArrowUi(source.url, source.title, baseThumb)
    val cleanTitle =
        remember(deArrow.displayTitle) { stripInlineMathDelimiters(deArrow.displayTitle) }
    val cleanFeed = remember(source.feedTitle) { stripInlineMathDelimiters(source.feedTitle) }
    val meta =
        remember(source, cleanFeed) {
            listOfNotNull(
                    cleanFeed.takeIf { it.isNotBlank() },
                    linkedSourceKindLabel(source),
                    source.duration?.takeIf { it.isNotBlank() },
                )
                .joinToString(" · ")
        }
    RocheSurfaceCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LinkedSourceOpenRow(
                source = source,
                groupProgress = groupProgress,
                deArrow = deArrow,
                cleanTitle = cleanTitle,
                cleanFeed = cleanFeed,
                meta = meta,
                endPadding = if (onUnlink != null) 10.dp else 12.dp,
                onDismiss = onDismiss,
                onOpenExternalUrl = onOpenExternalUrl,
                modifier = Modifier.weight(1f),
            )
            if (onUnlink != null) {
                HeaderActionButton(
                    label = "Unlink",
                    contentDescription = "Unlink $cleanTitle",
                    style = RocheButtonStyle.SECONDARY,
                    onClick = onUnlink,
                    modifier =
                        Modifier.padding(end = 8.dp).testTag("unlink_source_btn_${source.entryId}"),
                )
            }
        }
    }
}

private fun linkedSourceOpenClickLabel(cleanTitle: String, willCastToTv: Boolean): String =
    if (willCastToTv) "Cast $cleanTitle to TV" else "Open $cleanTitle"

@Composable
private fun LinkedSourceRowTrailingCue(willCastToTv: Boolean) {
    val colors = LocalRocheColors.current
    Text(
        text = if (willCastToTv) "Cast" else "↗",
        color = colors.accentBlue,
        fontSize = if (willCastToTv) 12.sp else 14.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier.clearAndSetSemantics {},
    )
}

@Composable
private fun LinkedSourceOpenRow(
    source: ReaderLinkedSource,
    groupProgress: Double?,
    deArrow: DeArrowUiResult,
    cleanTitle: String,
    cleanFeed: String,
    meta: String,
    endPadding: Dp,
    onDismiss: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isSmartTubeConnected = LocalSmartTubeConnected.current
    val onOpenVideo = resolveVideoOpenCallback(onOpenExternalUrl)
    val canOpen = source.url.isNotBlank()
    val willCastToTv =
        canOpen && shouldCastVideoToSmartTube(isSmartTubeConnected, source.url, source.entryKind)
    val clickMod =
        if (canOpen) {
            Modifier.heightIn(min = 56.dp)
                .clickable(
                    role = Role.Button,
                    onClickLabel = linkedSourceOpenClickLabel(cleanTitle, willCastToTv),
                ) {
                    openLinkedSourceUrl(
                        source = source,
                        groupProgress = groupProgress,
                        onOpenVideo = onOpenVideo,
                        onOpenExternalUrl = onOpenExternalUrl,
                        onBeforeOpen = onDismiss,
                    )
                }
                .testTag("linked_source_row_${source.entryId}")
        } else {
            Modifier
        }
    Row(
        modifier =
            modifier
                .then(clickMod)
                .padding(start = 12.dp, top = 10.dp, bottom = 10.dp, end = endPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SimulcastRowLeadingThumbnail(
            deArrow = deArrow,
            entryKind = source.entryKind,
            feedType = source.feedType,
            faviconCandidates = source.faviconCandidates,
            url = source.url,
            feedTitle = cleanFeed.ifBlank { cleanTitle },
            offlineItemId = source.entryId,
        )
        SimulcastRowTextColumn(
            cleanTitle = cleanTitle,
            meta = meta,
            modifier = Modifier.weight(1f),
        )
        if (canOpen) {
            LinkedSourceRowTrailingCue(willCastToTv = willCastToTv)
        }
    }
}

internal fun resolveSimulcastBaseThumbnail(
    thumbnailUrl: String?,
    feedThumbnailUrl: String?,
    entryKind: EntryKind,
    feedType: FeedType?,
): String? {
    val direct = thumbnailUrl?.trim()?.takeIf { it.isNotEmpty() && !isNonThumbnailUrl(it) }
    if (direct != null) return direct
    return feedThumbnailUrl?.trim()?.takeIf {
        it.isNotEmpty() &&
            !isNonThumbnailUrl(it) &&
            (entryKind == EntryKind.PODCAST_EPISODE || feedType == FeedType.PODCAST)
    }
}

@Composable
internal fun SimulcastRowTextColumn(
    cleanTitle: String,
    meta: String,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = cleanTitle,
            color = colors.textPrimary,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (meta.isNotBlank()) {
            Text(
                text = meta,
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun SimulcastRowLeadingThumbnail(
    deArrow: DeArrowUiResult,
    entryKind: EntryKind,
    feedType: FeedType?,
    faviconCandidates: List<String>,
    url: String?,
    feedTitle: String,
    offlineItemId: String? = null,
) {
    val colors = LocalRocheColors.current
    val painter =
        rememberEntryThumbnailState(
                thumbnailUrl = deArrow.primaryThumbnailUrl,
                fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
                preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
                offlineItemId = offlineItemId,
            )
            .painter
    val isSquareAudio = entryKind == EntryKind.PODCAST_EPISODE || feedType == FeedType.PODCAST
    if (painter != null) {
        val shape = RocheShapes.Small
        val width = if (isSquareAudio) 36.dp else 48.dp
        val height = if (isSquareAudio) 36.dp else 32.dp
        Image(
            painter = painter,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier =
                Modifier.size(width = width, height = height)
                    .clip(shape)
                    .background(colors.surfaceElevated)
                    .border(1.dp, colors.border, shape),
        )
    } else {
        val domain = remember(url) { url?.let(::extractCleanDomain).orEmpty() }
        SiteFaviconBadge(
            faviconCandidates = faviconCandidates,
            domain = domain,
            title = feedTitle,
            feedType = feedType,
            size = 28.dp,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LinkedSourcesSheetFooterActions(
    onOpenLinkCounterpart: () -> Unit,
    onSplitGroup: () -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        HeaderActionButton(
            label = "Link counterpart…",
            style = RocheButtonStyle.SECONDARY,
            onClick = onOpenLinkCounterpart,
            modifier = Modifier.testTag("linked_sources_add_btn"),
        )
        HeaderActionButton(
            label = "Split from group",
            style = RocheButtonStyle.SECONDARY,
            onClick = onSplitGroup,
            modifier = Modifier.testTag("linked_sources_split_btn"),
        )
    }
}

private fun linkedSourceKindLabel(source: ReaderLinkedSource): String =
    when {
        source.feedType == FeedType.YOUTUBE || source.entryKind == EntryKind.VIDEO -> "YouTube"
        source.feedType == FeedType.PODCAST || source.entryKind == EntryKind.PODCAST_EPISODE ->
            "Podcast"
        source.entryKind == EntryKind.PAPER -> "Paper"
        else -> "Article"
    }
