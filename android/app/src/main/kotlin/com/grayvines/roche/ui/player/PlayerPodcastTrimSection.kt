package com.grayvines.roche.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.MAX_PODCAST_SKIP_SECONDS
import com.grayvines.roche.model.VolumeBoost
import com.grayvines.roche.model.podcastSettings
import com.grayvines.roche.playback.PodcastPlayerState
import com.grayvines.roche.playback.formatPlaybackClock
import com.grayvines.roche.ui.components.HeaderActionButton
import com.grayvines.roche.ui.components.RocheSegmentedOption
import com.grayvines.roche.ui.components.RocheSegmentedTrack
import com.grayvines.roche.ui.components.SettingToggleRow
import com.grayvines.roche.ui.components.VolumeBoostStrip
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes

private const val MS_PER_SECOND = 1_000L

internal data class OneTapTrimPreview(
    val introSecs: Int,
    val canSetIntro: Boolean,
    val outroSecs: Int,
    val canSetOutro: Boolean,
    val outroDisabledHint: String?,
)

internal fun computeOneTapTrimPreview(positionMs: Long, durationMs: Long): OneTapTrimPreview {
    val clampedIntro =
        (positionMs.coerceAtLeast(0L) / MS_PER_SECOND)
            .coerceIn(0L, MAX_PODCAST_SKIP_SECONDS.toLong())
            .toInt()
    val rawRemainingSecs =
        if (durationMs > 0L) (durationMs - positionMs).coerceAtLeast(0L) / MS_PER_SECOND else 0L
    val canSetOutro = durationMs > 0L && rawRemainingSecs in 1L..MAX_PODCAST_SKIP_SECONDS.toLong()
    val clampedOutro = rawRemainingSecs.coerceIn(0L, MAX_PODCAST_SKIP_SECONDS.toLong()).toInt()
    val outroHint =
        when {
            canSetOutro -> null
            durationMs <= 0L -> "Outro trim unlocks once duration loads"
            rawRemainingSecs <= 0L -> "Seek before the end to set outro trim"
            else -> "Outro trim supports up to 1h remaining"
        }
    return OneTapTrimPreview(
        introSecs = clampedIntro,
        canSetIntro = clampedIntro > 0,
        outroSecs = clampedOutro,
        canSetOutro = canSetOutro,
        outroDisabledHint = outroHint,
    )
}

internal fun formatTrimSecondsLabel(seconds: Int): String {
    val safe = seconds.coerceAtLeast(0)
    return if (safe == 0) "0s" else formatPlaybackClock(safe.toLong() * MS_PER_SECOND)
}

@Composable
internal fun PlayerSkipSilenceSection(
    feed: FeedItem?,
    playerState: PodcastPlayerState,
    onAction: (MainAction) -> Unit,
) {
    if (feed == null) {
        SettingToggleRow(
            title = "Skip Silence",
            subtitle = "Global default · Shorten long silent pauses during podcast playback",
            checked = playerState.skipSilenceEnabled,
            onCheckedChange = { enabled -> onAction(MainAction.SetSkipSilence(enabled)) },
        )
        return
    }
    val colors = LocalRocheColors.current
    val globalStateLabel = if (playerState.globalSkipSilenceEnabled) "On" else "Off"
    val scopeSubtitle =
        when (feed.skipSilence) {
            null -> "Using global default ($globalStateLabel)"
            true -> "Podcast override · On"
            false -> "Podcast override · Off"
        }
    Column(
        modifier = Modifier.fillMaxWidth().testTag("player_skip_silence_section"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "SKIP SILENCE",
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = scopeSubtitle,
                color = if (feed.skipSilence != null) colors.accentBlue else colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                modifier = Modifier.testTag("player_skip_silence_override_label"),
            )
        }
        PlayerSkipSilenceSegmentedTrack(
            feed = feed,
            globalStateLabel = globalStateLabel,
            onAction = onAction,
        )
    }
}

@Composable
private fun PlayerSkipSilenceSegmentedTrack(
    feed: FeedItem,
    globalStateLabel: String,
    onAction: (MainAction) -> Unit,
) {
    val applyChoice: (Boolean?, String) -> Unit = { value, msg ->
        onAction(
            MainAction.UpdatePodcastFeedSettings(
                feedId = feed.id,
                settings = feed.podcastSettings.copy(skipSilence = value),
                statusMessage = msg,
            )
        )
    }
    val cleanFeedTitle = remember(feed.title) { stripInlineMathDelimiters(feed.title) }
    RocheSegmentedTrack(modifier = Modifier.fillMaxWidth()) {
        RocheSegmentedOption(
            label = "Global ($globalStateLabel)",
            selected = feed.skipSilence == null,
            onClick = { applyChoice(null, "Using global skip silence for $cleanFeedTitle") },
            modifier = Modifier.weight(1f).testTag("player_skip_silence_global"),
        )
        RocheSegmentedOption(
            label = "Off",
            selected = feed.skipSilence == false,
            onClick = { applyChoice(false, "Skip silence off for $cleanFeedTitle") },
            modifier = Modifier.weight(1f).testTag("player_skip_silence_off"),
        )
        RocheSegmentedOption(
            label = "On",
            selected = feed.skipSilence == true,
            onClick = { applyChoice(true, "Skip silence on for $cleanFeedTitle") },
            modifier = Modifier.weight(1f).testTag("player_skip_silence_on"),
        )
    }
}

@Composable
internal fun PlayerVolumeBoostSection(
    feed: FeedItem?,
    playerState: PodcastPlayerState,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    val globalBoost = playerState.globalVolumeBoost
    val scopeSubtitle =
        when {
            feed == null -> "Global default · ${playerState.volumeBoost.label}"
            feed.volumeBoost == null -> "Using global default (${globalBoost.label})"
            else -> "Podcast override · ${feed.volumeBoost.label}"
        }
    val hasOverride = feed?.volumeBoost != null
    Column(
        modifier = Modifier.fillMaxWidth().testTag("player_volume_boost_section"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "VOLUME BOOST",
                color = colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = scopeSubtitle,
                color = if (hasOverride) colors.accentBlue else colors.textMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                modifier = Modifier.testTag("player_volume_boost_override_label"),
            )
        }
        if (feed == null) {
            VolumeBoostStrip(
                selectedBoost = playerState.volumeBoost,
                onSelectBoost = { preset -> onAction(MainAction.SetDefaultVolumeBoost(preset)) },
                chipTestTagPrefix = "player_volume_boost_",
            )
        } else {
            PlayerFeedVolumeBoostStrip(
                feed = feed,
                globalBoost = globalBoost,
                onAction = onAction,
            )
        }
    }
}

@Composable
private fun PlayerFeedVolumeBoostStrip(
    feed: FeedItem,
    globalBoost: VolumeBoost,
    onAction: (MainAction) -> Unit,
) {
    val cleanFeedTitle = remember(feed.title) { stripInlineMathDelimiters(feed.title) }
    val applyChoice: (VolumeBoost?, String) -> Unit = { value, msg ->
        onAction(
            MainAction.UpdatePodcastFeedSettings(
                feedId = feed.id,
                settings = feed.podcastSettings.copy(volumeBoost = value),
                statusMessage = msg,
            )
        )
    }
    VolumeBoostStrip(
        selectedBoost = feed.volumeBoost,
        defaultChipLabel = "Default (${globalBoost.label})",
        onSelectDefault = {
            applyChoice(null, "Using default volume boost for $cleanFeedTitle")
        },
        onSelectBoost = { preset ->
            applyChoice(preset, "Volume boost: ${preset.label} for $cleanFeedTitle")
        },
        chipTestTagPrefix = "player_volume_boost_",
    )
}

@Composable
internal fun PlayerPodcastTrimSection(
    feed: FeedItem,
    playerState: PodcastPlayerState,
    onAction: (MainAction) -> Unit,
) {
    val colors = LocalRocheColors.current
    val preview =
        computeOneTapTrimPreview(
            positionMs = playerState.positionMs,
            durationMs = playerState.durationMs,
        )
    val hasActiveTrim = feed.skipIntroSecs > 0 || feed.skipEndingSecs > 0
    Column(
        modifier = Modifier.fillMaxWidth().testTag("player_trim_section"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PlayerPodcastTrimHeader(
            feed = feed,
            hasActiveTrim = hasActiveTrim,
            onReset = {
                onAction(
                    MainAction.UpdatePodcastFeedSettings(
                        feedId = feed.id,
                        settings = feed.podcastSettings.copy(skipIntroSecs = 0, skipEndingSecs = 0),
                        statusMessage =
                            "Reset intro & outro trim for ${stripInlineMathDelimiters(feed.title)}",
                    )
                )
            },
        )
        Text(
            text =
                "Intro: ${formatTrimSecondsLabel(feed.skipIntroSecs)} · " +
                    "Outro: ${formatTrimSecondsLabel(feed.skipEndingSecs)}",
            color = colors.textSecondary,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            modifier = Modifier.testTag("player_trim_summary"),
        )
        PlayerPodcastTrimButtons(feed = feed, preview = preview, onAction = onAction)
        if (preview.outroDisabledHint != null) {
            Text(
                text = preview.outroDisabledHint,
                color = colors.textMuted,
                fontSize = 11.5.sp,
                modifier = Modifier.testTag("player_trim_outro_hint"),
            )
        }
    }
}

@Composable
private fun PlayerPodcastTrimHeader(
    feed: FeedItem,
    hasActiveTrim: Boolean,
    onReset: () -> Unit,
) {
    val colors = LocalRocheColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "INTRO & OUTRO TRIM",
            color = colors.textMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.semantics { heading() },
        )
        if (hasActiveTrim) {
            HeaderActionButton(
                label = "Reset",
                contentDescription =
                    "Reset intro and outro trim for ${stripInlineMathDelimiters(feed.title)}",
                onClick = onReset,
                modifier = Modifier.testTag("player_trim_reset_btn"),
            )
        }
    }
}

@Composable
private fun PlayerPodcastTrimButtons(
    feed: FeedItem,
    preview: OneTapTrimPreview,
    onAction: (MainAction) -> Unit,
) {
    val introLabel = formatTrimSecondsLabel(preview.introSecs)
    val outroLabel = formatTrimSecondsLabel(preview.outroSecs)
    val introDisplay = if (preview.canSetIntro) introLabel else "—"
    val outroDisplay = if (preview.canSetOutro) outroLabel else "—"
    val cleanFeedTitle = remember(feed.title) { stripInlineMathDelimiters(feed.title) }
    val introDescription =
        if (preview.canSetIntro) {
            "Set skip intro for $cleanFeedTitle to $introLabel"
        } else {
            "Set skip intro unavailable: seek past 0:00 to set intro trim"
        }
    val outroDescription =
        if (preview.canSetOutro) {
            "Set skip outro for $cleanFeedTitle to $outroLabel"
        } else {
            "Set skip outro unavailable: ${preview.outroDisabledHint.orEmpty()}"
        }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OneTapTrimButton(
            label = "Set Intro ($introDisplay)",
            contentDescription = introDescription,
            enabled = preview.canSetIntro,
            onClick = {
                onAction(
                    MainAction.UpdatePodcastFeedSettings(
                        feedId = feed.id,
                        settings = feed.podcastSettings.copy(skipIntroSecs = preview.introSecs),
                        statusMessage = "Skip intro set to $introLabel for $cleanFeedTitle",
                    )
                )
            },
            modifier = Modifier.weight(1f).testTag("player_set_intro_btn"),
        )
        OneTapTrimButton(
            label = "Set Outro ($outroDisplay)",
            contentDescription = outroDescription,
            enabled = preview.canSetOutro,
            onClick = {
                onAction(
                    MainAction.UpdatePodcastFeedSettings(
                        feedId = feed.id,
                        settings = feed.podcastSettings.copy(skipEndingSecs = preview.outroSecs),
                        statusMessage = "Skip outro set to $outroLabel for $cleanFeedTitle",
                    )
                )
            },
            modifier = Modifier.weight(1f).testTag("player_set_outro_btn"),
        )
    }
}

@Composable
private fun OneTapTrimButton(
    label: String,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val bgColor =
        if (enabled) colors.surfaceElevated else colors.surfaceElevated.copy(alpha = 0.45f)
    val textColor = if (enabled) colors.textPrimary else colors.textMuted
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            modifier
                .heightIn(min = 48.dp)
                .clip(RocheShapes.Control)
                .background(bgColor)
                .border(1.dp, colors.border, RocheShapes.Control)
                .clickable(enabled = enabled, onClick = onClick)
                .semantics {
                    role = Role.Button
                    this.contentDescription = contentDescription
                }
                .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Text(
            text = label,
            color = textColor,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
}
