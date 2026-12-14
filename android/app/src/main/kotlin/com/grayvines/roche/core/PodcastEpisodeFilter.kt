package com.grayvines.roche.core

import com.grayvines.roche.model.PodcastFeedSettings
import uniffi.roche_core_ffi.FfiPodcastFeedSettings
import uniffi.roche_core_ffi.podcastMatchesEpisodeFilter
import uniffi.roche_core_ffi.podcastParseFilterTerms

internal fun parsePodcastFilterTerms(raw: String): List<String> = podcastParseFilterTerms(raw)

internal fun matchesPodcastEpisodeFilter(
    settings: PodcastFeedSettings,
    title: String,
    durationSecs: Long?,
): Boolean =
    podcastMatchesEpisodeFilter(
        settings = settings.toFfiSettings(),
        title = title,
        durationSecs = durationSecs,
    )

internal fun PodcastFeedSettings.toFfiSettings(): FfiPodcastFeedSettings =
    FfiPodcastFeedSettings(
        autoDownloadEpisodes = autoDownloadEpisodes,
        customPlaybackSpeed = customPlaybackSpeed?.toDouble(),
        skipIntroSecs = skipIntroSecs.toLong(),
        skipEndingSecs = skipEndingSecs.toLong(),
        skipSilence = skipSilence,
        newEpisodesAction = newEpisodesAction.wireValue,
        includeFilter = includeFilter,
        excludeFilter = excludeFilter,
        minDurationSecs = minDurationSecs?.toLong(),
    )
