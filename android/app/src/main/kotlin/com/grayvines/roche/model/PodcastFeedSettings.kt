package com.grayvines.roche.model

import kotlin.math.roundToInt

internal const val MIN_PODCAST_PLAYBACK_SPEED = 0.50f
internal const val MAX_PODCAST_PLAYBACK_SPEED = 3.50f
private const val SPEED_ROUNDING_SCALE = 100f
internal const val MAX_PODCAST_SKIP_SECONDS = 3_600
internal const val MAX_PODCAST_FILTER_LENGTH = 1_024
internal const val MAX_PODCAST_MIN_DURATION_SECONDS = 86_400

enum class NewEpisodesAction(val wireValue: String, val label: String) {
    INBOX("inbox", "Inbox only"),
    QUEUE_TOP("queue_top", "Add to top of Up Next"),
    QUEUE_BOTTOM("queue_bottom", "Add to bottom of Up Next");

    companion object {
        fun fromWireValue(raw: String?): NewEpisodesAction =
            entries.firstOrNull { it.wireValue.equals(raw?.trim(), ignoreCase = true) } ?: INBOX
    }
}

data class PodcastFeedSettings(
    val autoDownloadEpisodes: Boolean = false,
    val customPlaybackSpeed: Float? = null,
    val skipIntroSecs: Int = 0,
    val skipEndingSecs: Int = 0,
    val skipSilence: Boolean? = null,
    val newEpisodesAction: NewEpisodesAction = NewEpisodesAction.INBOX,
    val includeFilter: String = "",
    val excludeFilter: String = "",
    val minDurationSecs: Int? = null,
) {
    val hasNonDefaultSettings: Boolean
        get() =
            autoDownloadEpisodes ||
                customPlaybackSpeed != null ||
                skipIntroSecs > 0 ||
                skipEndingSecs > 0 ||
                skipSilence != null ||
                newEpisodesAction != NewEpisodesAction.INBOX ||
                includeFilter.isNotBlank() ||
                excludeFilter.isNotBlank() ||
                minDurationSecs != null
}

fun PodcastFeedSettings.normalized(): PodcastFeedSettings =
    copy(
        customPlaybackSpeed = sanitizePodcastPlaybackSpeed(customPlaybackSpeed),
        skipIntroSecs = sanitizePodcastSkipSeconds(skipIntroSecs),
        skipEndingSecs = sanitizePodcastSkipSeconds(skipEndingSecs),
        includeFilter = sanitizePodcastFilter(includeFilter),
        excludeFilter = sanitizePodcastFilter(excludeFilter),
        minDurationSecs = sanitizePodcastMinDuration(minDurationSecs),
    )

internal fun sanitizePodcastPlaybackSpeed(raw: Float?): Float? =
    raw?.takeIf { it.isFinite() }
        ?.coerceIn(MIN_PODCAST_PLAYBACK_SPEED, MAX_PODCAST_PLAYBACK_SPEED)
        ?.let { (it * SPEED_ROUNDING_SCALE).roundToInt() / SPEED_ROUNDING_SCALE }

internal fun sanitizePodcastSkipSeconds(raw: Int): Int = raw.coerceIn(0, MAX_PODCAST_SKIP_SECONDS)

internal fun sanitizePodcastFilter(raw: String?): String =
    raw?.trim()?.take(MAX_PODCAST_FILTER_LENGTH).orEmpty()

internal fun sanitizePodcastMinDuration(raw: Int?): Int? =
    raw?.takeIf { it > 0 }?.coerceAtMost(MAX_PODCAST_MIN_DURATION_SECONDS)

val FeedItem.podcastSettings: PodcastFeedSettings
    get() =
        PodcastFeedSettings(
            autoDownloadEpisodes = autoDownloadEpisodes,
            customPlaybackSpeed = customPlaybackSpeed,
            skipIntroSecs = skipIntroSecs,
            skipEndingSecs = skipEndingSecs,
            skipSilence = skipSilence,
            newEpisodesAction = newEpisodesAction,
            includeFilter = includeFilter,
            excludeFilter = excludeFilter,
            minDurationSecs = minDurationSecs,
        )
