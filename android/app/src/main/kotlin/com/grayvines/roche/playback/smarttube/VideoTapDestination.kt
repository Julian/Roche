package com.grayvines.roche.playback.smarttube

import com.grayvines.roche.core.extractYoutubeVideoId
import com.grayvines.roche.core.parseDurationToSecondsLong
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry

internal fun shouldCastVideoToSmartTube(
    isSmartTubeConnected: Boolean,
    url: String?,
    entryKind: EntryKind? = null,
): Boolean =
    isSmartTubeConnected &&
        entryKind != EntryKind.CHANNEL &&
        !url.isNullOrBlank() &&
        extractYoutubeVideoId(url) != null

internal fun InboxEntry.toSmartTubeVideoRequest(): SmartTubeVideoRequest =
    SmartTubeVideoRequest(
        entryId = id,
        url = url,
        title = title,
        channel = feedTitle.ifBlank { author },
        readProgress = readProgress,
        durationSeconds = parseDurationToSecondsLong(duration),
    )
