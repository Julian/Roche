package com.grayvines.roche.ui.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.media.OfflineDownloadProgress
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.ListViewIcon
import com.grayvines.roche.ui.components.OfflineDownloadLinearBar
import com.grayvines.roche.ui.components.OfflineDownloadRingIndicator
import com.grayvines.roche.ui.components.RocheActionPillVisual
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheInlineActionCue
import com.grayvines.roche.ui.components.RocheSurfaceCard
import com.grayvines.roche.ui.components.SearchIcon
import com.grayvines.roche.ui.components.formatOfflineDownloadStatusLabel
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes

@Composable
internal fun ReaderEpubHeaderBar(
    chapterTitle: String,
    currentSpineIndex: Int,
    spineCount: Int,
    progressPercent: Int,
    remainingMinutes: Int?,
    canGoBack: Boolean,
    onGoBack: () -> Unit,
    onOpenToc: () -> Unit,
    onOpenSearch: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (spineCount <= 0) return
    val colors = LocalRocheColors.current
    val metaLine =
        formatEpubHeaderProgressLine(
            currentSpineIndex = currentSpineIndex,
            spineCount = spineCount,
            progressPercent = progressPercent,
            remainingMinutes = remainingMinutes,
        )
    Column(
        modifier = modifier.fillMaxWidth().background(colors.surface).testTag("reader_epub_header")
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f).padding(vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Text(
                    text = chapterTitle,
                    color = colors.textPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("reader_epub_chapter_title"),
                )
                Text(
                    text = metaLine,
                    color = colors.textMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("reader_epub_progress_meta"),
                )
            }
            ReaderEpubHeaderActions(
                canGoBack = canGoBack,
                onGoBack = onGoBack,
                onOpenToc = onOpenToc,
                onOpenSearch = onOpenSearch,
            )
        }
        HorizontalDivider(color = colors.border, thickness = 1.dp)
    }
}

@Composable
private fun ReaderEpubHeaderActions(
    canGoBack: Boolean,
    onGoBack: () -> Unit,
    onOpenToc: () -> Unit,
    onOpenSearch: () -> Unit,
) {
    val colors = LocalRocheColors.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (canGoBack) {
            EpubHeaderIconButton(
                contentDescription = "Return to previous location",
                testTag = "reader_epub_back_btn",
                onClick = onGoBack,
            ) {
                Text(
                    text = "↩",
                    color = colors.accentBlue,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
        EpubHeaderIconButton(
            contentDescription = "Table of contents",
            testTag = "reader_epub_toc_btn",
            onClick = onOpenToc,
        ) {
            ListViewIcon(tint = colors.textSecondary, size = 18.dp)
        }
        EpubHeaderIconButton(
            contentDescription = "Search in book",
            testTag = "reader_epub_search_btn",
            onClick = onOpenSearch,
        ) {
            SearchIcon(tint = colors.textSecondary, size = 18.dp)
        }
    }
}

@Composable
private fun EpubHeaderIconButton(
    contentDescription: String,
    testTag: String,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                .clip(RocheShapes.Control)
                .clickable(onClick = onClick)
                .semantics {
                    role = Role.Button
                    this.contentDescription = contentDescription
                }
                .testTag(testTag),
    ) {
        content()
    }
}

@Composable
internal fun ReaderEpubChapterNavBar(
    prevSpineIndex: Int?,
    prevChapterTitle: String?,
    nextSpineIndex: Int?,
    nextChapterTitle: String?,
    onSelectSpineIndex: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (prevSpineIndex == null && nextSpineIndex == null) return
    Row(
        modifier = modifier.fillMaxWidth().padding(top = 8.dp).testTag("reader_epub_chapter_nav"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        if (prevSpineIndex != null) {
            EpubChapterNavCard(
                eyebrow = "← Previous",
                chapterTitle = prevChapterTitle.orEmpty(),
                isNext = false,
                testTag = "reader_epub_prev_chapter_btn",
                onClick = { onSelectSpineIndex(prevSpineIndex) },
                modifier = Modifier.weight(1f),
            )
        }
        if (nextSpineIndex != null) {
            EpubChapterNavCard(
                eyebrow = "Next →",
                chapterTitle = nextChapterTitle.orEmpty(),
                isNext = true,
                testTag = "reader_epub_next_chapter_btn",
                onClick = { onSelectSpineIndex(nextSpineIndex) },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun EpubChapterNavCard(
    eyebrow: String,
    chapterTitle: String,
    isNext: Boolean,
    testTag: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val alignment = if (isNext) Alignment.End else Alignment.Start
    val textAlign = if (isNext) TextAlign.End else TextAlign.Start
    val directionLabel = if (isNext) "Next chapter" else "Previous chapter"
    val fullDesc =
        if (chapterTitle.isNotBlank()) "$directionLabel: $chapterTitle" else directionLabel
    RocheSurfaceCard(modifier = modifier) {
        Column(
            horizontalAlignment = alignment,
            verticalArrangement = Arrangement.spacedBy(3.dp),
            modifier =
                Modifier.fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .clickable(onClick = onClick)
                    .semantics {
                        role = Role.Button
                        contentDescription = fullDesc
                    }
                    .padding(horizontal = 12.dp, vertical = 10.dp)
                    .testTag(testTag),
        ) {
            Text(
                text = eyebrow,
                color = if (isNext) colors.accentBlue else colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
            )
            if (chapterTitle.isNotBlank()) {
                Text(
                    text = chapterTitle,
                    color = colors.textPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = textAlign,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
internal fun ReaderEpubStatusCard(
    phase: EpubReaderPhase,
    downloadProgress: OfflineDownloadProgress?,
    externalUrl: String?,
    onDownloadEpub: () -> Unit,
    onCancelDownload: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    when (phase) {
        EpubReaderPhase.Checking ->
            Text(
                text = "Opening book…",
                color = colors.textMuted,
                fontSize = 14.sp,
                modifier = modifier.testTag("reader_epub_opening_indicator"),
            )
        EpubReaderPhase.Downloading ->
            EpubDownloadingCard(
                downloadProgress = downloadProgress,
                onCancelDownload = onCancelDownload,
                modifier = modifier,
            )
        EpubReaderPhase.DownloadRequired ->
            EpubDownloadRequiredCard(
                message = "Download this EPUB to read chapters, search, and sync your position.",
                buttonLabel = "Download EPUB",
                externalUrl = externalUrl,
                onDownloadEpub = onDownloadEpub,
                onOpenExternalUrl = onOpenExternalUrl,
                modifier = modifier,
            )
        is EpubReaderPhase.Unavailable ->
            EpubUnavailableCard(
                message = phase.message,
                canRetryDownload = phase.canRetryDownload,
                externalUrl = externalUrl,
                onRetryDownload = onDownloadEpub,
                onOpenExternalUrl = onOpenExternalUrl,
                modifier = modifier,
            )
        EpubReaderPhase.Ready -> Unit
    }
}

@Composable
internal fun ReaderEpubChapterErrorCard(
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    RocheSurfaceCard(modifier = modifier.fillMaxWidth().testTag("reader_epub_chapter_error_card")) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "Unable to render this chapter.",
                color = colors.textSecondary,
                fontSize = 13.5.sp,
            )
            HeaderActionButton(
                label = "Retry Chapter",
                style = RocheButtonStyle.PRIMARY,
                onClick = onRetry,
                modifier = Modifier.testTag("reader_epub_retry_chapter_btn"),
            )
        }
    }
}

@Composable
private fun EpubDownloadingCard(
    downloadProgress: OfflineDownloadProgress?,
    onCancelDownload: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val statusLabel =
        formatOfflineDownloadStatusLabel(progress = downloadProgress, verb = "Downloading EPUB")
    RocheSurfaceCard(modifier = modifier.fillMaxWidth().testTag("reader_epub_downloading_card")) {
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier =
                Modifier.fillMaxWidth()
                    .padding(14.dp)
                    .clip(RocheShapes.Control)
                    .background(colors.accentBlueFilled.copy(alpha = 0.14f))
                    .border(1.dp, colors.accentBlue.copy(alpha = 0.45f), RocheShapes.Control)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                OfflineDownloadRingIndicator(
                    progress = downloadProgress,
                    size = 14.dp,
                    strokeWidth = 2.dp,
                )
                Text(
                    text = statusLabel,
                    color = colors.textPrimary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                HeaderActionButton(
                    label = "Cancel",
                    contentDescription = "Cancel EPUB download",
                    style = RocheButtonStyle.SECONDARY,
                    horizontalPadding = 10.dp,
                    onClick = onCancelDownload,
                    modifier = Modifier.testTag("reader_cancel_epub_download_btn"),
                )
            }
            OfflineDownloadLinearBar(progress = downloadProgress)
        }
    }
}

@Composable
private fun EpubDownloadRequiredCard(
    message: String,
    buttonLabel: String,
    externalUrl: String?,
    onDownloadEpub: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    RocheSurfaceCard(modifier = modifier.fillMaxWidth().testTag("reader_uncached_epub_card")) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier =
                    Modifier.fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .clickable(
                            role = Role.Button,
                            onClickLabel = buttonLabel,
                            onClick = onDownloadEpub,
                        )
                        .padding(14.dp)
                        .testTag("reader_download_epub_btn"),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = message,
                    color = colors.textSecondary,
                    fontSize = 13.5.sp,
                    lineHeight = 19.sp,
                )
                RocheActionPillVisual(
                    label = buttonLabel,
                    style = RocheButtonStyle.PRIMARY,
                    clearSemantics = true,
                )
            }
            if (!externalUrl.isNullOrBlank()) {
                HorizontalDivider(color = colors.border, thickness = 1.dp)
                EpubExternalLinkRow(
                    externalUrl = externalUrl,
                    onOpenExternalUrl = onOpenExternalUrl,
                )
            }
        }
    }
}

@Composable
private fun EpubUnavailableCard(
    message: String,
    canRetryDownload: Boolean,
    externalUrl: String?,
    onRetryDownload: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    RocheSurfaceCard(modifier = modifier.fillMaxWidth().testTag("reader_epub_unavailable_card")) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = message,
                    color = colors.textSecondary,
                    fontSize = 13.5.sp,
                    lineHeight = 19.sp,
                )
                if (canRetryDownload) {
                    HeaderActionButton(
                        label = "Retry Download",
                        style = RocheButtonStyle.PRIMARY,
                        onClick = onRetryDownload,
                        modifier = Modifier.testTag("reader_epub_retry_download_btn"),
                    )
                }
            }
            if (!externalUrl.isNullOrBlank()) {
                HorizontalDivider(color = colors.border, thickness = 1.dp)
                EpubExternalLinkRow(
                    externalUrl = externalUrl,
                    onOpenExternalUrl = onOpenExternalUrl,
                )
            }
        }
    }
}

@Composable
private fun EpubExternalLinkRow(
    externalUrl: String,
    onOpenExternalUrl: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(
                    role = Role.Button,
                    onClickLabel = "Open original EPUB",
                    onClick = { onOpenExternalUrl(externalUrl) },
                )
                .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "Open in browser instead",
            color = colors.textSecondary,
            fontSize = 12.5.sp,
            modifier = Modifier.weight(1f),
        )
        RocheInlineActionCue(label = "Original ↗", clearSemantics = true)
    }
}

internal fun formatEpubHeaderProgressLine(
    currentSpineIndex: Int,
    spineCount: Int,
    progressPercent: Int,
    remainingMinutes: Int?,
): String {
    val clampedCount = spineCount.coerceAtLeast(1)
    val chapterNum = (currentSpineIndex + 1).coerceIn(1, clampedCount)
    val pct = progressPercent.coerceIn(0, MAX_PERCENT)
    val base = "$chapterNum / $clampedCount · $pct%"
    return when {
        remainingMinutes == null -> base
        remainingMinutes <= 0 && pct >= MAX_PERCENT -> base
        remainingMinutes <= 0 -> "$base · <1 min left"
        else -> "$base · ~$remainingMinutes min left"
    }
}

private const val MAX_PERCENT = 100
