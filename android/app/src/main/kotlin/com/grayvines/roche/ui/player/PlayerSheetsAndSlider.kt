@file:Suppress("LongMethod", "CognitiveComplexMethod", "MagicNumber")

package com.grayvines.roche.ui.player

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.grayvines.roche.core.sanitizePublicHttpUrl
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.settings.clampPlaybackSpeed
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.playback.PlayerDrawerTab
import com.grayvines.roche.playback.PodcastChapter
import com.grayvines.roche.playback.PodcastPlayerState
import com.grayvines.roche.playback.extractPodcastTranscriptUrl
import com.grayvines.roche.playback.formatPlaybackClock
import com.grayvines.roche.playback.formatPlaybackSpeedLabel
import com.grayvines.roche.playback.smarttube.SmartTubeVideoRequest
import com.grayvines.roche.playback.smarttube.shouldCastVideoToSmartTube
import com.grayvines.roche.ui.components.BackArrowIcon
import com.grayvines.roche.ui.components.DismissIcon
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.LocalOnOpenVideo
import com.grayvines.roche.ui.components.LocalSmartTubeConnected
import com.grayvines.roche.ui.components.PodcastSpeedStrip
import com.grayvines.roche.ui.components.RocheButtonStyle
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.components.RocheModalBottomSheet
import com.grayvines.roche.ui.components.SettingToggleRow
import com.grayvines.roche.ui.components.rememberEntryThumbnailState
import com.grayvines.roche.ui.queue.AudioUpNextEpisodeRow
import com.grayvines.roche.ui.queue.formatQueueRemainingLabel
import com.grayvines.roche.ui.queue.moveItemInList
import com.grayvines.roche.ui.queue.rememberQueueDragReorderState
import com.grayvines.roche.ui.reader.ReaderBodyContent
import com.grayvines.roche.ui.reader.ReaderLinkActionSheetContent
import com.grayvines.roche.ui.reader.TappedReaderLink
import com.grayvines.roche.ui.reader.buildReaderLinkOrigin
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlaybackSpeedAndPodcastSheet(
    feed: FeedItem?,
    playerState: PodcastPlayerState,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    val speedRange = Settings.MAX_PLAYBACK_SPEED - Settings.MIN_PLAYBACK_SPEED
    var previewSpeedFraction by remember { mutableStateOf<Float?>(null) }
    val currentSpeed = playerState.playbackSpeed
    val displayedSpeed =
        previewSpeedFraction?.let { frac ->
            clampPlaybackSpeed(Settings.MIN_PLAYBACK_SPEED + frac * speedRange)
        } ?: currentSpeed
    val speedFormatted = formatPlaybackSpeedLabel(displayedSpeed)
    val rememberSpeedForPodcast = feed?.customPlaybackSpeed != null
    val cleanFeedTitle = remember(feed?.title) { feed?.title?.let(::stripInlineMathDelimiters) }
    val scopeLabel =
        if (feed?.customPlaybackSpeed != null) {
            "Podcast override · ${cleanFeedTitle.orEmpty()}"
        } else {
            "Global default"
        }
    val autoDownloadEpisodes = feed?.autoDownloadEpisodes == true

    RocheModalBottomSheet(
        onDismissRequest = { onAction(MainAction.SetPlayerSpeedSheetOpen(false)) }
    ) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 10.dp)
                    .testTag("playback_speed_sheet"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "PLAYBACK SPEED",
                    color = colors.textMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    text = scopeLabel,
                    color = colors.accentBlue,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier =
                        Modifier.weight(1f, fill = false)
                            .padding(start = 12.dp)
                            .testTag("speed_scope_label"),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HeaderActionButton(
                    label = "−0.05",
                    contentDescription = "Decrease playback speed by 0.05x",
                    onClick = {
                        onAction(
                            MainAction.SetPlaybackSpeed(
                                clampPlaybackSpeed(currentSpeed - Settings.PLAYBACK_SPEED_STEP)
                            )
                        )
                    },
                    modifier = Modifier.testTag("speed_minus_btn"),
                )

                Text(
                    text = speedFormatted,
                    color = colors.textPrimary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 26.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.testTag("speed_current_label"),
                )

                HeaderActionButton(
                    label = "+0.05",
                    contentDescription = "Increase playback speed by 0.05x",
                    onClick = {
                        onAction(
                            MainAction.SetPlaybackSpeed(
                                clampPlaybackSpeed(currentSpeed + Settings.PLAYBACK_SPEED_STEP)
                            )
                        )
                    },
                    modifier = Modifier.testTag("speed_plus_btn"),
                )
            }

            val speedFraction =
                ((currentSpeed - Settings.MIN_PLAYBACK_SPEED) / speedRange).coerceIn(0f, 1f)
            RocheInteractiveSlider(
                fraction = speedFraction,
                onFractionChangeFinished = { frac ->
                    val raw = Settings.MIN_PLAYBACK_SPEED + frac * speedRange
                    onAction(MainAction.SetPlaybackSpeed(clampPlaybackSpeed(raw)))
                },
                onDragPreviewChange = { previewSpeedFraction = it },
                contentDescription = "Playback speed",
                stateDescription = speedFormatted,
                modifier = Modifier.fillMaxWidth().testTag("speed_slider"),
            )

            PodcastSpeedStrip(
                selectedSpeed = currentSpeed,
                onSelectSpeed = { preset -> onAction(MainAction.SetPlaybackSpeed(preset)) },
                chipTestTagPrefix = "speed_preset_",
            )

            HorizontalDivider(color = colors.border, thickness = 1.dp)

            if (feed != null) {
                val feedLabel = cleanFeedTitle.orEmpty()
                SettingToggleRow(
                    title = "Remember speed for $feedLabel",
                    subtitle = "Override global default speed for episodes from $feedLabel",
                    checked = rememberSpeedForPodcast,
                    onCheckedChange = { enabled ->
                        onAction(MainAction.SetRememberPodcastSpeed(feed.id, enabled))
                    },
                )
                HorizontalDivider(color = colors.border, thickness = 1.dp)
                PlayerPodcastTrimSection(
                    feed = feed,
                    playerState = playerState,
                    onAction = onAction,
                )
                HorizontalDivider(color = colors.border, thickness = 1.dp)
            }

            PlayerSkipSilenceSection(
                feed = feed,
                playerState = playerState,
                onAction = onAction,
            )

            PlayerVolumeBoostSection(
                feed = feed,
                playerState = playerState,
                onAction = onAction,
            )

            SettingToggleRow(
                title = "Smart Rewind",
                subtitle = "Rewind a few seconds automatically after pausing",
                checked = playerState.smartRewindEnabled,
                onCheckedChange = { enabled -> onAction(MainAction.SetSmartRewind(enabled)) },
            )

            if (feed != null) {
                val feedLabel = cleanFeedTitle.orEmpty()
                SettingToggleRow(
                    title = "Always download new episodes",
                    subtitle = "Automatically cache new episodes from $feedLabel on this device",
                    checked = autoDownloadEpisodes,
                    onCheckedChange = { enabled ->
                        onAction(MainAction.SetFeedAutoDownload(feed.id, enabled))
                    },
                )
            }

            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlayerContentDrawerSheet(
    entry: InboxEntry,
    playerState: PodcastPlayerState,
    upNextAudioEntries: List<InboxEntry>,
    activeTab: PlayerDrawerTab,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val showNotesScrollState = rememberScrollState()
    val chaptersListState = rememberLazyListState()
    val upNextListState = rememberLazyListState()
    val activeChapterIndex = playerState.currentChapter?.index
    var activeTappedLink by remember(entry.id) { mutableStateOf<TappedReaderLink?>(null) }
    val showNotesLinkOrigin = remember(entry) { buildReaderLinkOrigin(entry) }
    val isUpNextDragTab = activeTab == PlayerDrawerTab.UP_NEXT && activeTappedLink == null
    val closeDrawer = { onAction(MainAction.SelectPlayerDrawerTab(null)) }
    val dragHandle: (@Composable () -> Unit)? =
        if (isUpNextDragTab) {
            null
        } else {
            { BottomSheetDefaults.DragHandle() }
        }

    LaunchedEffect(activeTab) {
        if (activeTab != PlayerDrawerTab.SHOW_NOTES) {
            activeTappedLink = null
        }
        if (activeTab == PlayerDrawerTab.CHAPTERS && activeChapterIndex != null) {
            val targetIdx = playerState.chapters.indexOfFirst { it.index == activeChapterIndex }
            if (targetIdx >= 0) {
                chaptersListState.scrollToItem((targetIdx - 1).coerceAtLeast(0))
            }
        }
    }

    RocheModalBottomSheet(
        onDismissRequest = closeDrawer,
        sheetGesturesEnabled = !isUpNextDragTab,
        dragHandle = dragHandle,
    ) {
        val tappedLink = activeTappedLink
        if (tappedLink != null) {
            PlayerDrawerLinkActionsBody(
                tappedLink = tappedLink,
                origin = showNotesLinkOrigin,
                onBack = { activeTappedLink = null },
                onAction = onAction,
                onOpenExternalUrl = onOpenExternalUrl,
            )
        } else {
            PlayerDrawerMainTabsBody(
                entry = entry,
                playerState = playerState,
                upNextAudioEntries = upNextAudioEntries,
                activeTab = activeTab,
                activeChapterIndex = activeChapterIndex,
                isUpNextDragTab = isUpNextDragTab,
                showNotesScrollState = showNotesScrollState,
                chaptersListState = chaptersListState,
                upNextListState = upNextListState,
                onScrollActiveTabTop = { tapped ->
                    scope.launch {
                        scrollPlayerDrawerTabToTop(
                            tapped,
                            showNotesScrollState,
                            chaptersListState,
                            upNextListState,
                        )
                    }
                },
                onLinkTap = { activeTappedLink = it },
                onCloseDrawer = closeDrawer,
                onAction = onAction,
                onOpenExternalUrl = onOpenExternalUrl,
            )
        }
    }
}

private suspend fun scrollPlayerDrawerTabToTop(
    tab: PlayerDrawerTab,
    showNotesScrollState: androidx.compose.foundation.ScrollState,
    chaptersListState: LazyListState,
    upNextListState: LazyListState,
) {
    when (tab) {
        PlayerDrawerTab.SHOW_NOTES -> showNotesScrollState.animateScrollTo(0)
        PlayerDrawerTab.CHAPTERS -> chaptersListState.animateScrollToItem(0)
        PlayerDrawerTab.UP_NEXT -> upNextListState.animateScrollToItem(0)
    }
}

@Composable
private fun PlayerDrawerLinkActionsBody(
    tappedLink: TappedReaderLink,
    origin: com.grayvines.roche.ui.reader.ReaderLinkOrigin,
    onBack: () -> Unit,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    BackHandler(onBack = onBack)
    Column(modifier = Modifier.fillMaxWidth().testTag("player_content_drawer_sheet")) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 8.dp, end = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            RocheIconActionButton(
                contentDescription = "Back to show notes",
                outlined = false,
                onClick = onBack,
                modifier = Modifier.testTag("player_link_actions_back_btn"),
            ) {
                BackArrowIcon(tint = colors.textSecondary, size = 18.dp)
            }
            Text(
                text = "Show Notes",
                color = colors.textSecondary,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
            )
        }
        HorizontalDivider(color = colors.border, thickness = 1.dp)
        ReaderLinkActionSheetContent(
            tappedLink = tappedLink,
            origin = origin,
            onDismiss = onBack,
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    }
}

@Suppress("LongParameterList")
@Composable
private fun PlayerDrawerMainTabsBody(
    entry: InboxEntry,
    playerState: PodcastPlayerState,
    upNextAudioEntries: List<InboxEntry>,
    activeTab: PlayerDrawerTab,
    activeChapterIndex: Int?,
    isUpNextDragTab: Boolean,
    showNotesScrollState: androidx.compose.foundation.ScrollState,
    chaptersListState: LazyListState,
    upNextListState: LazyListState,
    onScrollActiveTabTop: (PlayerDrawerTab) -> Unit,
    onLinkTap: (TappedReaderLink) -> Unit,
    onCloseDrawer: () -> Unit,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    Column(modifier = Modifier.fillMaxWidth().testTag("player_content_drawer_sheet")) {
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .padding(
                        start = 20.dp,
                        end = if (isUpNextDragTab) 8.dp else 20.dp,
                        top = if (isUpNextDragTab) 12.dp else 8.dp,
                        bottom = 8.dp,
                    ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Box(modifier = Modifier.weight(1f)) {
                FullscreenPlayerDrawerBar(
                    playerState = playerState,
                    upNextCount = upNextAudioEntries.size,
                    activeDrawerTab = activeTab,
                    onSelectTab = { tapped ->
                        if (tapped == activeTab) {
                            onScrollActiveTabTop(tapped)
                        } else {
                            onAction(MainAction.SelectPlayerDrawerTab(tapped))
                        }
                    },
                )
            }
            if (isUpNextDragTab) {
                RocheIconActionButton(
                    contentDescription = "Close drawer",
                    outlined = false,
                    onClick = onCloseDrawer,
                    modifier = Modifier.testTag("player_drawer_close_btn"),
                ) {
                    DismissIcon(tint = colors.textSecondary, size = 18.dp)
                }
            }
        }
        HorizontalDivider(color = colors.border, thickness = 1.dp)

        Box(modifier = Modifier.fillMaxWidth().weight(1f, fill = false)) {
            when (activeTab) {
                PlayerDrawerTab.SHOW_NOTES -> {
                    val transcriptUrl =
                        remember(entry.metadataJson) {
                            extractPodcastTranscriptUrl(entry.metadataJson)
                        }
                    Column(
                        modifier =
                            Modifier.fillMaxWidth()
                                .verticalScroll(showNotesScrollState)
                                .padding(horizontal = 20.dp, vertical = 12.dp)
                    ) {
                        if (transcriptUrl != null) {
                            HeaderActionButton(
                                label = "Transcript ↗",
                                contentDescription = "Open transcript in browser",
                                style = RocheButtonStyle.SECONDARY,
                                onClick = { onOpenExternalUrl(transcriptUrl) },
                                modifier =
                                    Modifier.padding(bottom = 12.dp)
                                        .testTag("player_show_notes_transcript_btn"),
                            )
                        }
                        ReaderBodyContent(
                            entry = entry,
                            onOpenExternalUrl = onOpenExternalUrl,
                            onLinkTap = onLinkTap,
                        )
                        Spacer(modifier = Modifier.height(20.dp))
                    }
                }
                PlayerDrawerTab.CHAPTERS -> {
                    PlayerChaptersTabBody(
                        chapters = playerState.chapters,
                        currentChapterIndex = activeChapterIndex,
                        listState = chaptersListState,
                        onSelectChapter = { startMs ->
                            onAction(MainAction.SeekPlayerToMs(startMs))
                            onCloseDrawer()
                        },
                        onOpenExternalUrl = onOpenExternalUrl,
                    )
                }
                PlayerDrawerTab.UP_NEXT -> {
                    PlayerUpNextTabBody(
                        entries = upNextAudioEntries,
                        listState = upNextListState,
                        onPlayEntry = { targetId ->
                            onAction(MainAction.PlayAudioEntry(targetId, openFullscreen = true))
                            onCloseDrawer()
                        },
                        onMoveToTop = { targetId ->
                            onAction(MainAction.MoveQueueItemToTop(targetId))
                        },
                        onMoveToEnd = { targetId ->
                            onAction(MainAction.MoveQueueItemToEnd(targetId))
                        },
                        onReorderQueue = { orderedIds ->
                            onAction(MainAction.ReorderQueue(orderedIds))
                        },
                        onRemoveFromQueue = { targetId ->
                            onAction(MainAction.RemoveFromQueue(targetId))
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun PlayerChaptersTabBody(
    chapters: List<PodcastChapter>,
    currentChapterIndex: Int?,
    listState: LazyListState,
    onSelectChapter: (Long) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    if (chapters.isEmpty()) {
        Text(
            text = "No chapters available for this episode.",
            color = colors.textMuted,
            fontSize = 13.5.sp,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 20.dp),
        )
        return
    }
    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.fillMaxWidth().testTag("player_chapters_list"),
    ) {
        itemsIndexed(items = chapters, key = { _, ch -> "${ch.index}_${ch.startMs}" }) { _, chapter
            ->
            PlayerChapterRow(
                chapter = chapter,
                isCurrent = currentChapterIndex == chapter.index,
                onSelect = { onSelectChapter(chapter.startMs) },
                onOpenExternalUrl = onOpenExternalUrl,
            )
        }
    }
}

@Composable
private fun PlayerChapterRow(
    chapter: PodcastChapter,
    isCurrent: Boolean,
    onSelect: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    val safeImageUrl = remember(chapter.imageUrl) { sanitizePublicHttpUrl(chapter.imageUrl) }
    val safeLink = remember(chapter.link) { sanitizePublicHttpUrl(chapter.link) }
    val chapterThumb = rememberEntryThumbnailState(thumbnailUrl = safeImageUrl).painter
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(RocheShapes.Control)
                .background(
                    if (isCurrent) {
                        colors.accentBlue.copy(alpha = 0.14f)
                    } else {
                        Color.Transparent
                    }
                )
                .clickable(onClick = onSelect)
                .semantics {
                    role = Role.Button
                    selected = isCurrent
                    if (isCurrent) {
                        stateDescription = "Current chapter"
                    }
                }
                .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (chapterThumb != null) {
            Image(
                painter = chapterThumb,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier =
                    Modifier.size(36.dp)
                        .clip(RocheShapes.Small)
                        .border(1.dp, colors.border, RocheShapes.Small),
            )
        }
        val cleanChapterTitle = remember(chapter.title) { stripInlineMathDelimiters(chapter.title) }
        Text(
            text = "${chapter.index}. $cleanChapterTitle",
            color = if (isCurrent) colors.accentBlue else colors.textPrimary,
            fontSize = 14.sp,
            fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = formatPlaybackClock(chapter.startMs),
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.5.sp,
        )
        if (safeLink != null) {
            val isSmartTubeConnected = LocalSmartTubeConnected.current
            val onOpenVideo = LocalOnOpenVideo.current
            val willCastChapterLink =
                onOpenVideo != null && shouldCastVideoToSmartTube(isSmartTubeConnected, safeLink)
            RocheIconActionButton(
                contentDescription =
                    if (willCastChapterLink) {
                        "Cast link for $cleanChapterTitle to TV"
                    } else {
                        "Open link for $cleanChapterTitle"
                    },
                outlined = false,
                onClick = {
                    if (willCastChapterLink) {
                        onOpenVideo(
                            SmartTubeVideoRequest(url = safeLink, title = cleanChapterTitle)
                        )
                    } else {
                        onOpenExternalUrl(safeLink)
                    }
                },
                modifier = Modifier.testTag("chapter_link_btn_${chapter.index}"),
            ) {
                Text(
                    text = if (willCastChapterLink) "TV" else "↗",
                    color = if (willCastChapterLink) colors.accentBlue else colors.textSecondary,
                    fontSize = if (willCastChapterLink) 11.sp else 14.sp,
                    modifier = Modifier.clearAndSetSemantics {},
                )
            }
        }
    }
}

@Composable
private fun PlayerUpNextTabBody(
    entries: List<InboxEntry>,
    listState: LazyListState,
    onPlayEntry: (String) -> Unit,
    onMoveToTop: (String) -> Unit,
    onMoveToEnd: (String) -> Unit,
    onReorderQueue: (List<String>) -> Unit,
    onRemoveFromQueue: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    if (entries.isEmpty()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "No other episodes in Up Next.",
                color = colors.textSecondary,
                fontSize = 13.5.sp,
            )
            Text(
                text = "Queue podcast episodes via Play Next or Audio Up Next to play them next.",
                color = colors.textMuted,
                fontSize = 12.sp,
            )
        }
        return
    }
    val dragState =
        rememberQueueDragReorderState(
            listState = listState,
            entries = entries,
            onCommitReorder = onReorderQueue,
        )
    val displayEntries = dragState.resolveDisplayEntries(entries)
    val currentIds = remember(displayEntries) { displayEntries.map { it.id } }
    val canReorder = displayEntries.size > 1
    val remainingLabel = remember(displayEntries) { formatQueueRemainingLabel(displayEntries) }
    Column(modifier = Modifier.fillMaxWidth()) {
        if (remainingLabel != null) {
            Text(
                text = "${displayEntries.size} up next · $remainingLabel",
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                modifier =
                    Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                        .testTag("player_up_next_remaining_label"),
            )
        }
        LazyColumn(
            state = listState,
            userScrollEnabled = dragState.draggedEntryId == null,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.fillMaxWidth().testTag("player_up_next_list"),
        ) {
            itemsIndexed(items = displayEntries, key = { _, item -> item.id }) { index, item ->
                val isDragging = dragState.draggedEntryId == item.id
                AudioUpNextEpisodeRow(
                    position = index + 1,
                    entry = item,
                    isActive = false,
                    isAudioPlaying = false,
                    canReorder = canReorder,
                    canMoveUp = index > 0,
                    canMoveDown = index < currentIds.lastIndex,
                    isDragging = isDragging,
                    dragState = dragState,
                    rowTestTag = "player_up_next_row_${item.id}",
                    moreTestTag = "player_up_next_more_${item.id}",
                    onPlay = { onPlayEntry(item.id) },
                    onMoveToTop = { onMoveToTop(item.id) },
                    onMoveToEnd = { onMoveToEnd(item.id) },
                    onMoveUp = { onReorderQueue(moveItemInList(currentIds, index, index - 1)) },
                    onMoveDown = { onReorderQueue(moveItemInList(currentIds, index, index + 1)) },
                    onRemove = { onRemoveFromQueue(item.id) },
                    modifier =
                        Modifier.fillMaxWidth()
                            .zIndex(if (isDragging) 1f else 0f)
                            .graphicsLayer {
                                if (isDragging) {
                                    translationY = dragState.dragOffsetY
                                    shadowElevation = 8.dp.toPx()
                                }
                            }
                            .animateItem(
                                placementSpec =
                                    if (isDragging) {
                                        null
                                    } else {
                                        spring<IntOffset>(stiffness = Spring.StiffnessMediumLow)
                                    }
                            ),
                )
            }
        }
    }
}

internal fun computeSliderThumbCenterX(
    width: Float,
    fraction: Float,
    thumbRadius: Float,
): Float {
    if (width <= 0f) return 0f
    val clampedFraction = fraction.coerceIn(0f, 1f)
    val activeWidth = (width * clampedFraction).coerceIn(0f, width)
    val maxCenter = (width - thumbRadius).coerceAtLeast(thumbRadius)
    return if (width <= thumbRadius * 2f) {
        width * 0.5f
    } else {
        activeWidth.coerceIn(thumbRadius, maxCenter)
    }
}

@Composable
private fun SliderSeekHoldEffect(
    fraction: Float,
    pendingSeekFraction: Float?,
    isDragging: Boolean,
    onClearPending: () -> Unit,
) {
    val currentOnClear by rememberUpdatedState(onClearPending)
    LaunchedEffect(fraction, pendingSeekFraction, isDragging) {
        if (
            pendingSeekFraction != null &&
                !isDragging &&
                abs(fraction - pendingSeekFraction) <= SEEK_SETTLE_TOLERANCE
        ) {
            currentOnClear()
        }
    }
    LaunchedEffect(pendingSeekFraction) {
        if (pendingSeekFraction != null) {
            delay(SEEK_HOLD_TIMEOUT_MS)
            currentOnClear()
        }
    }
}

@Composable
internal fun RocheInteractiveSlider(
    fraction: Float,
    onFractionChangeFinished: (Float) -> Unit,
    modifier: Modifier = Modifier,
    onDragPreviewChange: ((Float?) -> Unit)? = null,
    contentDescription: String? = null,
    stateDescription: String? = null,
) {
    val colors = LocalRocheColors.current
    var dragFraction by remember { mutableStateOf<Float?>(null) }
    var pendingSeekFraction by remember { mutableStateOf<Float?>(null) }
    val currentOnFinished by rememberUpdatedState(onFractionChangeFinished)
    val currentOnPreview by rememberUpdatedState(onDragPreviewChange)

    SliderSeekHoldEffect(
        fraction = fraction,
        pendingSeekFraction = pendingSeekFraction,
        isDragging = dragFraction != null,
        onClearPending = {
            pendingSeekFraction = null
            if (dragFraction == null) {
                currentOnPreview?.invoke(null)
            }
        },
    )

    val displayFraction = (dragFraction ?: pendingSeekFraction ?: fraction).coerceIn(0f, 1f)
    Canvas(
        modifier =
            modifier
                .height(48.dp)
                .semantics {
                    if (contentDescription != null) {
                        this.contentDescription = contentDescription
                    }
                    if (stateDescription != null) {
                        this.stateDescription = stateDescription
                    }
                    progressBarRangeInfo = ProgressBarRangeInfo(displayFraction, 0f..1f)
                    setProgress { targetValue ->
                        val target = targetValue.coerceIn(0f, 1f)
                        dragFraction = null
                        pendingSeekFraction = target
                        currentOnPreview?.invoke(target)
                        currentOnFinished(target)
                        true
                    }
                }
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        if (size.width > 0) {
                            val target = (offset.x / size.width.toFloat()).coerceIn(0f, 1f)
                            dragFraction = null
                            pendingSeekFraction = target
                            currentOnPreview?.invoke(target)
                            currentOnFinished(target)
                        }
                    }
                }
                .pointerInput(Unit) {
                    detectHorizontalDragGestures(
                        onDragStart = { startOffset ->
                            if (size.width > 0) {
                                val next = (startOffset.x / size.width.toFloat()).coerceIn(0f, 1f)
                                pendingSeekFraction = null
                                dragFraction = next
                                currentOnPreview?.invoke(next)
                            }
                        },
                        onDragEnd = {
                            val committed = dragFraction
                            dragFraction = null
                            if (committed != null) {
                                pendingSeekFraction = committed
                                currentOnPreview?.invoke(committed)
                                currentOnFinished(committed)
                            } else {
                                currentOnPreview?.invoke(null)
                            }
                        },
                        onDragCancel = {
                            dragFraction = null
                            pendingSeekFraction = null
                            currentOnPreview?.invoke(null)
                        },
                    ) { change, _ ->
                        change.consume()
                        if (size.width > 0) {
                            val next = (change.position.x / size.width.toFloat()).coerceIn(0f, 1f)
                            dragFraction = next
                            currentOnPreview?.invoke(next)
                        }
                    }
                }
    ) {
        if (size.width > 0f) {
            val trackHeight = 4.dp.toPx()
            val thumbRadius = 7.dp.toPx()
            val centerY = size.height * 0.5f
            val activeWidth = (size.width * displayFraction).coerceIn(0f, size.width)
            val thumbCenterX = computeSliderThumbCenterX(size.width, displayFraction, thumbRadius)
            val corner = CornerRadius(trackHeight * 0.5f, trackHeight * 0.5f)
            drawRoundRect(
                color = colors.controlOutline,
                topLeft = Offset(0f, centerY - trackHeight * 0.5f),
                size = Size(size.width, trackHeight),
                cornerRadius = corner,
            )
            drawRoundRect(
                color = colors.accentBlue,
                topLeft = Offset(0f, centerY - trackHeight * 0.5f),
                size = Size(activeWidth, trackHeight),
                cornerRadius = corner,
            )
            drawCircle(
                color = colors.accentBlue,
                radius = thumbRadius,
                center = Offset(thumbCenterX, centerY),
            )
        }
    }
}

private const val SEEK_SETTLE_TOLERANCE = 0.02f
private const val SEEK_HOLD_TIMEOUT_MS = 600L
