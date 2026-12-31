package com.grayvines.roche.playback

import com.grayvines.roche.data.settings.clampPlaybackSpeed
import com.grayvines.roche.model.InboxEntry
import java.util.Locale
import kotlin.math.roundToLong
import uniffi.roche_core_ffi.podcastParseShowNotesChapters

enum class PlayerDrawerTab(val label: String) {
    SHOW_NOTES("Show Notes"),
    CHAPTERS("Chapters"),
    UP_NEXT("Up Next"),
}

data class PodcastChapter(
    val index: Int,
    val title: String,
    val startMs: Long,
    val link: String? = null,
    val imageUrl: String? = null,
)

internal fun extractBestChaptersFromEntry(entry: InboxEntry): List<PodcastChapter> {
    val structured = parseMetadataJsonChapters(entry.metadataJson)
    if (structured.isNotEmpty()) return structured
    return listOfNotNull(entry.contentHtml, entry.contentText, entry.summary)
        .firstNotNullOfOrNull { notes ->
            parseChaptersFromEpisodeNotes(notes).takeIf { it.isNotEmpty() }
        }
        .orEmpty()
}

internal fun formatPlaybackClock(ms: Long): String {
    val totalSeconds = ms.coerceAtLeast(0L) / MILLIS_PER_SEC
    val hours = totalSeconds / SECS_PER_HOUR
    val minutes = totalSeconds % SECS_PER_HOUR / SECS_PER_MIN
    val seconds = totalSeconds % SECS_PER_MIN
    return if (hours > 0L) {
        String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}

internal fun formatPlaybackSpeedLabel(speed: Float): String {
    val clamped = clampPlaybackSpeed(speed)
    val hundredths = (clamped * HUNDREDTHS_SCALE).roundToLong()
    return if (hundredths % TENTHS_DIVISOR == 0L) {
        String.format(Locale.US, "%.1fx", clamped)
    } else {
        String.format(Locale.US, "%.2fx", clamped)
    }
}

internal fun computeSpeedAdjustedRemainingMs(remMs: Long, speed: Float): Long {
    val safeSpeed = clampPlaybackSpeed(speed)
    return (remMs.coerceAtLeast(0L).toDouble() / safeSpeed).roundToLong().coerceAtLeast(0L)
}

internal fun formatAdjustedRemaining(remMs: Long, speed: Float): String {
    val adjustedSeconds =
        (computeSpeedAdjustedRemainingMs(remMs, speed) / MILLIS_PER_SEC.toDouble())
            .roundToLong()
            .coerceAtLeast(0L)
    return when {
        adjustedSeconds == 0L -> "0m left"
        adjustedSeconds < SECS_PER_MIN -> "< 1m left"
        else -> formatRemainingMinutes(adjustedSeconds)
    }
}

private fun formatRemainingMinutes(adjustedSeconds: Long): String {
    val totalMinutes = (adjustedSeconds + HALF_MINUTE_SECS) / SECS_PER_MIN
    return if (totalMinutes >= MINS_PER_HOUR) {
        val hours = totalMinutes / MINS_PER_HOUR
        val mins = totalMinutes % MINS_PER_HOUR
        "${hours}h ${mins}m left"
    } else {
        "${totalMinutes}m left"
    }
}

internal fun parseChaptersFromEpisodeNotes(rawHtmlOrText: String): List<PodcastChapter> =
    if (rawHtmlOrText.isBlank()) {
        emptyList()
    } else {
        podcastParseShowNotesChapters(rawHtmlOrText).toDomainChapters()
    }

private const val MILLIS_PER_SEC = 1_000L
private const val HALF_MINUTE_SECS = 30L
private const val SECS_PER_MIN = 60L
private const val MINS_PER_HOUR = 60L
private const val SECS_PER_HOUR = 3_600L
private const val HUNDREDTHS_SCALE = 100f
private const val TENTHS_DIVISOR = 10L
