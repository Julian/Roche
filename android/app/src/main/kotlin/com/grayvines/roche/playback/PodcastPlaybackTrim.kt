@file:Suppress("MagicNumber")

package com.grayvines.roche.playback

import com.grayvines.roche.core.parseDurationToSecondsLong
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.playback.cast.CastAudioSourceResolver
import kotlin.math.roundToLong

internal const val MIN_PLAYABLE_WINDOW_MS = 5_000L
internal const val MAX_SKIP_TRIM_SECS = 3_600
internal const val SKIP_ENDING_UPDATE_GRACE_MS = 1_000L
private const val FRESH_START_PROGRESS_THRESHOLD = 0.01
private const val RESUME_PROGRESS_MAX = 0.98
private const val MS_PER_SECOND = 1_000L
private const val SMART_REWIND_SHORT_PAUSE_MS = 60_000L
private const val SMART_REWIND_LONG_PAUSE_MS = 600_000L
private const val SMART_REWIND_SHORT_MS = 3_000L
private const val SMART_REWIND_LONG_MS = 10_000L

internal data class InitialPlaybackBounds(
    val estimatedDurationMs: Long,
    val initialPositionMs: Long,
    val pendingResume: Double?,
    val pendingSkipIntroMs: Long = 0L,
)

internal fun clampSkipTrimMs(seconds: Int): Long =
    seconds.coerceIn(0, MAX_SKIP_TRIM_SECS).toLong() * MS_PER_SECOND

internal fun resolveEffectiveSkipSilence(
    feedSkipSilence: Boolean?,
    globalSkipSilence: Boolean,
): Boolean = feedSkipSilence ?: globalSkipSilence

internal fun resolveInitialPlaybackBounds(
    entry: InboxEntry,
    skipIntroSecs: Int,
): InitialPlaybackBounds {
    val parsedDurationSeconds = parseDurationToSecondsLong(entry.duration)
    val estimatedDurationMs =
        parsedDurationSeconds?.times(MS_PER_SECOND) ?: DEFAULT_FALLBACK_DURATION_MS
    val hasValidResumeProgress =
        entry.readProgress in FRESH_START_PROGRESS_THRESHOLD..RESUME_PROGRESS_MAX
    val isFreshStart = entry.readProgress < FRESH_START_PROGRESS_THRESHOLD
    val skipIntroMs = clampSkipTrimMs(skipIntroSecs)
    return when {
        hasValidResumeProgress ->
            InitialPlaybackBounds(
                estimatedDurationMs = estimatedDurationMs,
                initialPositionMs = (estimatedDurationMs * entry.readProgress).roundToLong(),
                pendingResume = if (parsedDurationSeconds == null) entry.readProgress else null,
            )
        isFreshStart && skipIntroMs > 0L && parsedDurationSeconds == null ->
            InitialPlaybackBounds(
                estimatedDurationMs = estimatedDurationMs,
                initialPositionMs = 0L,
                pendingResume = null,
                pendingSkipIntroMs = skipIntroMs,
            )
        isFreshStart &&
            skipIntroMs > 0L &&
            skipIntroMs < estimatedDurationMs - MIN_PLAYABLE_WINDOW_MS ->
            InitialPlaybackBounds(
                estimatedDurationMs = estimatedDurationMs,
                initialPositionMs = skipIntroMs,
                pendingResume = null,
            )
        else ->
            InitialPlaybackBounds(
                estimatedDurationMs = estimatedDurationMs,
                initialPositionMs = 0L,
                pendingResume = null,
            )
    }
}

internal fun resolvePreparedPosition(
    safeDurationMs: Long,
    currentPositionMs: Long,
    resumeProgress: Double?,
    deferredSkipIntroMs: Long,
): Pair<Long, Boolean> =
    when {
        resumeProgress != null -> {
            val target =
                (safeDurationMs * resumeProgress).roundToLong().coerceIn(0L, safeDurationMs)
            target to true
        }
        deferredSkipIntroMs > 0L &&
            deferredSkipIntroMs < safeDurationMs - MIN_PLAYABLE_WINDOW_MS -> {
            deferredSkipIntroMs to true
        }
        else -> {
            currentPositionMs.coerceIn(0L, safeDurationMs) to false
        }
    }

internal fun resolvePlayerArtworkUrl(entry: InboxEntry): String? =
    entry.thumbnailUrl?.takeIf { it.isNotBlank() }
        ?: entry.effectiveThumbnailUrl
        ?: entry.thumbnailMediaId?.takeIf { it.isNotBlank() }

internal fun resolvePlayerPublicArtworkUrl(entry: InboxEntry): String? =
    CastAudioSourceResolver.resolvePublicArtworkUrl(entry.thumbnailUrl)
        ?: CastAudioSourceResolver.resolvePublicArtworkUrl(entry.effectiveThumbnailUrl)

internal fun computeSmartRewindTargetMs(
    pausedAtEpochMs: Long?,
    smartRewindEnabled: Boolean,
    nowEpochMs: Long,
    currentPositionMs: Long,
): Long? {
    val rewindMs =
        if (pausedAtEpochMs == null || !smartRewindEnabled) {
            0L
        } else {
            val pausedDurationMs = (nowEpochMs - pausedAtEpochMs).coerceAtLeast(0L)
            when {
                pausedDurationMs >= SMART_REWIND_LONG_PAUSE_MS -> SMART_REWIND_LONG_MS
                pausedDurationMs >= SMART_REWIND_SHORT_PAUSE_MS -> SMART_REWIND_SHORT_MS
                else -> 0L
            }
        }
    return if (rewindMs > 0L) (currentPositionMs - rewindMs).coerceAtLeast(0L) else null
}

internal fun resolveSkipEndingBypass(
    hasActiveEpisode: Boolean,
    positionMs: Long,
    durationMs: Long,
    nextEndingMs: Long,
    bypassCurrentOutro: Boolean,
): Boolean =
    when {
        !hasActiveEpisode || nextEndingMs <= 0L -> false
        bypassCurrentOutro -> true
        durationMs > 0L ->
            shouldBypassSkipEndingOnSeek(
                targetPosMs = positionMs + SKIP_ENDING_UPDATE_GRACE_MS,
                durationMs = durationMs,
                activeSkipEndingMs = nextEndingMs,
            )
        else -> false
    }

internal fun shouldBypassSkipEndingOnSeek(
    targetPosMs: Long,
    durationMs: Long,
    activeSkipEndingMs: Long,
): Boolean =
    activeSkipEndingMs > 0L &&
        durationMs > activeSkipEndingMs + MIN_PLAYABLE_WINDOW_MS &&
        targetPosMs >= durationMs - activeSkipEndingMs

internal fun shouldTriggerSkipEnding(
    positionMs: Long,
    durationMs: Long,
    activeSkipEndingMs: Long,
    skipEndingBypassed: Boolean,
): Boolean =
    activeSkipEndingMs > 0L &&
        !skipEndingBypassed &&
        durationMs > activeSkipEndingMs + MIN_PLAYABLE_WINDOW_MS &&
        positionMs >= durationMs - activeSkipEndingMs

internal fun formatSkippedOutroMessage(
    outroSecs: Int,
    nextEpisodeTitle: String? = null,
    titleLimit: Int = 36,
): String {
    val durationLabel =
        if (outroSecs >= 60) {
            formatPlaybackClock(outroSecs.toLong() * MS_PER_SECOND)
        } else {
            "${outroSecs}s"
        }
    return if (nextEpisodeTitle.isNullOrBlank()) {
        "Skipped $durationLabel outro"
    } else {
        "Skipped $durationLabel outro · Up next · ${nextEpisodeTitle.take(titleLimit)}"
    }
}
