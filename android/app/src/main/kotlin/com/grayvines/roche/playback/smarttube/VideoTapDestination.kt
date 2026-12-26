package com.grayvines.roche.playback.smarttube

import com.grayvines.roche.core.extractYoutubeVideoId
import com.grayvines.roche.core.parseDurationToSecondsLong
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry

sealed interface VideoTapDestination {
    data class CastToSmartTube(val videoId: String, val startSeconds: Double) : VideoTapDestination

    data class OpenExternal(val url: String) : VideoTapDestination
}

internal fun shouldCastVideoToSmartTube(
    isSmartTubeConnected: Boolean,
    url: String?,
    entryKind: EntryKind? = null,
): Boolean =
    isSmartTubeConnected &&
        entryKind != EntryKind.CHANNEL &&
        !url.isNullOrBlank() &&
        extractYoutubeVideoId(url) != null

internal fun resolveVideoTapDestination(
    isSmartTubeConnected: Boolean,
    request: SmartTubeVideoRequest,
): VideoTapDestination {
    val videoId = extractYoutubeVideoId(request.url)
    return if (isSmartTubeConnected && videoId != null) {
        VideoTapDestination.CastToSmartTube(
            videoId = videoId,
            startSeconds =
                SmartTubeLoungeParser.computeResumeStartSeconds(
                    readProgress = request.readProgress,
                    durationSeconds = request.durationSeconds,
                ),
        )
    } else {
        VideoTapDestination.OpenExternal(request.url)
    }
}

internal fun InboxEntry.toSmartTubeVideoRequest(): SmartTubeVideoRequest =
    SmartTubeVideoRequest(
        entryId = id,
        url = url,
        title = title,
        channel = feedTitle.ifBlank { author },
        readProgress = readProgress,
        durationSeconds = parseDurationToSecondsLong(duration),
    )
