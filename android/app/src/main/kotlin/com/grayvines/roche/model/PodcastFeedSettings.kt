package com.grayvines.roche.model

import uniffi.roche_core.NewEpisodesAction as CoreNewEpisodesAction
import uniffi.roche_core.PodcastFeedSettings as CorePodcastFeedSettings
import uniffi.roche_core_ffi.podcastSanitizeFeedSettings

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

internal fun NewEpisodesAction.toCore(): CoreNewEpisodesAction =
    when (this) {
        NewEpisodesAction.INBOX -> CoreNewEpisodesAction.INBOX
        NewEpisodesAction.QUEUE_TOP -> CoreNewEpisodesAction.QUEUE_TOP
        NewEpisodesAction.QUEUE_BOTTOM -> CoreNewEpisodesAction.QUEUE_BOTTOM
    }

internal fun CoreNewEpisodesAction.toDomain(): NewEpisodesAction =
    when (this) {
        CoreNewEpisodesAction.INBOX -> NewEpisodesAction.INBOX
        CoreNewEpisodesAction.QUEUE_TOP -> NewEpisodesAction.QUEUE_TOP
        CoreNewEpisodesAction.QUEUE_BOTTOM -> NewEpisodesAction.QUEUE_BOTTOM
    }

internal fun PodcastFeedSettings.toCore(): CorePodcastFeedSettings =
    CorePodcastFeedSettings(
        autoDownloadEpisodes = autoDownloadEpisodes,
        customPlaybackSpeed = customPlaybackSpeed?.toDouble(),
        skipIntroSecs = skipIntroSecs.toLong(),
        skipEndingSecs = skipEndingSecs.toLong(),
        skipSilence = skipSilence,
        newEpisodesAction = newEpisodesAction.toCore(),
        includeFilter = includeFilter,
        excludeFilter = excludeFilter,
        minDurationSecs = minDurationSecs?.toLong(),
    )

internal fun CorePodcastFeedSettings.toDomain(): PodcastFeedSettings =
    PodcastFeedSettings(
        autoDownloadEpisodes = autoDownloadEpisodes,
        customPlaybackSpeed = customPlaybackSpeed?.toFloat(),
        skipIntroSecs = skipIntroSecs.toInt(),
        skipEndingSecs = skipEndingSecs.toInt(),
        skipSilence = skipSilence,
        newEpisodesAction = newEpisodesAction.toDomain(),
        includeFilter = includeFilter,
        excludeFilter = excludeFilter,
        minDurationSecs = minDurationSecs?.toInt(),
    )

fun PodcastFeedSettings.normalized(): PodcastFeedSettings =
    podcastSanitizeFeedSettings(toCore()).toDomain()

internal fun sanitizePodcastPlaybackSpeed(raw: Float?): Float? =
    PodcastFeedSettings(customPlaybackSpeed = raw).normalized().customPlaybackSpeed

internal fun sanitizePodcastSkipSeconds(raw: Int): Int =
    PodcastFeedSettings(skipIntroSecs = raw).normalized().skipIntroSecs

internal fun sanitizePodcastFilter(raw: String?): String =
    PodcastFeedSettings(includeFilter = raw.orEmpty()).normalized().includeFilter

internal fun sanitizePodcastMinDuration(raw: Int?): Int? =
    PodcastFeedSettings(minDurationSecs = raw).normalized().minDurationSecs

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
