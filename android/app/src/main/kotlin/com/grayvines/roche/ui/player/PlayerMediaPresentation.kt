package com.grayvines.roche.ui.player

import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.playback.AudioMediaCategory
import com.grayvines.roche.playback.PlayerDrawerTab
import com.grayvines.roche.playback.PodcastPlayerState
import com.grayvines.roche.playback.SleepTimerMode
import com.grayvines.roche.playback.extractPodcastTranscriptUrl
import com.grayvines.roche.playback.formatSleepTimerBadge
import kotlin.math.abs

internal const val UP_NEXT_EMPTY_STATE_DESCRIPTION = "Up Next is empty"
private const val DEFAULT_SAVED_LINK_TITLE = "Saved Link"
private const val RESTART_TRACK_DESCRIPTION = "Restart track"
private const val DEFAULT_SPEED_REFERENCE = 1.0f
private const val SPEED_EPSILON = 0.01f

internal data class PlayerCopyLabels(
    val fallbackSubtitle: String,
    val castActionDescription: String,
    val starNoun: String,
    val sleepTimerEndOfItemLabel: String,
    val downloadLabel: String,
    val openInReaderLabel: String,
    val openFeedPrefix: String,
    val finishAndRankLabel: String,
    val visitWebsiteLabel: String,
    val shareLabel: String,
    val dismissLabel: String,
    val skipNextActionDescription: String,
    val restartActionDescription: String,
    val notesTabLabel: String,
    val backToNotesDescription: String,
    val emptyChaptersMessage: String,
    val emptyUpNextTitle: String,
    val emptyUpNextSubtitle: String,
) {
    fun openFeedLabel(feedTitle: String): String =
        "$openFeedPrefix (${stripInlineMathDelimiters(feedTitle)})"
}

private val SPOKEN_WORD_COPY =
    PlayerCopyLabels(
        fallbackSubtitle = "Podcast Episode",
        castActionDescription = "Cast podcast audio",
        starNoun = "episode",
        sleepTimerEndOfItemLabel = "End of episode",
        downloadLabel = "Download Episode",
        openInReaderLabel = "Open Full Show Notes in Reader",
        openFeedPrefix = "Open Podcast",
        finishAndRankLabel = "Finish & Rank Episode",
        visitWebsiteLabel = "Visit Episode Website ↗",
        shareLabel = "Share Episode",
        dismissLabel = "Dismiss Episode",
        skipNextActionDescription = "Skip to next episode in Up Next",
        restartActionDescription = RESTART_TRACK_DESCRIPTION,
        notesTabLabel = "Show Notes",
        backToNotesDescription = "Back to show notes",
        emptyChaptersMessage = "No chapters available for this episode.",
        emptyUpNextTitle = "No other episodes in Up Next.",
        emptyUpNextSubtitle =
            "Queue podcast episodes via Play Next or Audio Up Next to play them next.",
    )

private val MUSIC_COPY =
    PlayerCopyLabels(
        fallbackSubtitle = "Track",
        castActionDescription = "Cast audio",
        starNoun = "track",
        sleepTimerEndOfItemLabel = "End of track",
        downloadLabel = "Download Track",
        openInReaderLabel = "Open Track Details",
        openFeedPrefix = "Open Feed",
        finishAndRankLabel = "Finish & Rank Track",
        visitWebsiteLabel = "Visit Track Website ↗",
        shareLabel = "Share Track",
        dismissLabel = "Dismiss Track",
        skipNextActionDescription = "Next track",
        restartActionDescription = RESTART_TRACK_DESCRIPTION,
        notesTabLabel = "Track Notes",
        backToNotesDescription = "Back to track notes",
        emptyChaptersMessage = "No chapters available for this track.",
        emptyUpNextTitle = "No other tracks in Up Next.",
        emptyUpNextSubtitle =
            "Queue tracks or episodes via Play Next or Audio Up Next to play them next.",
    )

internal fun resolvePlayerCopyLabels(mediaCategory: AudioMediaCategory): PlayerCopyLabels =
    when (mediaCategory) {
        AudioMediaCategory.SPOKEN_WORD -> SPOKEN_WORD_COPY
        AudioMediaCategory.MUSIC -> MUSIC_COPY
    }

internal fun resolvePlayerSubtitle(
    feedId: String?,
    feedTitle: String,
    author: String?,
    mediaCategory: AudioMediaCategory,
): String {
    val cleanFeed = stripInlineMathDelimiters(feedTitle).trim()
    val isSyntheticSavedLink =
        feedId == null && cleanFeed.equals(DEFAULT_SAVED_LINK_TITLE, ignoreCase = true)
    if (cleanFeed.isNotEmpty() && !isSyntheticSavedLink) return cleanFeed
    val cleanAuthor = author?.let(::stripInlineMathDelimiters)?.trim().orEmpty()
    if (cleanAuthor.isNotEmpty()) return cleanAuthor
    return resolvePlayerCopyLabels(mediaCategory).fallbackSubtitle
}

internal fun hasPlayerEntryNotes(entry: InboxEntry): Boolean =
    !entry.summary.isNullOrBlank() ||
        !entry.contentHtml.isNullOrBlank() ||
        !entry.contentText.isNullOrBlank() ||
        extractPodcastTranscriptUrl(entry.metadataJson) != null

internal fun resolveVisiblePlayerDrawerTabs(
    mediaCategory: AudioMediaCategory,
    chapterCount: Int,
    hasNotes: Boolean,
): List<PlayerDrawerTab> =
    when (mediaCategory) {
        AudioMediaCategory.SPOKEN_WORD ->
            listOf(PlayerDrawerTab.SHOW_NOTES, PlayerDrawerTab.CHAPTERS, PlayerDrawerTab.UP_NEXT)
        AudioMediaCategory.MUSIC ->
            buildList {
                if (hasNotes) add(PlayerDrawerTab.SHOW_NOTES)
                if (chapterCount > 0) add(PlayerDrawerTab.CHAPTERS)
                add(PlayerDrawerTab.UP_NEXT)
            }
    }

internal fun resolveEffectivePlayerDrawerTab(
    activeTab: PlayerDrawerTab?,
    visibleTabs: List<PlayerDrawerTab>,
): PlayerDrawerTab? =
    when {
        activeTab == null -> null
        activeTab in visibleTabs -> activeTab
        PlayerDrawerTab.UP_NEXT in visibleTabs -> PlayerDrawerTab.UP_NEXT
        else -> visibleTabs.firstOrNull()
    }

internal fun formatPlayerDrawerTabLabel(
    tab: PlayerDrawerTab,
    mediaCategory: AudioMediaCategory,
    chapterCount: Int,
    upNextCount: Int,
): String =
    when (tab) {
        PlayerDrawerTab.SHOW_NOTES -> resolvePlayerCopyLabels(mediaCategory).notesTabLabel
        PlayerDrawerTab.CHAPTERS -> "Chapters ($chapterCount)"
        PlayerDrawerTab.UP_NEXT -> if (upNextCount > 0) "Up Next ($upNextCount)" else "Up Next"
    }

internal fun hasActivePodcastOverride(
    mediaCategory: AudioMediaCategory,
    feed: FeedItem?,
): Boolean {
    if (mediaCategory == AudioMediaCategory.MUSIC || feed == null) return false
    return feed.customPlaybackSpeed != null ||
        feed.skipIntroSecs > 0 ||
        feed.skipEndingSecs > 0 ||
        feed.skipSilence != null ||
        feed.volumeBoost != null
}

internal fun isNonDefaultPlaybackSpeed(speed: Float): Boolean =
    abs(speed - DEFAULT_SPEED_REFERENCE) > SPEED_EPSILON

internal fun resolveSleepTimerBadge(playerState: PodcastPlayerState): String? =
    formatSleepTimerBadge(
        mode = playerState.sleepTimerMode,
        remainingMinutes = playerState.sleepTimerRemainingMinutes,
        mediaCategory = playerState.mediaCategory,
    )

internal fun resolveSleepTimerDescription(playerState: PodcastPlayerState): String =
    if (
        playerState.mediaCategory == AudioMediaCategory.MUSIC &&
            playerState.sleepTimerMode == SleepTimerMode.EndOfEpisode
    ) {
        "Sleep timer, pause at end of track"
    } else {
        playerState.sleepTimerContentDescription
    }
