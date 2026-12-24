@file:Suppress("MagicNumber")

package com.grayvines.roche.ui.home

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.parseDurationToSecondsLong
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.ui.catalog.CatalogEntryContextTarget
import com.grayvines.roche.ui.components.CatalogCoverThumbnail
import com.grayvines.roche.ui.components.EntryLandscapeThumbnail
import com.grayvines.roche.ui.components.EntrySourceMetadataRow
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.MoreDotsIcon
import com.grayvines.roche.ui.components.PlayPauseIcon
import com.grayvines.roche.ui.components.RocheCatalogEntryRow
import com.grayvines.roche.ui.components.RocheDropdownMenu
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.components.RocheMetaPill
import com.grayvines.roche.ui.components.drawLeftAccentBar
import com.grayvines.roche.ui.components.rememberDeArrowUi
import com.grayvines.roche.ui.components.rememberInboxEntryDeArrow
import com.grayvines.roche.ui.components.resolveCatalogEntryOpenAction
import com.grayvines.roche.ui.components.resolveInboxEntryOpenAction
import com.grayvines.roche.ui.components.resolveVideoOpenCallback
import com.grayvines.roche.ui.inbox.LocalIsAudioActuallyPlaying
import com.grayvines.roche.ui.inbox.hasThumbnailSource
import com.grayvines.roche.ui.shell.InProgressItem
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheCornerRadius
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily

@Composable
internal fun InProgressRowDispatcher(
    item: InProgressItem,
    readableIds: Set<String>,
    activeAudioEntryId: String?,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    testTagPrefix: String,
    entryById: Map<String, InboxEntry> = emptyMap(),
    subscribedFeedIds: Set<String> = emptySet(),
) {
    when (item) {
        is InProgressItem.ReaderItem ->
            InProgressReaderRowForItem(
                entry = item.entry,
                activeAudioEntryId = activeAudioEntryId,
                onAction = onAction,
                onOpenExternalUrl = onOpenExternalUrl,
                testTagPrefix = testTagPrefix,
            )
        is InProgressItem.StartedCatalogItem ->
            InProgressStartedRowForItem(
                item = item.item,
                readableIds = readableIds,
                matchedEntry = entryById[item.item.entryId],
                onAction = onAction,
                onOpenExternalUrl = onOpenExternalUrl,
                testTagPrefix = testTagPrefix,
                subscribedFeedIds = subscribedFeedIds,
            )
    }
}

@Composable
private fun InProgressReaderRowForItem(
    entry: InboxEntry,
    activeAudioEntryId: String?,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    testTagPrefix: String,
) {
    val onPlayAudio: (() -> Unit)? =
        if (entry.isPlayableAudio) {
            { onAction(MainAction.PlayAudioEntry(entry.id, openFullscreen = false)) }
        } else {
            null
        }
    val onOpenVideo = resolveVideoOpenCallback(onOpenExternalUrl)
    InProgressReaderRow(
        entry = entry,
        isPlayingAudio = entry.id == activeAudioEntryId,
        onOpen =
            resolveInboxEntryOpenAction(
                entry = entry,
                onOpenReader = { onAction(MainAction.OpenReader(it)) },
                onOpenExternalUrl = onOpenExternalUrl,
                onOpenVideo = onOpenVideo,
            ),
        onLongPress = { onAction(MainAction.OpenContextSheet(entry.id)) },
        onPlayAudio = onPlayAudio,
        onFinish = {
            onAction(MainAction.MarkFeedEntryFinished(entry.id, rankImmediately = false))
        },
        onFinishAndRank = {
            onAction(MainAction.MarkFeedEntryFinished(entry.id, rankImmediately = true))
        },
        onDismiss = { onAction(MainAction.ToggleArchive(entry)) },
        testTagPrefix = testTagPrefix,
    )
}

@Composable
private fun InProgressStartedRowForItem(
    item: DiaryEntryItem,
    readableIds: Set<String>,
    matchedEntry: InboxEntry?,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    testTagPrefix: String,
    subscribedFeedIds: Set<String> = emptySet(),
) {
    val onOpenVideo = resolveVideoOpenCallback(onOpenExternalUrl)
    val onOpen =
        resolveCatalogEntryOpenAction(
            entryId = item.entryId,
            externalUrl = item.url,
            readableIds = readableIds,
            onOpenReader = { onAction(MainAction.OpenReader(it)) },
            onOpenExternalUrl = onOpenExternalUrl,
            entryKind = item.kind,
            onOpenCatalogDetail = { onAction(MainAction.OpenCatalogDetailSheet(it)) },
            title = item.title,
            channel = item.creators.firstOrNull(),
            durationSeconds = parseDurationToSecondsLong(matchedEntry?.duration),
            readProgress = matchedEntry?.readProgress ?: 0.0,
            onOpenVideo = onOpenVideo,
            subscribedFeedIds = subscribedFeedIds,
            onOpenFeed = { onAction(MainAction.FilterByFeed(it)) },
        ) ?: { onAction(MainAction.OpenCatalogDetailSheet(item.entryId)) }
    val openContextSheet = {
        onAction(
            MainAction.OpenCatalogEntryContextSheet(
                CatalogEntryContextTarget(entry = item.toCatalogEntryStub())
            )
        )
    }
    InProgressStartedCatalogRow(
        item = item,
        onOpen = onOpen,
        onOpenContextSheet = openContextSheet,
        onFinish = {
            onAction(MainAction.CompleteWantEntry(item.entryId, rankImmediately = false))
        },
        onFinishAndRank = {
            onAction(MainAction.CompleteWantEntry(item.entryId, rankImmediately = true))
        },
        onSkip = { onAction(MainAction.SkipStartedEntry(item.entryId)) },
        testTagPrefix = testTagPrefix,
    )
}

private fun DiaryEntryItem.toCatalogEntryStub(): CatalogEntryItem =
    CatalogEntryItem(
        id = entryId,
        kind = kind,
        title = title,
        creators = creators,
        url = url,
        publishedAt = null,
        releaseYear = releaseYear,
        summary = null,
        thumbnailUrl = thumbnailUrl,
        identifiers = emptyList(),
    )

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun InProgressReaderRow(
    entry: InboxEntry,
    isPlayingAudio: Boolean,
    onOpen: () -> Unit,
    onLongPress: () -> Unit,
    onPlayAudio: (() -> Unit)?,
    onFinish: () -> Unit,
    onFinishAndRank: () -> Unit,
    onDismiss: () -> Unit,
    testTagPrefix: String,
) {
    val colors = LocalRocheColors.current
    val rowBg = if (isPlayingAudio) colors.accentBlue.copy(alpha = 0.12f) else Color.Transparent
    var menuExpanded by rememberSaveable("${testTagPrefix}_${entry.id}") { mutableStateOf(false) }
    val deArrow = rememberInboxEntryDeArrow(entry)
    val hasThumbSource = entry.hasThumbnailSource() || !deArrow.primaryThumbnailUrl.isNullOrBlank()
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .height(IntrinsicSize.Min)
                .heightIn(min = 52.dp)
                .background(rowBg)
                .drawLeftAccentBar(if (isPlayingAudio) colors.accentBlue else null)
                .combinedClickable(
                    onClick = onOpen,
                    onLongClick = onLongPress,
                    onLongClickLabel = "More entry actions",
                )
                .semantics { role = Role.Button }
                .padding(start = if (hasThumbSource) 0.dp else 12.dp, end = 4.dp)
                .testTag("${testTagPrefix}_${entry.id}"),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (hasThumbSource) {
            EntryLandscapeThumbnail(
                entry = entry,
                width = 76.dp,
                minHeight = 52.dp,
                showDurationBadge = false,
                deArrow = deArrow,
            )
        }
        InProgressReaderMetaColumn(
            entry = entry,
            displayTitle = deArrow.displayTitle,
            modifier = Modifier.weight(1f).padding(vertical = 7.dp),
        )
        InProgressReaderActions(
            entry = entry,
            displayTitle = deArrow.displayTitle,
            isPlayingAudio = isPlayingAudio,
            onPlayAudio = onPlayAudio,
            menuExpanded = menuExpanded,
            onMenuExpandedChange = { menuExpanded = it },
            onFinish = onFinish,
            onFinishAndRank = onFinishAndRank,
            onDismiss = onDismiss,
            onOpenDetails = onLongPress,
            testTagPrefix = testTagPrefix,
        )
    }
}

@Composable
private fun InProgressReaderMetaColumn(
    entry: InboxEntry,
    displayTitle: String,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val headlineFamily = currentHeadlineFontFamily()
    val progressFraction = entry.readProgress.toFloat().coerceIn(0.03f, 0.98f)
    val metaSuffix =
        remember(entry.formattedProgressPct, entry.duration, entry.isPlayableAudio, entry.isVideo) {
            buildInProgressMetaSuffix(entry)
        }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = remember(displayTitle) { formatInlineMathAnnotated(displayTitle) },
            color = colors.textPrimary,
            fontFamily = headlineFamily,
            fontSize = 14.5.sp,
            lineHeight = 19.sp,
            fontWeight = FontWeight.Normal,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        EntrySourceMetadataRow(
            entry = entry,
            trailingMetaText = metaSuffix,
            showOfflineIndicator = true,
            showStarDot = entry.isFavorite,
        )
        InProgressBar(progressFraction = progressFraction)
    }
}

@Composable
private fun InProgressReaderActions(
    entry: InboxEntry,
    displayTitle: String,
    isPlayingAudio: Boolean,
    onPlayAudio: (() -> Unit)?,
    menuExpanded: Boolean,
    onMenuExpandedChange: (Boolean) -> Unit,
    onFinish: () -> Unit,
    onFinishAndRank: () -> Unit,
    onDismiss: () -> Unit,
    onOpenDetails: () -> Unit,
    testTagPrefix: String,
) {
    val colors = LocalRocheColors.current
    val playingFlag = LocalIsAudioActuallyPlaying.current ?: true
    val cleanTitle = remember(displayTitle) { stripInlineMathDelimiters(displayTitle) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (onPlayAudio != null) {
            val showPause = isPlayingAudio && playingFlag
            RocheIconActionButton(
                contentDescription = if (showPause) "Pause $cleanTitle" else "Play $cleanTitle",
                onClick = onPlayAudio,
                outlined = false,
                modifier = Modifier.testTag("${testTagPrefix}_play_${entry.id}"),
            ) {
                PlayPauseIcon(isPlaying = showPause, tint = colors.accentBlue, size = 15.dp)
            }
        }
        InProgressReaderOverflowMenu(
            entry = entry,
            cleanTitle = cleanTitle,
            menuExpanded = menuExpanded,
            onMenuExpandedChange = onMenuExpandedChange,
            onFinish = onFinish,
            onFinishAndRank = onFinishAndRank,
            onDismiss = onDismiss,
            onOpenDetails = onOpenDetails,
            testTagPrefix = testTagPrefix,
        )
    }
}

@Composable
private fun InProgressReaderOverflowMenu(
    entry: InboxEntry,
    cleanTitle: String,
    menuExpanded: Boolean,
    onMenuExpandedChange: (Boolean) -> Unit,
    onFinish: () -> Unit,
    onFinishAndRank: () -> Unit,
    onDismiss: () -> Unit,
    onOpenDetails: () -> Unit,
    testTagPrefix: String,
) {
    val colors = LocalRocheColors.current
    Box {
        RocheIconActionButton(
            contentDescription = "Options for $cleanTitle",
            outlined = false,
            onClick = { onMenuExpandedChange(true) },
            modifier = Modifier.testTag("${testTagPrefix}_more_${entry.id}"),
        ) {
            MoreDotsIcon(tint = colors.textSecondary, size = 16.dp)
        }
        RocheDropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { onMenuExpandedChange(false) },
        ) {
            DropdownMenuItem(
                text = { Text("✓ Mark Finished", color = colors.accentVerdigris) },
                onClick = {
                    onMenuExpandedChange(false)
                    onFinish()
                },
            )
            DropdownMenuItem(
                text = { Text("Finish & Rank", color = colors.textPrimary) },
                onClick = {
                    onMenuExpandedChange(false)
                    onFinishAndRank()
                },
            )
            DropdownMenuItem(
                text = { Text("Dismiss", color = colors.textPrimary) },
                onClick = {
                    onMenuExpandedChange(false)
                    onDismiss()
                },
            )
            DropdownMenuItem(
                text = { Text("Details & Tags…", color = colors.textPrimary) },
                onClick = {
                    onMenuExpandedChange(false)
                    onOpenDetails()
                },
            )
        }
    }
}

@Composable
internal fun InProgressStartedCatalogRow(
    item: DiaryEntryItem,
    onOpen: () -> Unit,
    onOpenContextSheet: () -> Unit = {},
    onFinish: () -> Unit,
    onFinishAndRank: () -> Unit,
    onSkip: () -> Unit,
    testTagPrefix: String,
) {
    var menuExpanded by
        rememberSaveable("${testTagPrefix}_cat_${item.entryId}") {
            mutableStateOf(false)
        }
    val deArrow =
        rememberDeArrowUi(
            url = item.url,
            originalTitle = item.title,
            originalThumbnailUrl = item.thumbnailUrl,
        )
    RocheCatalogEntryRow(
        title = deArrow.displayTitle,
        onClick = onOpen,
        onLongClick = onOpenContextSheet,
        onLongClickLabel = "More entry actions",
        formatTitleMath = true,
        titleMaxLines = 2,
        titleLineHeight = 19.sp,
        contentPadding = PaddingValues(start = 12.dp, end = 4.dp, top = 9.dp, bottom = 9.dp),
        metaSpacing = 3.dp,
        modifier = Modifier.testTag("${testTagPrefix}_${item.entryId}"),
        leadingContent = {
            CatalogCoverThumbnail(
                thumbnailUrl = deArrow.primaryThumbnailUrl,
                fallbackThumbnailUrl = deArrow.fallbackThumbnailUrl,
                preferPrimaryPublicUrl = deArrow.isDeArrowThumbnail,
                kind = item.kind,
                size = 38.dp,
                cornerRadius = RocheCornerRadius.Small,
            )
        },
        subtitleContent = { StartedCatalogSubtitleDetails(item = item) },
        trailingContent = {
            HeaderActionButton(
                label = "✓ Done",
                onClick = onFinish,
                horizontalPadding = 10.dp,
                modifier = Modifier.testTag("${testTagPrefix}_done_${item.entryId}"),
            )
            StartedCatalogOverflowMenu(
                entryId = item.entryId,
                title = deArrow.displayTitle,
                expanded = menuExpanded,
                onExpandedChange = { menuExpanded = it },
                onFinishAndRank = onFinishAndRank,
                onOpenContextSheet = onOpenContextSheet,
                onSkip = onSkip,
                testTagPrefix = testTagPrefix,
            )
        },
    )
}

@Composable
private fun StartedCatalogSubtitleDetails(item: DiaryEntryItem) {
    val colors = LocalRocheColors.current
    val subtitle =
        remember(item.creators, item.releaseYear, item.dateLabel) {
            buildList {
                    val base = formatDiaryEntrySubtitle(item)
                    if (base.isNotBlank()) add(base)
                    if (item.dateLabel.isNotBlank()) add("Started ${item.dateLabel}")
                }
                .joinToString(" · ")
        }
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RocheMetaPill(text = "Started", textColor = colors.accentBlue)
        RocheMetaPill(
            text = item.kind.displayLabel,
            textColor = colors.textSecondary,
            backgroundColor = colors.surfaceElevated,
            borderColor = colors.border,
        )
    }
    if (subtitle.isNotBlank()) {
        Text(
            text = subtitle,
            color = colors.textMuted,
            fontSize = 11.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    if (!item.notes.isNullOrBlank()) {
        Text(
            text = item.notes,
            color = colors.textSecondary,
            fontSize = 11.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun StartedCatalogOverflowMenu(
    entryId: String,
    title: String,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onFinishAndRank: () -> Unit,
    onOpenContextSheet: () -> Unit,
    onSkip: () -> Unit,
    testTagPrefix: String,
) {
    val colors = LocalRocheColors.current
    val cleanTitle = remember(title) { stripInlineMathDelimiters(title) }
    Box {
        RocheIconActionButton(
            contentDescription = "Options for $cleanTitle",
            outlined = false,
            onClick = { onExpandedChange(true) },
            modifier = Modifier.testTag("${testTagPrefix}_more_$entryId"),
        ) {
            MoreDotsIcon(tint = colors.textSecondary, size = 16.dp)
        }
        RocheDropdownMenu(
            expanded = expanded,
            onDismissRequest = { onExpandedChange(false) },
        ) {
            DropdownMenuItem(
                text = { Text("Finish & Rank", color = colors.textPrimary) },
                onClick = {
                    onExpandedChange(false)
                    onFinishAndRank()
                },
            )
            DropdownMenuItem(
                text = { Text("Details & Options…", color = colors.textPrimary) },
                onClick = {
                    onExpandedChange(false)
                    onOpenContextSheet()
                },
                modifier = Modifier.testTag("${testTagPrefix}_details_$entryId"),
            )
            DropdownMenuItem(
                text = { Text("Skip", color = colors.accentIndianRed) },
                onClick = {
                    onExpandedChange(false)
                    onSkip()
                },
                modifier = Modifier.testTag("${testTagPrefix}_skip_$entryId"),
            )
        }
    }
}

@Composable
private fun InProgressBar(progressFraction: Float) {
    val colors = LocalRocheColors.current
    val shape = CircleShape
    Box(modifier = Modifier.fillMaxWidth().height(3.dp).clip(shape).background(colors.border)) {
        Box(
            modifier =
                Modifier.fillMaxWidth(progressFraction)
                    .height(3.dp)
                    .clip(shape)
                    .background(colors.accentBlue)
        )
    }
}

internal fun buildInProgressMetaSuffix(entry: InboxEntry): String = buildList {
    val cleanDuration = entry.duration?.trim()?.takeIf { it.isNotEmpty() }
    if ((entry.isVideo || entry.isPlayableAudio) && cleanDuration != null) {
        add(cleanDuration)
    }
    add("${entry.formattedProgressPct}%")
}
    .joinToString(" · ")
    .let { "· $it" }

private fun formatDiaryEntrySubtitle(diary: DiaryEntryItem): String {
    val creatorText =
        diary.creators
            .map(::stripInlineMathDelimiters)
            .filter { it.isNotEmpty() }
            .joinToString(", ")
    val year = diary.releaseYear?.takeIf { it > 0 }
    return when {
        creatorText.isNotBlank() && year != null -> "$creatorText ($year)"
        creatorText.isNotBlank() -> creatorText
        year != null -> year.toString()
        else -> ""
    }
}
