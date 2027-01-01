@file:Suppress("LongMethod", "CognitiveComplexMethod", "MagicNumber")

package com.grayvines.roche.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.formatInlineMathAnnotated
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.media.OfflineDownloadProgress
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.playback.AudioMediaCategory
import com.grayvines.roche.playback.PlayerDrawerTab
import com.grayvines.roche.playback.PodcastChapter
import com.grayvines.roche.playback.PodcastPlayerState
import com.grayvines.roche.playback.SleepTimerMode
import com.grayvines.roche.playback.formatPlaybackSpeedLabel
import com.grayvines.roche.ui.components.CastIcon
import com.grayvines.roche.ui.components.ChevronDownIcon
import com.grayvines.roche.ui.components.FastForwardIcon
import com.grayvines.roche.ui.components.FullscreenPlayerDownloadBanner
import com.grayvines.roche.ui.components.MoonSleepIcon
import com.grayvines.roche.ui.components.MoreDotsIcon
import com.grayvines.roche.ui.components.OfflineDownloadRingIndicator
import com.grayvines.roche.ui.components.PlayPauseIcon
import com.grayvines.roche.ui.components.PodcastArtworkBox
import com.grayvines.roche.ui.components.RewindIcon
import com.grayvines.roche.ui.components.RocheAlertDialog
import com.grayvines.roche.ui.components.RocheDropdownMenu
import com.grayvines.roche.ui.components.RocheIconActionButton
import com.grayvines.roche.ui.components.RocheSelectMenuItem
import com.grayvines.roche.ui.components.RocheStarActionButton
import com.grayvines.roche.ui.components.RocheVerticalRevealVisibility
import com.grayvines.roche.ui.components.SkipNextIcon
import com.grayvines.roche.ui.components.SkipPreviousIcon
import com.grayvines.roche.ui.components.SpeedometerIcon
import com.grayvines.roche.ui.components.formatCompactDownloadActionLabel
import com.grayvines.roche.ui.components.horizontalSwipeToDismiss
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheCornerRadius
import com.grayvines.roche.ui.theme.RocheShapes
import com.grayvines.roche.ui.theme.currentHeadlineFontFamily
import kotlin.math.abs
import kotlin.math.roundToLong

private val MINI_PLAYER_WIDE_BREAKPOINT = 450.dp
private val MINI_PLAYER_SWIPE_DISMISS_THRESHOLD = 96.dp

/**
 * Persistent docked mini-player rendered directly above the bottom navigation bar across all tabs
 * whenever an audio episode is active.
 */
@Composable
fun DockedMiniPlayer(
    entry: InboxEntry,
    playerState: PodcastPlayerState,
    onAction: (MainAction) -> Unit,
    modifier: Modifier = Modifier,
    castDeviceName: String? = null,
    isDownloading: Boolean = false,
    downloadProgress: OfflineDownloadProgress? = null,
    isInteractive: Boolean = true,
) {
    val colors = LocalRocheColors.current
    val currentOnAction by rememberUpdatedState(onAction)
    val dispatchIfInteractive: (MainAction) -> Unit = { action ->
        if (isInteractive) {
            currentOnAction(action)
        }
    }
    val showDismissButton = !playerState.isPlaying && !playerState.isBuffering
    val canSwipeDismiss = isInteractive && showDismissButton
    val dismissThresholdPx =
        with(LocalDensity.current) { MINI_PLAYER_SWIPE_DISMISS_THRESHOLD.toPx() }

    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val showRewindControl = maxWidth >= MINI_PLAYER_WIDE_BREAKPOINT
        Surface(
            color = colors.surfaceElevated,
            contentColor = colors.textPrimary,
            shadowElevation = 4.dp,
            modifier =
                Modifier.fillMaxWidth()
                    .horizontalSwipeToDismiss(
                        resetKey = entry.id,
                        isInteractive = isInteractive,
                        canDismiss = canSwipeDismiss,
                        dismissThresholdPx = dismissThresholdPx,
                        dismissFadePx = dismissThresholdPx * 1.5f,
                        minAlpha = 0.35f,
                        onDismiss = { currentOnAction(MainAction.DismissMiniPlayer) },
                    )
                    .clickable(enabled = isInteractive) {
                        currentOnAction(MainAction.OpenFullscreenPlayer)
                    }
                    .testTag("docked_mini_player"),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Box(modifier = Modifier.fillMaxWidth().height(2.dp).background(colors.border)) {
                    Box(
                        modifier =
                            Modifier.fillMaxWidth(playerState.progressFraction.coerceIn(0.02f, 1f))
                                .height(2.dp)
                                .background(colors.accentBlue)
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    PodcastArtworkBox(
                        entry = entry,
                        size = 38.dp,
                        cornerRadius = RocheCornerRadius.Micro,
                    )

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = remember(entry.title) { formatInlineMathAnnotated(entry.title) },
                            color = colors.textPrimary,
                            fontFamily = currentHeadlineFontFamily(),
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val showDownloadStatus =
                            isDownloading && !entry.isCachedOffline && !playerState.isBuffering
                        DockedMiniPlayerSubtitleRow(
                            entry = entry,
                            playerState = playerState,
                            castDeviceName = castDeviceName,
                            showDownloadStatus = showDownloadStatus,
                            downloadProgress = downloadProgress,
                        )
                    }

                    DockedMiniPlayerControls(
                        playerState = playerState,
                        showRewindControl = showRewindControl,
                        showDismissButton = showDismissButton,
                        isInteractive = isInteractive,
                        onDispatch = dispatchIfInteractive,
                    )
                }
            }
        }
    }
}

@Composable
private fun DockedMiniPlayerControls(
    playerState: PodcastPlayerState,
    showRewindControl: Boolean,
    showDismissButton: Boolean,
    isInteractive: Boolean,
    onDispatch: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    val haptic = LocalHapticFeedback.current
    val isMusic = playerState.mediaCategory == AudioMediaCategory.MUSIC
    val copy = resolvePlayerCopyLabels(playerState.mediaCategory)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        if (showRewindControl) {
            if (isMusic) {
                RocheIconActionButton(
                    contentDescription = copy.restartActionDescription,
                    onClick = { onDispatch(MainAction.SeekPlayerToMs(0L)) },
                    outlined = false,
                    enabled = isInteractive,
                    modifier = Modifier.testTag("mini_player_restart_btn"),
                ) {
                    SkipPreviousIcon(tint = colors.textSecondary, size = 16.dp)
                }
            } else {
                RocheIconActionButton(
                    contentDescription = "Rewind 15 seconds",
                    onClick = { onDispatch(MainAction.SkipPlayerBySeconds(-15)) },
                    outlined = false,
                    enabled = isInteractive,
                    modifier = Modifier.testTag("mini_player_rewind_btn"),
                ) {
                    RewindIcon(tint = colors.textSecondary, size = 16.dp)
                }
            }
        }
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.minimumInteractiveComponentSize()
                    .clip(CircleShape)
                    .clickable(enabled = isInteractive) {
                        haptic.performHapticFeedback(HapticFeedbackType.ContextClick)
                        onDispatch(MainAction.TogglePlayPause)
                    }
                    .semantics {
                        role = Role.Button
                        contentDescription =
                            when {
                                playerState.isBuffering -> "Buffering"
                                playerState.isPlaying -> "Pause"
                                else -> "Play"
                            }
                    }
                    .testTag("mini_player_play_pause_btn"),
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier =
                    Modifier.size(34.dp).clip(CircleShape).background(colors.accentBlueFilled),
            ) {
                if (playerState.isBuffering) {
                    CircularProgressIndicator(
                        color = Color.White,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(16.dp),
                    )
                } else {
                    PlayPauseIcon(
                        isPlaying = playerState.isPlaying,
                        tint = Color.White,
                        size = 15.dp,
                    )
                }
            }
        }
        if (isMusic) {
            val canSkipNext = playerState.hasNextQueuedAudio
            RocheIconActionButton(
                contentDescription = copy.skipNextActionDescription,
                onClick = { onDispatch(MainAction.SkipToNextQueuedAudio) },
                outlined = false,
                enabled = isInteractive && canSkipNext,
                modifier =
                    Modifier.semantics {
                            if (!canSkipNext) {
                                stateDescription = UP_NEXT_EMPTY_STATE_DESCRIPTION
                            }
                        }
                        .testTag("mini_player_skip_next_btn"),
            ) {
                SkipNextIcon(
                    tint =
                        if (canSkipNext) {
                            colors.textSecondary
                        } else {
                            colors.textMuted.copy(alpha = 0.45f)
                        },
                    size = 16.dp,
                )
            }
        } else {
            RocheIconActionButton(
                contentDescription = "Fast-forward 30 seconds",
                onClick = { onDispatch(MainAction.SkipPlayerBySeconds(30)) },
                outlined = false,
                enabled = isInteractive,
                modifier = Modifier.testTag("mini_player_ff_btn"),
            ) {
                FastForwardIcon(tint = colors.textSecondary, size = 16.dp)
            }
        }
        if (showDismissButton) {
            RocheIconActionButton(
                contentDescription = "Dismiss player",
                onClick = { onDispatch(MainAction.DismissMiniPlayer) },
                outlined = false,
                enabled = isInteractive,
                modifier = Modifier.testTag("mini_player_dismiss_btn"),
            ) {
                Text(
                    text = "✕",
                    color = colors.textMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    modifier = Modifier.clearAndSetSemantics {},
                )
            }
        }
    }
}

@Composable
private fun DockedMiniPlayerSubtitleRow(
    entry: InboxEntry,
    playerState: PodcastPlayerState,
    castDeviceName: String?,
    showDownloadStatus: Boolean,
    downloadProgress: OfflineDownloadProgress?,
) {
    val colors = LocalRocheColors.current
    val prefix =
        if (!castDeviceName.isNullOrBlank()) {
            "Casting to $castDeviceName"
        } else {
            remember(entry.feedId, entry.feedTitle, entry.author, playerState.mediaCategory) {
                resolvePlayerSubtitle(
                    feedId = entry.feedId,
                    feedTitle = entry.feedTitle,
                    author = entry.author,
                    mediaCategory = playerState.mediaCategory,
                )
            }
        }
    val suffix =
        when {
            playerState.isBuffering -> "Buffering…"
            showDownloadStatus -> formatCompactDownloadActionLabel(downloadProgress)
            else -> playerState.formattedMiniRemaining
        }
    val isAccent = !castDeviceName.isNullOrBlank() || showDownloadStatus
    val prefixColor = if (!castDeviceName.isNullOrBlank()) colors.accentBlue else colors.textMuted
    val suffixColor = if (isAccent) colors.accentBlue else colors.textMuted
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth(),
    ) {
        if (showDownloadStatus) {
            OfflineDownloadRingIndicator(
                progress = downloadProgress,
                size = 11.dp,
                strokeWidth = 1.5.dp,
                modifier = Modifier.padding(end = 5.dp),
            )
            Text(
                text = suffix,
                color = suffixColor,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                softWrap = false,
            )
            Text(
                text = " · $prefix",
                color = prefixColor,
                fontSize = 11.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
        } else {
            Text(
                text = prefix,
                color = prefixColor,
                fontSize = 11.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Text(
                text = " · $suffix",
                color = suffixColor,
                fontSize = 11.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

/** Fullscreen AntennaPod-style podcast player screen. */
@Composable
fun FullscreenPodcastPlayer(
    entry: InboxEntry,
    feed: FeedItem?,
    playerState: PodcastPlayerState,
    upNextAudioEntries: List<InboxEntry>,
    onAction: (MainAction) -> Unit,
    onShareEntry: (InboxEntry) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    modifier: Modifier = Modifier,
    isEntryDownloading: Boolean = false,
    downloadProgress: OfflineDownloadProgress? = null,
    isSpeedSheetOpen: Boolean = false,
    activeDrawerTab: PlayerDrawerTab? = null,
    castDeviceName: String? = null,
) {
    val colors = LocalRocheColors.current
    var pendingDownloadConfirm by rememberSaveable(entry.id) { mutableStateOf<String?>(null) }
    val hasEntryNotes = remember(entry) { hasPlayerEntryNotes(entry) }
    val visibleDrawerTabs =
        remember(playerState.mediaCategory, playerState.chapters.size, hasEntryNotes) {
            resolveVisiblePlayerDrawerTabs(
                mediaCategory = playerState.mediaCategory,
                chapterCount = playerState.chapters.size,
                hasNotes = hasEntryNotes,
            )
        }
    val effectiveDrawerTab =
        remember(activeDrawerTab, visibleDrawerTabs) {
            resolveEffectivePlayerDrawerTab(activeDrawerTab, visibleDrawerTabs)
        }

    LaunchedEffect(activeDrawerTab, effectiveDrawerTab) {
        if (activeDrawerTab != null && effectiveDrawerTab != activeDrawerTab) {
            onAction(MainAction.SelectPlayerDrawerTab(effectiveDrawerTab))
        }
    }

    Column(
        modifier =
            modifier
                .fillMaxSize()
                .background(colors.background)
                .padding(vertical = FULLSCREEN_PLAYER_VERTICAL_PADDING)
                .testTag("fullscreen_podcast_player"),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        FullscreenPlayerTopBar(
            entry = entry,
            playerState = playerState,
            isEntryDownloading = isEntryDownloading,
            downloadProgress = downloadProgress,
            castDeviceName = castDeviceName,
            onAction = onAction,
            onRequestDeleteDownload = { pendingDownloadConfirm = CONFIRM_DELETE_DOWNLOAD },
            onRequestArchiveDeleteDownload = { pendingDownloadConfirm = CONFIRM_ARCHIVE_DOWNLOAD },
            onShareEntry = onShareEntry,
            onOpenExternalUrl = onOpenExternalUrl,
            modifier = Modifier.padding(horizontal = FULLSCREEN_PLAYER_HORIZONTAL_PADDING),
        )
        if (!castDeviceName.isNullOrBlank()) {
            FullscreenCastBanner(
                deviceName = castDeviceName,
                onClick = { onAction(MainAction.OpenCastPicker) },
                modifier = Modifier.padding(horizontal = FULLSCREEN_PLAYER_HORIZONTAL_PADDING),
            )
        }
        RocheVerticalRevealVisibility(visible = isEntryDownloading && !entry.isCachedOffline) {
            FullscreenPlayerDownloadBanner(
                progress = downloadProgress,
                onCancel = { onAction(MainAction.CancelOfflineDownload(entry.id)) },
                modifier = Modifier.padding(horizontal = FULLSCREEN_PLAYER_HORIZONTAL_PADDING),
            )
        }

        BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxWidth()) {
            val artworkSpec = computePlayerArtworkSpec(maxWidth = maxWidth, maxHeight = maxHeight)
            Column(
                modifier =
                    Modifier.fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(
                            top = FULLSCREEN_PLAYER_BODY_TOP_PADDING,
                            bottom = FULLSCREEN_PLAYER_BODY_BOTTOM_PADDING,
                        ),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                FullscreenPlayerArtwork(
                    entry = entry,
                    isPlaying = playerState.isPlaying,
                    chapterArtworkUrl =
                        playerState.currentChapter?.imageUrl?.takeIf { it.isNotBlank() },
                    artworkSpec = artworkSpec,
                    onAction = onAction,
                )
                Spacer(modifier = Modifier.height(FULLSCREEN_PLAYER_ARTWORK_META_GAP))
                Column(
                    modifier =
                        Modifier.padding(horizontal = FULLSCREEN_PLAYER_HORIZONTAL_PADDING)
                            .widthIn(max = FULLSCREEN_PLAYER_CONTROLS_MAX_WIDTH)
                            .fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(FULLSCREEN_PLAYER_CONTROLS_SPACING),
                ) {
                    FullscreenPlayerMetadata(
                        entry = entry,
                        mediaCategory = playerState.mediaCategory,
                        currentChapter = playerState.currentChapter,
                        onAction = onAction,
                    )
                    PlayerScrubberSection(
                        playerState = playerState,
                        onAction = onAction,
                    )
                    FullscreenPlayerTransportRow(
                        feed = feed,
                        playerState = playerState,
                        hasNextQueuedAudio = upNextAudioEntries.isNotEmpty(),
                        onAction = onAction,
                    )
                }
            }
        }

        Box(
            modifier =
                Modifier.padding(
                        start = FULLSCREEN_PLAYER_HORIZONTAL_PADDING,
                        end = FULLSCREEN_PLAYER_HORIZONTAL_PADDING,
                        top = FULLSCREEN_PLAYER_DRAWER_TOP_PADDING,
                    )
                    .widthIn(max = FULLSCREEN_PLAYER_CONTROLS_MAX_WIDTH)
                    .fillMaxWidth()
        ) {
            FullscreenPlayerDrawerBar(
                playerState = playerState,
                upNextCount = upNextAudioEntries.size,
                activeDrawerTab = effectiveDrawerTab,
                visibleTabs = visibleDrawerTabs,
                onSelectTab = { tab -> onAction(MainAction.SelectPlayerDrawerTab(tab)) },
            )
        }
    }

    if (isSpeedSheetOpen) {
        PlaybackSpeedAndPodcastSheet(
            feed = feed,
            playerState = playerState,
            onAction = onAction,
        )
    }

    if (effectiveDrawerTab != null) {
        PlayerContentDrawerSheet(
            entry = entry,
            playerState = playerState,
            upNextAudioEntries = upNextAudioEntries,
            activeTab = effectiveDrawerTab,
            visibleTabs = visibleDrawerTabs,
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    }

    if (pendingDownloadConfirm == CONFIRM_DELETE_DOWNLOAD) {
        val cleanTitle = stripInlineMathDelimiters(entry.title)
        PlayerConfirmDownloadDialog(
            title = "Delete local download?",
            body = "Remove the downloaded audio file for \"$cleanTitle\" from this device?",
            confirmLabel = "Delete",
            confirmTestTag = "player_confirm_delete_download_btn",
            onDismiss = { pendingDownloadConfirm = null },
            onConfirm = {
                pendingDownloadConfirm = null
                onAction(MainAction.ToggleOfflineCache(entry.id))
            },
        )
    } else if (pendingDownloadConfirm == CONFIRM_ARCHIVE_DOWNLOAD) {
        val cleanTitle = stripInlineMathDelimiters(entry.title)
        PlayerConfirmDownloadDialog(
            title = "Dismiss & delete download?",
            body = "Dismiss \"$cleanTitle\" and delete its downloaded audio file from this device?",
            confirmLabel = "Dismiss & Delete",
            confirmTestTag = "player_confirm_archive_delete_btn",
            onDismiss = { pendingDownloadConfirm = null },
            onConfirm = {
                pendingDownloadConfirm = null
                onAction(MainAction.CloseFullscreenPlayer)
                onAction(MainAction.ToggleArchive(entry))
            },
        )
    }
}

private const val CONFIRM_DELETE_DOWNLOAD = "delete_download"
private const val CONFIRM_ARCHIVE_DOWNLOAD = "archive_download"

@Composable
private fun PlayerConfirmDownloadDialog(
    title: String,
    body: String,
    confirmLabel: String,
    confirmTestTag: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val colors = LocalRocheColors.current
    RocheAlertDialog(
        title = title,
        onDismissRequest = onDismiss,
        text = { Text(text = body, color = colors.textSecondary) },
        confirmButton = {
            TextButton(onClick = onConfirm, modifier = Modifier.testTag(confirmTestTag)) {
                Text(confirmLabel, color = colors.accentIndianRed)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = colors.textSecondary) }
        },
    )
}

@Composable
private fun FullscreenPlayerTopBar(
    entry: InboxEntry,
    playerState: PodcastPlayerState,
    isEntryDownloading: Boolean,
    downloadProgress: OfflineDownloadProgress?,
    castDeviceName: String?,
    onAction: (MainAction) -> Unit,
    onRequestDeleteDownload: () -> Unit,
    onRequestArchiveDeleteDownload: () -> Unit,
    onShareEntry: (InboxEntry) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val isCasting = !castDeviceName.isNullOrBlank()
    val isMusic = playerState.mediaCategory == AudioMediaCategory.MUSIC
    val copy = resolvePlayerCopyLabels(playerState.mediaCategory)

    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RocheIconActionButton(
            contentDescription = "Collapse player",
            outlined = false,
            onClick = { onAction(MainAction.CloseFullscreenPlayer) },
            modifier = Modifier.testTag("player_collapse_btn"),
        ) {
            ChevronDownIcon(tint = colors.textSecondary, size = 19.dp)
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (isMusic) 0.dp else 2.dp),
        ) {
            RocheIconActionButton(
                contentDescription =
                    if (isCasting) "Casting to $castDeviceName" else copy.castActionDescription,
                outlined = false,
                onClick = { onAction(MainAction.OpenCastPicker) },
                modifier = Modifier.testTag("player_cast_btn"),
            ) {
                CastIcon(
                    tint = if (isCasting) colors.accentBlue else colors.textSecondary,
                    isConnected = isCasting,
                    size = 18.dp,
                )
            }

            RocheStarActionButton(
                isStarred = entry.isFavorite,
                noun = copy.starNoun,
                iconSize = 17.dp,
                onClick = { onAction(MainAction.ToggleStar(entry.id)) },
                modifier = Modifier.testTag("player_star_btn"),
            )

            if (isMusic) {
                MusicTopBarSpeedButton(
                    playbackSpeed = playerState.playbackSpeed,
                    onClick = { onAction(MainAction.SetPlayerSpeedSheetOpen(true)) },
                )
            }

            PlayerSleepTimerMenuButton(
                playerState = playerState,
                onSelectMode = { mode -> onAction(MainAction.SetSleepTimerMode(mode)) },
            )

            PlayerOverflowMenuButton(
                entry = entry,
                playerState = playerState,
                isEntryDownloading = isEntryDownloading,
                downloadProgress = downloadProgress,
                onAction = onAction,
                onRequestDeleteDownload = onRequestDeleteDownload,
                onRequestArchiveDeleteDownload = onRequestArchiveDeleteDownload,
                onShareEntry = onShareEntry,
                onOpenExternalUrl = onOpenExternalUrl,
            )
        }
    }
}

@Composable
private fun MusicTopBarSpeedButton(
    playbackSpeed: Float,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val speedLabel = formatPlaybackSpeedLabel(playbackSpeed)
    val showSpeedBadge = isNonDefaultPlaybackSpeed(playbackSpeed)
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                .clip(RocheShapes.Small)
                .clickable(onClick = onClick)
                .semantics {
                    role = Role.Button
                    contentDescription = "Playback speed $speedLabel"
                }
                .padding(horizontal = if (showSpeedBadge) 8.dp else 6.dp)
                .testTag("player_speed_btn"),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.clearAndSetSemantics {},
        ) {
            if (showSpeedBadge) {
                Text(
                    text = speedLabel,
                    color = colors.accentBlue,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Clip,
                )
            } else {
                SpeedometerIcon(tint = colors.textSecondary, size = 17.dp)
            }
        }
    }
}

@Composable
private fun FullscreenCastBanner(
    deviceName: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .minimumInteractiveComponentSize()
                .clip(RocheShapes.Pill)
                .clickable(onClick = onClick)
                .semantics { role = Role.Button }
                .testTag("player_casting_banner"),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier =
                Modifier.clip(RocheShapes.Pill)
                    .background(colors.accentBlue.copy(alpha = 0.14f))
                    .border(1.dp, colors.accentBlue.copy(alpha = 0.45f), RocheShapes.Pill)
                    .padding(horizontal = 12.dp, vertical = 5.dp),
        ) {
            CastIcon(tint = colors.accentBlue, isConnected = true, size = 14.dp)
            Text(
                text = "Casting to $deviceName",
                color = colors.accentBlue,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun PlayerSleepTimerMenuButton(
    playerState: PodcastPlayerState,
    onSelectMode: (SleepTimerMode) -> Unit,
) {
    val colors = LocalRocheColors.current
    val copy = resolvePlayerCopyLabels(playerState.mediaCategory)
    var showSleepMenu by rememberSaveable { mutableStateOf(false) }
    val badgeLabel = resolveSleepTimerBadge(playerState)
    val activeMode = playerState.sleepTimerMode
    val activeMins = playerState.sleepTimerRemainingMinutes

    Box {
        RocheIconActionButton(
            contentDescription = resolveSleepTimerDescription(playerState),
            outlined = false,
            onClick = { showSleepMenu = true },
            modifier = Modifier.testTag("player_sleep_btn"),
        ) {
            if (badgeLabel != null) {
                Text(
                    text = badgeLabel,
                    color = colors.accentBlue,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                )
            } else {
                MoonSleepIcon(tint = colors.textSecondary, size = 17.dp)
            }
        }
        RocheDropdownMenu(
            expanded = showSleepMenu,
            onDismissRequest = { showSleepMenu = false },
        ) {
            RocheSelectMenuItem(
                label = "Sleep timer off",
                selected = activeMode == SleepTimerMode.Off,
                onClick = {
                    showSleepMenu = false
                    onSelectMode(SleepTimerMode.Off)
                },
            )
            listOf(15, 30, 45, 60).forEach { mins ->
                RocheSelectMenuItem(
                    label = "$mins minutes",
                    selected = activeMode is SleepTimerMode.Countdown && activeMins == mins,
                    onClick = {
                        showSleepMenu = false
                        onSelectMode(SleepTimerMode.Countdown(mins * 60))
                    },
                )
            }
            if (playerState.chapters.isNotEmpty()) {
                RocheSelectMenuItem(
                    label = "End of chapter",
                    selected = activeMode == SleepTimerMode.EndOfChapter,
                    onClick = {
                        showSleepMenu = false
                        onSelectMode(SleepTimerMode.EndOfChapter)
                    },
                )
            }
            RocheSelectMenuItem(
                label = copy.sleepTimerEndOfItemLabel,
                selected = activeMode == SleepTimerMode.EndOfEpisode,
                onClick = {
                    showSleepMenu = false
                    onSelectMode(SleepTimerMode.EndOfEpisode)
                },
            )
        }
    }
}

@Composable
private fun PlayerOverflowMenuButton(
    entry: InboxEntry,
    playerState: PodcastPlayerState,
    isEntryDownloading: Boolean,
    downloadProgress: OfflineDownloadProgress?,
    onAction: (MainAction) -> Unit,
    onRequestDeleteDownload: () -> Unit,
    onRequestArchiveDeleteDownload: () -> Unit,
    onShareEntry: (InboxEntry) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val colors = LocalRocheColors.current
    val copy = resolvePlayerCopyLabels(playerState.mediaCategory)
    var showOverflowMenu by rememberSaveable { mutableStateOf(false) }

    Box {
        RocheIconActionButton(
            contentDescription = "More player options",
            outlined = false,
            onClick = { showOverflowMenu = true },
            modifier = Modifier.testTag("player_overflow_btn"),
        ) {
            MoreDotsIcon(tint = colors.textSecondary, size = 17.dp)
        }
        RocheDropdownMenu(
            expanded = showOverflowMenu,
            onDismissRequest = { showOverflowMenu = false },
        ) {
            if (!entry.isCachedOffline) {
                val downloadLabel =
                    if (isEntryDownloading) {
                        "Cancel Download (${formatCompactDownloadActionLabel(downloadProgress)})"
                    } else {
                        copy.downloadLabel
                    }
                DropdownMenuItem(
                    text = {
                        Text(
                            text = downloadLabel,
                            color =
                                if (isEntryDownloading) {
                                    colors.accentBlue
                                } else {
                                    colors.textPrimary
                                },
                        )
                    },
                    onClick = {
                        showOverflowMenu = false
                        val action =
                            if (isEntryDownloading) {
                                MainAction.CancelOfflineDownload(entry.id)
                            } else {
                                MainAction.ToggleOfflineCache(entry.id)
                            }
                        onAction(action)
                    },
                    modifier = Modifier.testTag("player_download_btn"),
                )
            } else {
                DropdownMenuItem(
                    text = { Text("Delete Download", color = colors.accentIndianRed) },
                    onClick = {
                        showOverflowMenu = false
                        onRequestDeleteDownload()
                    },
                    modifier = Modifier.testTag("player_delete_download_btn"),
                )
            }
            DropdownMenuItem(
                text = { Text(copy.openInReaderLabel) },
                onClick = {
                    showOverflowMenu = false
                    onAction(
                        MainAction.OpenReader(
                            entryId = entry.id,
                            forceArticleView = true,
                            exactEdition = true,
                        )
                    )
                },
                modifier = Modifier.testTag("player_open_reader_btn"),
            )
            if (entry.feedId != null) {
                DropdownMenuItem(
                    text = { Text(copy.openFeedLabel(entry.feedTitle)) },
                    onClick = {
                        showOverflowMenu = false
                        onAction(MainAction.CloseFullscreenPlayer)
                        onAction(MainAction.FilterByFeed(entry.feedId))
                    },
                )
            }
            if (entry.isFinished) {
                DropdownMenuItem(
                    text = { Text("Undo Finished") },
                    onClick = {
                        showOverflowMenu = false
                        onAction(MainAction.UnfinishFeedEntry(entry.id))
                    },
                )
            } else {
                DropdownMenuItem(
                    text = { Text("✓ Mark Finished", color = colors.accentVerdigris) },
                    onClick = {
                        showOverflowMenu = false
                        onAction(MainAction.CloseFullscreenPlayer)
                        onAction(
                            MainAction.MarkFeedEntryFinished(
                                entryId = entry.id,
                                rankImmediately = false,
                            )
                        )
                    },
                )
                DropdownMenuItem(
                    text = { Text(copy.finishAndRankLabel) },
                    onClick = {
                        showOverflowMenu = false
                        onAction(MainAction.CloseFullscreenPlayer)
                        onAction(
                            MainAction.MarkFeedEntryFinished(
                                entryId = entry.id,
                                rankImmediately = true,
                            )
                        )
                    },
                )
            }
            DropdownMenuItem(
                text = { Text(copy.visitWebsiteLabel) },
                onClick = {
                    showOverflowMenu = false
                    onOpenExternalUrl(entry.url)
                },
            )
            DropdownMenuItem(
                text = { Text(copy.shareLabel) },
                onClick = {
                    showOverflowMenu = false
                    onShareEntry(entry)
                },
                modifier = Modifier.testTag("player_share_btn"),
            )
            DropdownMenuItem(
                text = { Text("Share at ${playerState.formattedElapsed}…") },
                onClick = {
                    showOverflowMenu = false
                    onShareEntry(
                        entry.copy(
                            title =
                                "${stripInlineMathDelimiters(entry.title)} (at ${playerState.formattedElapsed})"
                        )
                    )
                },
            )
            DropdownMenuItem(
                text = { Text("Stop & Dismiss Player") },
                onClick = {
                    showOverflowMenu = false
                    onAction(MainAction.DismissMiniPlayer)
                },
                modifier = Modifier.testTag("player_dismiss_btn"),
            )
            DropdownMenuItem(
                text = {
                    Text(
                        text =
                            when {
                                entry.isDismissed -> "Mark New"
                                entry.isCachedOffline -> "Dismiss & Delete Download"
                                else -> copy.dismissLabel
                            },
                        color =
                            if (entry.isDismissed) {
                                colors.textPrimary
                            } else {
                                colors.accentIndianRed
                            },
                    )
                },
                onClick = {
                    showOverflowMenu = false
                    if (!entry.isDismissed && entry.isCachedOffline) {
                        onRequestArchiveDeleteDownload()
                    } else {
                        if (!entry.isDismissed) {
                            onAction(MainAction.CloseFullscreenPlayer)
                        }
                        onAction(MainAction.ToggleArchive(entry))
                    }
                },
            )
        }
    }
}

@Composable
private fun FullscreenPlayerArtwork(
    entry: InboxEntry,
    isPlaying: Boolean,
    chapterArtworkUrl: String?,
    artworkSpec: PlayerArtworkSpec,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    val sizeModifier =
        if (artworkSpec.isFullBleed) {
            Modifier.fillMaxWidth().aspectRatio(1f)
        } else {
            Modifier.size(artworkSpec.size)
        }

    PodcastArtworkBox(
        entry = entry,
        modifier =
            sizeModifier
                .clickable { onAction(MainAction.TogglePlayPause) }
                .semantics {
                    role = Role.Button
                    contentDescription =
                        if (isPlaying) {
                            "Album artwork (Tap to pause)"
                        } else {
                            "Album artwork (Tap to play)"
                        }
                }
                .testTag("player_album_artwork"),
        cornerRadius = 0.dp,
        artworkOverrideUrl = chapterArtworkUrl,
        targetSizePx = FULLSCREEN_ARTWORK_TARGET_PX,
        filterQuality = FilterQuality.High,
        showBorder = false,
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.align(Alignment.BottomEnd)
                    .padding(FULLSCREEN_ARTWORK_BADGE_PADDING)
                    .size(FULLSCREEN_ARTWORK_BADGE_SIZE)
                    .clip(CircleShape)
                    .background(FULLSCREEN_ARTWORK_BADGE_SCRIM)
                    .border(1.dp, colors.border, CircleShape),
        ) {
            PlayPauseIcon(
                isPlaying = isPlaying,
                tint = Color.White,
                size = FULLSCREEN_ARTWORK_BADGE_ICON_SIZE,
            )
        }
    }
}

@Composable
private fun FullscreenPlayerMetadata(
    entry: InboxEntry,
    mediaCategory: AudioMediaCategory,
    currentChapter: PodcastChapter?,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    val headlineFamily = currentHeadlineFontFamily()

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.minimumInteractiveComponentSize()
                    .clip(RocheShapes.Small)
                    .clickable(enabled = entry.feedId != null) {
                        entry.feedId?.let { fid ->
                            onAction(MainAction.CloseFullscreenPlayer)
                            onAction(MainAction.FilterByFeed(fid))
                        }
                    }
                    .padding(horizontal = 8.dp, vertical = 2.dp),
        ) {
            Text(
                text =
                    remember(entry.feedId, entry.feedTitle, entry.author, mediaCategory) {
                        resolvePlayerSubtitle(
                            feedId = entry.feedId,
                            feedTitle = entry.feedTitle,
                            author = entry.author,
                            mediaCategory = mediaCategory,
                        )
                    },
                color = colors.accentBlue,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Spacer(modifier = Modifier.height(2.dp))

        Text(
            text = remember(entry.title) { formatInlineMathAnnotated(entry.title) },
            color = colors.textPrimary,
            fontFamily = headlineFamily,
            fontSize = 20.sp,
            lineHeight = 26.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        )

        if (currentChapter != null) {
            Spacer(modifier = Modifier.height(8.dp))
            Box(
                contentAlignment = Alignment.Center,
                modifier =
                    Modifier.minimumInteractiveComponentSize()
                        .clip(RocheShapes.Control)
                        .background(colors.surface)
                        .border(1.dp, colors.border, RocheShapes.Control)
                        .clickable {
                            onAction(MainAction.SelectPlayerDrawerTab(PlayerDrawerTab.CHAPTERS))
                        }
                        .padding(horizontal = 12.dp, vertical = 5.dp)
                        .testTag("player_chapter_pill"),
            ) {
                val cleanChapterTitle =
                    remember(currentChapter.title) {
                        stripInlineMathDelimiters(currentChapter.title)
                    }
                Text(
                    text = "Ch. ${currentChapter.index} · $cleanChapterTitle ›",
                    color = colors.textSecondary,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun PlayerScrubberSection(
    playerState: PodcastPlayerState,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    var previewFraction by remember(playerState.currentEntryId) { mutableStateOf<Float?>(null) }
    val previewState =
        previewFraction?.let { frac ->
            val previewPosMs =
                (playerState.durationMs * frac.coerceIn(0f, 1f))
                    .roundToLong()
                    .coerceIn(0L, playerState.durationMs.coerceAtLeast(0L))
            playerState.copy(positionMs = previewPosMs)
        } ?: playerState
    val speedContext =
        if (abs(previewState.playbackSpeed - 1.0f) > 0.01f) {
            " at ${formatPlaybackSpeedLabel(previewState.playbackSpeed)}"
        } else {
            ""
        }

    val scrubberStateDescription =
        if (previewState.durationMs > 0L) {
            "${previewState.formattedElapsed} elapsed, " +
                "${previewState.formattedRemainingDuration} remaining$speedContext"
        } else {
            "${previewState.formattedElapsed} elapsed$speedContext"
        }

    Column(modifier = Modifier.fillMaxWidth()) {
        RocheInteractiveSlider(
            fraction = playerState.progressFraction,
            resetKey = playerState.currentEntryId,
            onFractionChangeFinished = { fraction ->
                onAction(MainAction.SeekPlayerToFraction(fraction))
            },
            onDragPreviewChange = { previewFraction = it },
            contentDescription = "Playback position",
            stateDescription = scrubberStateDescription,
            modifier = Modifier.fillMaxWidth().testTag("player_scrubber_slider"),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = previewState.formattedElapsed,
                color = colors.textSecondary,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
            )
            Text(
                text = previewState.formattedRemaining,
                color = colors.textSecondary,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
            )
        }
    }
}

private val TRANSPORT_BUTTON_SIZE = 64.dp
private val TRANSPORT_COMPACT_BREAKPOINT = 60.dp
private val TRANSPORT_ICON_SIZE = 26.dp
private val TRANSPORT_ICON_COMPACT_SIZE = 22.dp
private val TRANSPORT_PLAY_ICON_SIZE = 28.dp
private val TRANSPORT_PLAY_ICON_COMPACT_SIZE = 24.dp

@Composable
private fun FullscreenPlayerTransportRow(
    feed: FeedItem?,
    playerState: PodcastPlayerState,
    hasNextQueuedAudio: Boolean,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    val isMusic = playerState.mediaCategory == AudioMediaCategory.MUSIC
    val copy = resolvePlayerCopyLabels(playerState.mediaCategory)
    val speedLabel = formatPlaybackSpeedLabel(playerState.playbackSpeed)
    val hasPodcastOverride = hasActivePodcastOverride(playerState.mediaCategory, feed)
    val iconTint = if (colors.isDark) Color.White else colors.textPrimary
    val skipTint = if (hasNextQueuedAudio) iconTint else colors.textMuted

    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val slotCount = if (isMusic) 3f else 5f
        val buttonSize = minOf(TRANSPORT_BUTTON_SIZE, maxWidth / slotCount)
        val isCompact = buttonSize < TRANSPORT_COMPACT_BREAKPOINT
        val iconSize = if (isCompact) TRANSPORT_ICON_COMPACT_SIZE else TRANSPORT_ICON_SIZE
        val playIconSize =
            if (isCompact) TRANSPORT_PLAY_ICON_COMPACT_SIZE else TRANSPORT_PLAY_ICON_SIZE
        val iconTopInset = ((buttonSize - iconSize) / 2).coerceAtLeast(0.dp)

        if (isMusic) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.Top,
            ) {
                FullscreenPlayerTransportAction(
                    contentDescription = copy.restartActionDescription,
                    buttonSize = buttonSize,
                    iconTopInset = iconTopInset,
                    onClick = { onAction(MainAction.SeekPlayerToMs(0L)) },
                    modifier = Modifier.testTag("player_restart_btn"),
                    icon = { SkipPreviousIcon(tint = iconTint, size = iconSize) },
                    caption = null,
                )

                FullscreenPlayerPlayButton(
                    isPlaying = playerState.isPlaying,
                    isBuffering = playerState.isBuffering,
                    buttonSize = buttonSize,
                    iconSize = playIconSize,
                    onClick = { onAction(MainAction.TogglePlayPause) },
                )

                FullscreenPlayerTransportAction(
                    contentDescription = copy.skipNextActionDescription,
                    stateDescriptionText =
                        if (!hasNextQueuedAudio) UP_NEXT_EMPTY_STATE_DESCRIPTION else null,
                    buttonSize = buttonSize,
                    iconTopInset = iconTopInset,
                    onClick = { onAction(MainAction.SkipToNextQueuedAudio) },
                    modifier = Modifier.testTag("player_skip_next_btn"),
                    icon = { SkipNextIcon(tint = skipTint, size = iconSize) },
                    caption = null,
                )
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.Top,
            ) {
                Box(contentAlignment = Alignment.TopCenter, modifier = Modifier.weight(1f)) {
                    FullscreenPlayerTransportAction(
                        contentDescription = "Playback speed $speedLabel",
                        stateDescriptionText =
                            if (hasPodcastOverride) "Podcast override active" else null,
                        buttonSize = buttonSize,
                        iconTopInset = iconTopInset,
                        onClick = { onAction(MainAction.SetPlayerSpeedSheetOpen(true)) },
                        modifier = Modifier.testTag("player_speed_btn"),
                        icon = { SpeedometerIcon(tint = iconTint, size = iconSize) },
                        caption = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                                modifier = Modifier.clearAndSetSemantics {},
                            ) {
                                Text(
                                    text = speedLabel,
                                    color =
                                        if (hasPodcastOverride) {
                                            colors.accentBlue
                                        } else {
                                            colors.textMuted
                                        },
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                    lineHeight = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                if (hasPodcastOverride) {
                                    Box(
                                        modifier =
                                            Modifier.size(4.dp)
                                                .clip(CircleShape)
                                                .background(colors.accentBlue)
                                                .testTag("player_speed_override_dot")
                                    )
                                }
                            }
                        },
                    )
                }

                Box(contentAlignment = Alignment.TopCenter, modifier = Modifier.weight(1f)) {
                    FullscreenPlayerTransportAction(
                        contentDescription = "Rewind 15 seconds",
                        buttonSize = buttonSize,
                        iconTopInset = iconTopInset,
                        onClick = { onAction(MainAction.SkipPlayerBySeconds(-15)) },
                        modifier = Modifier.testTag("player_rewind_btn"),
                        icon = { RewindIcon(tint = iconTint, size = iconSize) },
                        caption = { TransportSubtleCaption(text = "15") },
                    )
                }

                Box(contentAlignment = Alignment.TopCenter, modifier = Modifier.weight(1f)) {
                    FullscreenPlayerPlayButton(
                        isPlaying = playerState.isPlaying,
                        isBuffering = playerState.isBuffering,
                        buttonSize = buttonSize,
                        iconSize = playIconSize,
                        onClick = { onAction(MainAction.TogglePlayPause) },
                    )
                }

                Box(contentAlignment = Alignment.TopCenter, modifier = Modifier.weight(1f)) {
                    FullscreenPlayerTransportAction(
                        contentDescription = "Fast-forward 30 seconds",
                        buttonSize = buttonSize,
                        iconTopInset = iconTopInset,
                        onClick = { onAction(MainAction.SkipPlayerBySeconds(30)) },
                        modifier = Modifier.testTag("player_ff_btn"),
                        icon = { FastForwardIcon(tint = iconTint, size = iconSize) },
                        caption = { TransportSubtleCaption(text = "30") },
                    )
                }

                Box(contentAlignment = Alignment.TopCenter, modifier = Modifier.weight(1f)) {
                    FullscreenPlayerTransportAction(
                        contentDescription = copy.skipNextActionDescription,
                        stateDescriptionText =
                            if (!hasNextQueuedAudio) UP_NEXT_EMPTY_STATE_DESCRIPTION else null,
                        buttonSize = buttonSize,
                        iconTopInset = iconTopInset,
                        onClick = { onAction(MainAction.SkipToNextQueuedAudio) },
                        modifier = Modifier.testTag("player_skip_next_btn"),
                        icon = { SkipNextIcon(tint = skipTint, size = iconSize) },
                        caption = null,
                    )
                }
            }
        }
    }
}

@Composable
private fun FullscreenPlayerTransportAction(
    contentDescription: String,
    buttonSize: Dp,
    iconTopInset: Dp,
    onClick: () -> Unit,
    icon: @Composable () -> Unit,
    caption: (@Composable () -> Unit)?,
    modifier: Modifier = Modifier,
    stateDescriptionText: String? = null,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier =
            modifier
                .widthIn(min = buttonSize)
                .heightIn(min = buttonSize)
                .clip(RocheShapes.Card)
                .clickable(onClick = onClick)
                .semantics {
                    role = Role.Button
                    this.contentDescription = contentDescription
                    if (stateDescriptionText != null) {
                        stateDescription = stateDescriptionText
                    }
                }
                .padding(bottom = 4.dp),
    ) {
        Spacer(modifier = Modifier.height(iconTopInset))
        icon()
        if (caption != null) {
            Spacer(modifier = Modifier.height(4.dp))
            caption()
        }
    }
}

@Composable
private fun TransportSubtleCaption(text: String) {
    val colors = LocalRocheColors.current
    Text(
        text = text,
        color = colors.textMuted,
        fontFamily = FontFamily.Monospace,
        fontSize = 10.sp,
        lineHeight = 12.sp,
        maxLines = 1,
        modifier = Modifier.clearAndSetSemantics {},
    )
}

@Composable
private fun FullscreenPlayerPlayButton(
    isPlaying: Boolean,
    isBuffering: Boolean,
    buttonSize: Dp,
    iconSize: Dp,
    onClick: () -> Unit,
) {
    val colors = LocalRocheColors.current
    val haptic = LocalHapticFeedback.current
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.size(buttonSize)
                .clip(CircleShape)
                .background(colors.accentBlueFilled)
                .clickable {
                    haptic.performHapticFeedback(HapticFeedbackType.ContextClick)
                    onClick()
                }
                .semantics {
                    role = Role.Button
                    contentDescription =
                        when {
                            isBuffering -> "Buffering"
                            isPlaying -> "Pause"
                            else -> "Play"
                        }
                }
                .testTag("player_play_pause_btn"),
    ) {
        if (isBuffering) {
            CircularProgressIndicator(
                color = Color.White,
                strokeWidth = 3.dp,
                modifier = Modifier.size(iconSize),
            )
        } else {
            PlayPauseIcon(
                isPlaying = isPlaying,
                tint = Color.White,
                size = iconSize,
            )
        }
    }
}

@Composable
internal fun FullscreenPlayerDrawerBar(
    playerState: PodcastPlayerState,
    upNextCount: Int,
    activeDrawerTab: PlayerDrawerTab?,
    onSelectTab: (PlayerDrawerTab) -> Unit,
    visibleTabs: List<PlayerDrawerTab> =
        resolveVisiblePlayerDrawerTabs(
            mediaCategory = playerState.mediaCategory,
            chapterCount = playerState.chapters.size,
            hasNotes = true,
        ),
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Control
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .clip(shape)
                .background(colors.surface)
                .border(1.dp, colors.border, shape)
                .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        visibleTabs.forEach { tab ->
            val tabTag =
                when (tab) {
                    PlayerDrawerTab.SHOW_NOTES -> "player_drawer_shownotes"
                    PlayerDrawerTab.CHAPTERS -> "player_drawer_chapters"
                    PlayerDrawerTab.UP_NEXT -> "player_drawer_up_next"
                }
            PlayerDrawerSegmentTab(
                label =
                    formatPlayerDrawerTabLabel(
                        tab = tab,
                        mediaCategory = playerState.mediaCategory,
                        chapterCount = playerState.chapters.size,
                        upNextCount = upNextCount,
                    ),
                selected = activeDrawerTab == tab,
                onClick = { onSelectTab(tab) },
                modifier = Modifier.weight(1f).testTag(tabTag),
            )
        }
    }
}

@Composable
private fun PlayerDrawerSegmentTab(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Small
    val bg = if (selected) colors.accentBlue.copy(alpha = 0.16f) else Color.Transparent
    val fg = if (selected) colors.accentBlue else colors.textSecondary
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .minimumInteractiveComponentSize()
                .clip(shape)
                .clickable(onClick = onClick)
                .semantics {
                    role = Role.Tab
                    this.selected = selected
                },
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.fillMaxWidth()
                    .heightIn(min = 34.dp)
                    .clip(shape)
                    .background(bg)
                    .padding(horizontal = 6.dp, vertical = 6.dp),
        ) {
            Text(
                text = label,
                color = fg,
                fontSize = 12.sp,
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
