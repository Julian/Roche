@file:Suppress("MagicNumber")

package com.grayvines.roche.playback

import com.grayvines.roche.core.parseDurationToSecondsLong
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.settings.clampPlaybackSpeed
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.VolumeBoost
import com.grayvines.roche.playback.cast.CastAudioSourceResolver
import kotlin.math.abs
import kotlin.math.roundToLong

internal const val MIN_PLAYABLE_WINDOW_MS = 5_000L
internal const val MAX_SKIP_TRIM_SECS = 3_600
internal const val SKIP_ENDING_UPDATE_GRACE_MS = 1_000L
private const val RESUME_DURATION_DRIFT_TOLERANCE_MS = 2_000L
private const val SECONDS_PER_MINUTE = 60
private const val FRESH_START_PROGRESS_THRESHOLD = 0.01
private const val RESUME_PROGRESS_MAX = 0.98
private const val MS_PER_SECOND = 1_000L
private const val SMART_REWIND_SHORT_PAUSE_MS = 60_000L
private const val SMART_REWIND_LONG_PAUSE_MS = 600_000L
private const val SMART_REWIND_SHORT_MS = 3_000L
private const val SMART_REWIND_LONG_MS = 10_000L

sealed interface SleepTimerMode {
    data object Off : SleepTimerMode

    data class Countdown(val remainingSec: Int) : SleepTimerMode

    data object EndOfEpisode : SleepTimerMode

    data object EndOfChapter : SleepTimerMode
}

internal data class InitialPlaybackBounds(
    val estimatedDurationMs: Long,
    val initialPositionMs: Long,
    val pendingResume: Double?,
    val pendingSkipIntroMs: Long = 0L,
    val estimatedResumeDurationMs: Long = 0L,
)

internal fun clampSkipTrimMs(seconds: Int): Long =
    seconds.coerceIn(0, MAX_SKIP_TRIM_SECS).toLong() * MS_PER_SECOND

internal fun resolveEffectiveSkipSilence(
    feedSkipSilence: Boolean?,
    globalSkipSilence: Boolean,
): Boolean = feedSkipSilence ?: globalSkipSilence

internal fun resolveEffectiveVolumeBoost(
    feedVolumeBoost: VolumeBoost?,
    globalVolumeBoost: VolumeBoost,
): VolumeBoost = feedVolumeBoost ?: globalVolumeBoost

internal data class PreparedEntryPlayback(
    val bounds: InitialPlaybackBounds,
    val parsedChapters: List<PodcastChapter>,
    val resolvedArtworkUrl: String?,
    val publicArtworkUrl: String?,
)

@Suppress("LongParameterList")
internal fun prepareRuntimeForPlayEntry(
    runtime: PlaybackSessionRuntime,
    entry: InboxEntry,
    sourceUriOrPath: String,
    remoteAudioUrl: String?,
    skipIntroSecs: Int,
    skipEndingSecs: Int,
    sleepTimerMode: SleepTimerMode,
    announceIntroSkip: Boolean,
    initialPositionMsOverride: Long?,
    durationMsOverride: Long?,
): PreparedEntryPlayback {
    val bounds =
        resolvePlayEntryBounds(entry, skipIntroSecs, initialPositionMsOverride, durationMsOverride)
    val parsedChapters = extractBestChaptersFromEntry(entry)
    val publicArtworkUrl = resolvePlayerPublicArtworkUrl(entry)
    runtime.prepareForEntry(
        entry = entry,
        bounds = bounds,
        skipEndingMs = clampSkipTrimMs(skipEndingSecs),
        sleepTimerMode = sleepTimerMode,
        parsedChapters = parsedChapters,
        hasStructuredChapters = parseMetadataJsonChapters(entry.metadataJson).isNotEmpty(),
        sourceUriOrPath = sourceUriOrPath,
        remoteAudioUrl = remoteAudioUrl,
        publicArtworkUrl = publicArtworkUrl,
        announceIntroSkip = announceIntroSkip,
    )
    return PreparedEntryPlayback(
        bounds = bounds,
        parsedChapters = parsedChapters,
        resolvedArtworkUrl = resolvePlayerArtworkUrl(entry),
        publicArtworkUrl = publicArtworkUrl,
    )
}

internal fun resolvePlayEntryBounds(
    entry: InboxEntry,
    skipIntroSecs: Int,
    initialPositionMsOverride: Long?,
    durationMsOverride: Long?,
): InitialPlaybackBounds {
    val defaultBounds = resolveInitialPlaybackBounds(entry, skipIntroSecs)
    if (initialPositionMsOverride == null) return defaultBounds
    val effectiveDurationMs =
        durationMsOverride?.takeIf { it > 0L } ?: defaultBounds.estimatedDurationMs
    val clampedPosMs = initialPositionMsOverride.coerceIn(0L, effectiveDurationMs)
    return InitialPlaybackBounds(
        estimatedDurationMs = effectiveDurationMs,
        initialPositionMs = clampedPosMs,
        pendingResume = null,
        pendingSkipIntroMs = 0L,
    )
}

internal fun shouldAnnounceInitialIntroSkip(
    announceIntroSkip: Boolean,
    hasPositionOverride: Boolean,
    bounds: InitialPlaybackBounds,
    entry: InboxEntry,
): Boolean =
    announceIntroSkip &&
        !hasPositionOverride &&
        bounds.initialPositionMs > 0L &&
        entry.readProgress < FRESH_START_PROGRESS_THRESHOLD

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
                pendingResume = entry.readProgress,
                estimatedResumeDurationMs =
                    if (parsedDurationSeconds != null) estimatedDurationMs else 0L,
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
    estimatedResumeDurationMs: Long = 0L,
): Pair<Long, Boolean> =
    when {
        resumeProgress != null &&
            (estimatedResumeDurationMs <= 0L ||
                abs(safeDurationMs - estimatedResumeDurationMs) >
                    RESUME_DURATION_DRIFT_TOLERANCE_MS) -> {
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
    mediaCategory: AudioMediaCategory = AudioMediaCategory.SPOKEN_WORD,
): Long? {
    val rewindMs =
        if (
            pausedAtEpochMs == null ||
                !smartRewindEnabled ||
                mediaCategory == AudioMediaCategory.MUSIC
        ) {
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

internal fun formatSkippedIntroMessage(introSecs: Int): String =
    "Skipped ${formatCompactTrimDuration(introSecs)} intro"

internal fun formatSkippedOutroMessage(
    outroSecs: Int,
    nextEpisodeTitle: String? = null,
    titleLimit: Int = 36,
): String {
    val durationLabel = formatCompactTrimDuration(outroSecs)
    val cleanNext = nextEpisodeTitle?.let(::stripInlineMathDelimiters)?.takeIf { it.isNotBlank() }
    return if (cleanNext == null) {
        "Skipped $durationLabel outro"
    } else {
        "Skipped $durationLabel outro · Up next · ${cleanNext.take(titleLimit)}"
    }
}

private fun formatCompactTrimDuration(seconds: Int): String =
    if (seconds >= SECONDS_PER_MINUTE) {
        formatPlaybackClock(seconds.toLong() * MS_PER_SECOND)
    } else {
        "${seconds}s"
    }

internal fun shouldPauseForEndOfChapter(
    mode: SleepTimerMode,
    armedChapterIndex: Int?,
    chapters: List<PodcastChapter>,
    positionMs: Long,
): Boolean {
    if (mode != SleepTimerMode.EndOfChapter || armedChapterIndex == null) return false
    val currentIndex = chapters.lastOrNull { it.startMs <= positionMs }?.index ?: return false
    return currentIndex > armedChapterIndex
}

internal fun formatSleepTimerBadge(
    mode: SleepTimerMode,
    remainingMinutes: Int?,
    mediaCategory: AudioMediaCategory = AudioMediaCategory.SPOKEN_WORD,
): String? =
    when (mode) {
        SleepTimerMode.Off -> null
        is SleepTimerMode.Countdown -> remainingMinutes?.let { "${it}m" }
        SleepTimerMode.EndOfEpisode ->
            if (mediaCategory == AudioMediaCategory.MUSIC) "EoT" else "EoE"
        SleepTimerMode.EndOfChapter -> "Ch"
    }

internal fun formatSleepTimerDescription(mode: SleepTimerMode, remainingMinutes: Int?): String =
    when (mode) {
        SleepTimerMode.Off -> "Sleep timer"
        is SleepTimerMode.Countdown ->
            remainingMinutes?.let { "Sleep timer, $it minutes remaining" } ?: "Sleep timer"
        SleepTimerMode.EndOfEpisode -> "Sleep timer, pause at end of episode"
        SleepTimerMode.EndOfChapter -> "Sleep timer, pause at end of chapter"
    }

internal fun formatSleepTimerToast(
    mode: SleepTimerMode,
    mediaCategory: AudioMediaCategory = AudioMediaCategory.SPOKEN_WORD,
): String =
    when (mode) {
        SleepTimerMode.Off -> "Sleep timer off"
        is SleepTimerMode.Countdown -> formatCountdownSleepToast(mode.remainingSec)
        SleepTimerMode.EndOfEpisode ->
            if (mediaCategory == AudioMediaCategory.MUSIC) {
                "Sleep timer: pause at end of track"
            } else {
                "Sleep timer: pause at end of episode"
            }
        SleepTimerMode.EndOfChapter -> "Sleep timer: pause at end of chapter"
    }

private fun formatCountdownSleepToast(remainingSec: Int): String {
    val mins = ((remainingSec + 59) / SECONDS_PER_MINUTE).coerceAtLeast(1)
    return "Sleep timer set for ${mins}m"
}

internal fun normalizeSleepTimerMode(mode: SleepTimerMode): Pair<SleepTimerMode, Int?> {
    val remainingSec = (mode as? SleepTimerMode.Countdown)?.remainingSec?.takeIf { it > 0 }
    val normalized =
        if (mode is SleepTimerMode.Countdown && remainingSec == null) {
            SleepTimerMode.Off
        } else {
            mode
        }
    return normalized to remainingSec
}

@Suppress("LongParameterList")
internal fun prepareRuntimeForRestoredEntry(
    runtime: PlaybackSessionRuntime,
    entry: InboxEntry,
    sourceUriOrPath: String,
    remoteAudioUrl: String?,
    positionMs: Long,
    durationMs: Long,
    skipEndingSecs: Int,
    pausedAtEpochMs: Long?,
    wasArchivedAtSave: Boolean,
    lastPersistedRoomProgress: Double?,
    savedAtEpochMs: Long,
): PreparedEntryPlayback {
    val parsedChapters = extractBestChaptersFromEntry(entry)
    val publicArtworkUrl = resolvePlayerPublicArtworkUrl(entry)
    val bounds =
        InitialPlaybackBounds(
            estimatedDurationMs = durationMs,
            initialPositionMs = positionMs,
            pendingResume = null,
            pendingSkipIntroMs = 0L,
        )
    runtime.prepareForRestoredEntry(
        entry = entry,
        positionMs = positionMs,
        durationMs = durationMs,
        skipEndingMs = clampSkipTrimMs(skipEndingSecs),
        hasStructuredChapters = parseMetadataJsonChapters(entry.metadataJson).isNotEmpty(),
        sourceUriOrPath = sourceUriOrPath,
        remoteAudioUrl = remoteAudioUrl,
        publicArtworkUrl = publicArtworkUrl,
        pausedAtEpochMs = pausedAtEpochMs,
        wasArchivedAtSave = wasArchivedAtSave,
        lastPersistedRoomProgress = lastPersistedRoomProgress,
        savedAtEpochMs = savedAtEpochMs,
    )
    return PreparedEntryPlayback(
        bounds = bounds,
        parsedChapters = parsedChapters,
        resolvedArtworkUrl = resolvePlayerArtworkUrl(entry),
        publicArtworkUrl = publicArtworkUrl,
    )
}

@Suppress("LongParameterList")
internal fun prepareAndBuildPlayEntryTransition(
    current: PodcastPlayerState,
    runtime: PlaybackSessionRuntime,
    entry: InboxEntry,
    sourceUriOrPath: String,
    resolvedRemoteAudioUrl: String?,
    clampedSpeed: Float,
    skipSilenceEnabled: Boolean,
    globalSkipSilenceEnabled: Boolean,
    hasNextQueuedAudio: Boolean,
    smartRewindEnabled: Boolean,
    skipIntroSecs: Int,
    skipEndingSecs: Int,
    announceIntroSkip: Boolean,
    volumeBoost: VolumeBoost,
    globalVolumeBoost: VolumeBoost,
    initialPositionMsOverride: Long?,
    durationMsOverride: Long?,
): Pair<PreparedEntryPlayback, PodcastPlayerState> {
    val prepared =
        prepareRuntimeForPlayEntry(
            runtime = runtime,
            entry = entry,
            sourceUriOrPath = sourceUriOrPath,
            remoteAudioUrl = resolvedRemoteAudioUrl,
            skipIntroSecs = skipIntroSecs,
            skipEndingSecs = skipEndingSecs,
            sleepTimerMode = current.sleepTimerMode,
            announceIntroSkip = announceIntroSkip,
            initialPositionMsOverride = initialPositionMsOverride,
            durationMsOverride = durationMsOverride,
        )
    val nextState =
        buildPlayEntryState(
            current = current,
            entry = entry,
            bounds = prepared.bounds,
            resolvedArtworkUrl = prepared.resolvedArtworkUrl,
            resolvedRemoteAudioUrl = resolvedRemoteAudioUrl,
            clampedSpeed = clampedSpeed,
            skipSilenceEnabled = skipSilenceEnabled,
            globalSkipSilenceEnabled = globalSkipSilenceEnabled,
            hasNextQueuedAudio = hasNextQueuedAudio,
            smartRewindEnabled = smartRewindEnabled,
            parsedChapters = prepared.parsedChapters,
            volumeBoost = volumeBoost,
            globalVolumeBoost = globalVolumeBoost,
        )
    return prepared to nextState
}

internal fun prepareAndBuildRestoredPausedState(
    runtime: PlaybackSessionRuntime,
    spec: RestoredPausedEntrySpec,
): PodcastPlayerState {
    val safeDurationMs = spec.durationMs.coerceAtLeast(1L)
    val clampedPositionMs = spec.positionMs.coerceIn(0L, safeDurationMs)
    val resolvedRemoteAudioUrl =
        CastAudioSourceResolver.resolvePublicAudioUrl(spec.remoteAudioUrl, fallbackSource = null)
    val prepared =
        prepareRuntimeForRestoredEntry(
            runtime = runtime,
            entry = spec.entry,
            sourceUriOrPath = spec.sourceUriOrPath,
            remoteAudioUrl = resolvedRemoteAudioUrl,
            positionMs = clampedPositionMs,
            durationMs = safeDurationMs,
            skipEndingSecs = spec.skipEndingSecs,
            pausedAtEpochMs = spec.pausedAtEpochMs,
            wasArchivedAtSave = spec.wasArchivedAtSave,
            lastPersistedRoomProgress = spec.lastPersistedRoomProgress,
            savedAtEpochMs = spec.savedAtEpochMs,
        )
    return buildRestoredPausedState(
        entry = spec.entry,
        positionMs = clampedPositionMs,
        durationMs = safeDurationMs,
        resolvedArtworkUrl = prepared.resolvedArtworkUrl,
        resolvedRemoteAudioUrl = resolvedRemoteAudioUrl,
        clampedSpeed = clampPlaybackSpeed(spec.speed),
        skipSilenceEnabled = spec.skipSilenceEnabled,
        globalSkipSilenceEnabled = spec.globalSkipSilenceEnabled,
        hasNextQueuedAudio = spec.hasNextQueuedAudio,
        smartRewindEnabled = spec.smartRewindEnabled,
        parsedChapters = prepared.parsedChapters,
        volumeBoost = spec.volumeBoost,
        globalVolumeBoost = spec.globalVolumeBoost,
    )
}

@Suppress("LongParameterList")
internal fun buildRestoredPausedState(
    entry: InboxEntry,
    positionMs: Long,
    durationMs: Long,
    resolvedArtworkUrl: String?,
    resolvedRemoteAudioUrl: String?,
    clampedSpeed: Float,
    skipSilenceEnabled: Boolean,
    globalSkipSilenceEnabled: Boolean,
    hasNextQueuedAudio: Boolean,
    smartRewindEnabled: Boolean,
    parsedChapters: List<PodcastChapter>,
    volumeBoost: VolumeBoost,
    globalVolumeBoost: VolumeBoost,
): PodcastPlayerState =
    PodcastPlayerState(
        currentEntryId = entry.id,
        currentEpisodeTitle = stripInlineMathDelimiters(entry.title),
        currentPodcastTitle = stripInlineMathDelimiters(entry.feedTitle),
        currentArtworkUrl = resolvedArtworkUrl,
        currentRemoteAudioUrl = resolvedRemoteAudioUrl,
        mediaCategory = AudioMediaCategory.fromEntryKind(entry.entryKind),
        hasNextQueuedAudio = hasNextQueuedAudio,
        isPlaying = false,
        isBuffering = false,
        positionMs = positionMs,
        durationMs = durationMs,
        playbackSpeed = clampedSpeed,
        skipSilenceEnabled = skipSilenceEnabled,
        globalSkipSilenceEnabled = globalSkipSilenceEnabled,
        volumeBoost = volumeBoost,
        globalVolumeBoost = globalVolumeBoost,
        smartRewindEnabled = smartRewindEnabled,
        sleepTimerMode = SleepTimerMode.Off,
        sleepTimerRemainingSec = null,
        chapters = parsedChapters,
    )

@Suppress("LongParameterList")
internal fun buildPlayEntryState(
    current: PodcastPlayerState,
    entry: InboxEntry,
    bounds: InitialPlaybackBounds,
    resolvedArtworkUrl: String?,
    clampedSpeed: Float,
    skipSilenceEnabled: Boolean,
    globalSkipSilenceEnabled: Boolean,
    hasNextQueuedAudio: Boolean,
    smartRewindEnabled: Boolean,
    parsedChapters: List<PodcastChapter>,
    resolvedRemoteAudioUrl: String? = null,
    volumeBoost: VolumeBoost = VolumeBoost.DEFAULT_FOR_PODCAST,
    globalVolumeBoost: VolumeBoost = volumeBoost,
): PodcastPlayerState =
    current.copy(
        currentEntryId = entry.id,
        currentEpisodeTitle = stripInlineMathDelimiters(entry.title),
        currentPodcastTitle = stripInlineMathDelimiters(entry.feedTitle),
        currentArtworkUrl = resolvedArtworkUrl,
        currentRemoteAudioUrl = resolvedRemoteAudioUrl,
        mediaCategory = AudioMediaCategory.fromEntryKind(entry.entryKind),
        hasNextQueuedAudio = hasNextQueuedAudio,
        isPlaying = true,
        isBuffering = true,
        positionMs = bounds.initialPositionMs,
        durationMs = bounds.estimatedDurationMs,
        playbackSpeed = clampedSpeed,
        skipSilenceEnabled = skipSilenceEnabled,
        globalSkipSilenceEnabled = globalSkipSilenceEnabled,
        volumeBoost = volumeBoost,
        globalVolumeBoost = globalVolumeBoost,
        smartRewindEnabled = smartRewindEnabled,
        chapters = parsedChapters,
    )

@Suppress("LongParameterList")
internal fun buildPlaybackLoadRequest(
    entryId: String,
    episodeTitle: String,
    podcastTitle: String,
    artworkUrl: String?,
    publicArtworkUrl: String?,
    source: String,
    remoteAudioUrl: String?,
    initialPositionMs: Long,
    durationMs: Long,
    speed: Float,
    skipSilenceEnabled: Boolean,
    hasNextQueuedAudio: Boolean,
    volumeBoost: VolumeBoost = VolumeBoost.DEFAULT_FOR_PODCAST,
    mediaCategory: AudioMediaCategory = AudioMediaCategory.SPOKEN_WORD,
    playWhenReady: Boolean = true,
): AudioLoadRequest =
    AudioLoadRequest(
        source = source,
        initialPositionMs = initialPositionMs,
        fallbackDurationMs = durationMs,
        speed = speed,
        skipSilenceEnabled = skipSilenceEnabled,
        volumeBoost = volumeBoost,
        hasNextQueuedAudio = hasNextQueuedAudio,
        mediaCategory = mediaCategory,
        metadata =
            AudioPlaybackMetadata(
                entryId = entryId,
                episodeTitle = stripInlineMathDelimiters(episodeTitle),
                podcastTitle = stripInlineMathDelimiters(podcastTitle),
                artworkUrl = artworkUrl,
                durationMs = durationMs,
                mediaCategory = mediaCategory,
            ),
        playWhenReady = playWhenReady,
        remoteAudioUrl = remoteAudioUrl,
        publicArtworkUrl = publicArtworkUrl,
    )

internal fun buildRetryLoadRequestFromRuntime(
    state: PodcastPlayerState,
    entryId: String,
    runtime: PlaybackSessionRuntime,
    playWhenReady: Boolean = true,
): AudioLoadRequest =
    buildRetryLoadRequest(
        state = state,
        entryId = entryId,
        source = runtime.activeSourceUriOrPath,
        remoteAudioUrl = runtime.activeRemoteAudioUrl,
        publicArtworkUrl = runtime.activePublicArtworkUrl,
        playWhenReady = playWhenReady,
    )

internal fun buildRetryLoadRequest(
    state: PodcastPlayerState,
    entryId: String,
    source: String,
    remoteAudioUrl: String?,
    publicArtworkUrl: String?,
    playWhenReady: Boolean = true,
): AudioLoadRequest =
    buildPlaybackLoadRequest(
        entryId = entryId,
        episodeTitle = state.currentEpisodeTitle,
        podcastTitle = state.currentPodcastTitle,
        artworkUrl = state.currentArtworkUrl,
        publicArtworkUrl = publicArtworkUrl,
        source = source,
        remoteAudioUrl = remoteAudioUrl,
        initialPositionMs = state.positionMs,
        durationMs = state.durationMs,
        speed = state.playbackSpeed,
        skipSilenceEnabled = state.skipSilenceEnabled,
        hasNextQueuedAudio = state.hasNextQueuedAudio,
        volumeBoost = state.volumeBoost,
        mediaCategory = state.mediaCategory,
        playWhenReady = playWhenReady,
    )

internal fun shouldEmitTickState(
    current: PodcastPlayerState,
    nextPos: Long,
    updatedDuration: Long,
    nextSleep: Int?,
): Boolean =
    nextPos / MS_PER_SECOND != current.positionMs / MS_PER_SECOND ||
        updatedDuration != current.durationMs ||
        nextSleep != current.sleepTimerRemainingSec

internal enum class TickEarlyStopAction {
    NONE,
    SLEEP_COUNTDOWN,
    SLEEP_END_OF_CHAPTER,
    SKIP_ENDING,
}

internal fun resolveTickEarlyStopAction(
    state: PodcastPlayerState,
    nextPos: Long,
    updatedDuration: Long,
    nextSleep: Int?,
    runtime: PlaybackSessionRuntime,
): TickEarlyStopAction {
    if (
        state.sleepTimerMode == SleepTimerMode.EndOfChapter &&
            runtime.sleepTimerChapterIndex == null
    ) {
        runtime.sleepTimerChapterIndex = resolveChapterIndexAtPosition(state.chapters, nextPos)
    }
    return evaluateTickEarlyStop(
        state = state,
        nextPos = nextPos,
        updatedDuration = updatedDuration,
        nextSleep = nextSleep,
        armedChapterIndex = runtime.sleepTimerChapterIndex,
        activeSkipEndingMs = runtime.activeSkipEndingMs,
        skipEndingBypassed = runtime.skipEndingBypassed,
    )
}

internal fun evaluateTickEarlyStop(
    state: PodcastPlayerState,
    nextPos: Long,
    updatedDuration: Long,
    nextSleep: Int?,
    armedChapterIndex: Int?,
    activeSkipEndingMs: Long,
    skipEndingBypassed: Boolean,
): TickEarlyStopAction {
    val hitEndOfChapter =
        shouldPauseForEndOfChapter(
            state.sleepTimerMode,
            armedChapterIndex,
            state.chapters,
            nextPos,
        )
    return when {
        hitEndOfChapter -> TickEarlyStopAction.SLEEP_END_OF_CHAPTER
        nextSleep == 0 -> TickEarlyStopAction.SLEEP_COUNTDOWN
        shouldTriggerSkipEnding(
            nextPos,
            updatedDuration,
            activeSkipEndingMs,
            skipEndingBypassed,
        ) -> TickEarlyStopAction.SKIP_ENDING
        else -> TickEarlyStopAction.NONE
    }
}

internal fun applyTickAdvanceState(
    current: PodcastPlayerState,
    nextPos: Long,
    updatedDuration: Long,
    nextSleep: Int?,
): PodcastPlayerState =
    current.copy(
        positionMs = nextPos,
        durationMs = updatedDuration,
        sleepTimerMode = nextSleep?.let(SleepTimerMode::Countdown) ?: current.sleepTimerMode,
        sleepTimerRemainingSec = nextSleep,
    )

internal fun buildSleepTimerStoppedState(
    current: PodcastPlayerState,
    positionMs: Long,
    durationMs: Long,
): PodcastPlayerState =
    current.copy(
        positionMs = positionMs,
        durationMs = durationMs,
        isPlaying = false,
        isBuffering = false,
        sleepTimerMode = SleepTimerMode.Off,
        sleepTimerRemainingSec = null,
    )

internal data class BackendPreparedUpdate(
    val nextState: PodcastPlayerState,
    val shouldSeek: Boolean,
    val introSkipMessage: String?,
    val stillPlaying: Boolean,
    val wasBackendFailed: Boolean = false,
)

internal fun computeBackendPreparedUpdate(
    current: PodcastPlayerState,
    runtime: PlaybackSessionRuntime,
    durationMs: Long,
): BackendPreparedUpdate {
    val wasBackendFailed = runtime.backendFailed
    runtime.backendFailed = false
    val safeDurationMs = durationMs.coerceAtLeast(1_000L)
    val resumeProgress = runtime.pendingResumeProgress
    val estimatedResumeDurationMs = runtime.estimatedResumeDurationMs
    runtime.pendingResumeProgress = null
    runtime.estimatedResumeDurationMs = 0L
    val deferredIntroMs = runtime.pendingSkipIntroMs
    runtime.pendingSkipIntroMs = 0L
    val (correctedPositionMs, shouldSeek) =
        resolvePreparedPosition(
            safeDurationMs = safeDurationMs,
            currentPositionMs = current.positionMs,
            resumeProgress = resumeProgress,
            deferredSkipIntroMs = deferredIntroMs,
            estimatedResumeDurationMs = estimatedResumeDurationMs,
        )
    if (shouldSeek) {
        runtime.skipEndingBypassed =
            shouldBypassSkipEndingOnSeek(
                targetPosMs = correctedPositionMs,
                durationMs = safeDurationMs,
                activeSkipEndingMs = runtime.activeSkipEndingMs,
            )
    }
    val shouldAnnounceIntro = shouldSeek && runtime.announceIntroSkip && resumeProgress == null
    val introMessage =
        if (shouldAnnounceIntro && deferredIntroMs > 0L) {
            formatSkippedIntroMessage((deferredIntroMs / 1_000L).toInt())
        } else {
            null
        }
    val stillPlaying = current.isPlaying
    return BackendPreparedUpdate(
        nextState =
            current.copy(
                isBuffering = false,
                isPlaying = stillPlaying,
                positionMs = correctedPositionMs,
                durationMs = safeDurationMs,
            ),
        shouldSeek = shouldSeek,
        introSkipMessage = introMessage,
        stillPlaying = stillPlaying,
        wasBackendFailed = wasBackendFailed,
    )
}

internal fun applySeekToRuntimeAndState(
    current: PodcastPlayerState,
    runtime: PlaybackSessionRuntime,
    clampedPosMs: Long,
): PodcastPlayerState {
    runtime.pausedAtEpochMs = null
    runtime.pendingResumeProgress = null
    runtime.estimatedResumeDurationMs = 0L
    runtime.pendingSkipIntroMs = 0L
    runtime.skipEndingBypassed =
        shouldBypassSkipEndingOnSeek(clampedPosMs, current.durationMs, runtime.activeSkipEndingMs)
    if (current.sleepTimerMode == SleepTimerMode.EndOfChapter) {
        runtime.sleepTimerChapterIndex =
            resolveChapterIndexAtPosition(current.chapters, clampedPosMs)
    }
    return current.copy(positionMs = clampedPosMs)
}

internal fun resolveUpdatedChaptersFromEntry(
    current: PodcastPlayerState,
    runtime: PlaybackSessionRuntime,
    entry: InboxEntry,
): List<PodcastChapter>? {
    if (current.currentEntryId != entry.id) return null
    if (parseMetadataJsonChapters(entry.metadataJson).isNotEmpty()) {
        runtime.hasStructuredChapters = true
    }
    return extractBestChaptersFromEntry(entry).takeIf { it.isNotEmpty() && it != current.chapters }
}

internal fun resolveUpdatedChaptersFromNotes(
    current: PodcastPlayerState,
    runtime: PlaybackSessionRuntime,
    entryId: String,
    notesCandidates: Array<out String?>,
): List<PodcastChapter>? {
    if (current.currentEntryId != entryId || runtime.hasStructuredChapters) return null
    return resolveChaptersFromNotes(notesCandidates).takeIf {
        it.isNotEmpty() && it != current.chapters
    }
}

internal fun resolveChaptersFromNotes(notesCandidates: Array<out String?>): List<PodcastChapter> =
    notesCandidates
        .filterNotNull()
        .firstNotNullOfOrNull { notes ->
            parseChaptersFromEpisodeNotes(notes).takeIf { it.isNotEmpty() }
        }
        .orEmpty()

internal fun resolveChapterIndexAtPosition(
    chapters: List<PodcastChapter>,
    positionMs: Long,
): Int? = chapters.lastOrNull { it.startMs <= positionMs }?.index

internal data class BackendPlayStateTransition(
    val nextState: PodcastPlayerState,
    val startTicker: Boolean = false,
    val cancelTicker: Boolean = false,
    val clearPausedAt: Boolean = false,
    val becamePaused: Boolean = false,
)

internal fun computeBackendPlayStateTransition(
    current: PodcastPlayerState,
    isNowPlaying: Boolean,
    isNowBuffering: Boolean,
    positionMs: Long,
    durationMs: Long,
): BackendPlayStateTransition? {
    if (!current.hasActiveEpisode) return null
    val safePos = positionMs.coerceAtLeast(0L)
    val safeDur = if (durationMs > 0L) durationMs else current.durationMs
    return when {
        current.isPlaying == isNowPlaying && current.isBuffering == isNowBuffering ->
            if (safeDur != current.durationMs) {
                BackendPlayStateTransition(nextState = current.copy(durationMs = safeDur))
            } else {
                null
            }
        isNowPlaying ->
            BackendPlayStateTransition(
                nextState =
                    current.copy(
                        isPlaying = true,
                        isBuffering = isNowBuffering,
                        positionMs = safePos,
                        durationMs = safeDur,
                    ),
                startTicker = true,
                clearPausedAt = true,
            )
        else ->
            BackendPlayStateTransition(
                nextState =
                    current.copy(
                        isPlaying = false,
                        isBuffering = isNowBuffering,
                        positionMs = safePos,
                        durationMs = safeDur,
                    ),
                cancelTicker = true,
                becamePaused = current.isPlaying,
            )
    }
}

internal data class BackendPlayStateAction(
    val nextState: PodcastPlayerState,
    val startTicker: Boolean = false,
    val cancelTicker: Boolean = false,
    val becamePaused: Boolean = false,
    val smartRewindSeekMs: Long? = null,
)

@Suppress("LongParameterList")
internal fun applyBackendPlayStateToRuntime(
    current: PodcastPlayerState,
    runtime: PlaybackSessionRuntime,
    isNowPlaying: Boolean,
    isNowBuffering: Boolean,
    positionMs: Long,
    durationMs: Long,
    isSuppressed: Boolean,
    nowEpochMs: Long,
    nowMonotonicMs: Long,
): BackendPlayStateAction? {
    if (!current.hasActiveEpisode) return null
    val wasSuppressed = runtime.backendSuppressed
    runtime.backendSuppressed = isSuppressed
    if (isNowPlaying) {
        runtime.backendFailed = false
        runtime.needsBackendLoad = false
        runtime.awaitingPostRestoreSyncReconcile = false
    }
    val transition =
        computeBackendPlayStateTransition(
            current,
            isNowPlaying,
            isNowBuffering,
            positionMs,
            durationMs,
        ) ?: return null
    var nextState = transition.nextState
    var smartRewindSeekMs: Long? = null
    if (transition.clearPausedAt) {
        val pausedAt = runtime.pausedAtEpochMs
        runtime.pausedAtEpochMs = null
        val rewindTarget =
            resolveBackendResumeRewindTarget(
                shouldCheck = (wasSuppressed || !current.isPlaying) && pausedAt != null,
                pausedAt = pausedAt,
                current = current,
                nextState = nextState,
                nowEpochMs = nowEpochMs,
            )
        if (rewindTarget != null) {
            smartRewindSeekMs = rewindTarget
            runtime.skipEndingBypassed =
                shouldBypassSkipEndingOnSeek(
                    targetPosMs = rewindTarget,
                    durationMs = nextState.durationMs,
                    activeSkipEndingMs = runtime.activeSkipEndingMs,
                )
            nextState = nextState.copy(positionMs = rewindTarget)
        }
        runtime.resumeSleepTimerCountdown(nowMonotonicMs)
    }
    if (transition.becamePaused) {
        runtime.pausedAtEpochMs = nowEpochMs
        runtime.lastPositionMutationEpochMs = nowEpochMs
        nextState =
            applyPausedSleepTimerToState(
                state = nextState,
                runtime = runtime,
                pausedSleepSec = runtime.pauseSleepTimerCountdown(nowMonotonicMs),
            )
    }
    return BackendPlayStateAction(
        nextState = nextState,
        startTicker = transition.startTicker,
        cancelTicker = transition.cancelTicker,
        becamePaused = transition.becamePaused,
        smartRewindSeekMs = smartRewindSeekMs,
    )
}

private fun resolveBackendResumeRewindTarget(
    shouldCheck: Boolean,
    pausedAt: Long?,
    current: PodcastPlayerState,
    nextState: PodcastPlayerState,
    nowEpochMs: Long,
): Long? {
    if (!shouldCheck || pausedAt == null) return null
    val target =
        computeSmartRewindTargetMs(
            pausedAtEpochMs = pausedAt,
            smartRewindEnabled = current.smartRewindEnabled,
            nowEpochMs = nowEpochMs,
            currentPositionMs = nextState.positionMs,
            mediaCategory = current.mediaCategory,
        )
    return target?.takeIf { it != nextState.positionMs }
}

internal fun applyPausedSleepTimerToState(
    state: PodcastPlayerState,
    runtime: PlaybackSessionRuntime,
    pausedSleepSec: Int?,
): PodcastPlayerState {
    if (pausedSleepSec == null || state.sleepTimerMode !is SleepTimerMode.Countdown) return state
    return if (pausedSleepSec <= 0) {
        runtime.clearSleepTimerCountdown()
        state.copy(sleepTimerMode = SleepTimerMode.Off, sleepTimerRemainingSec = null)
    } else {
        state.copy(
            sleepTimerMode = SleepTimerMode.Countdown(pausedSleepSec),
            sleepTimerRemainingSec = pausedSleepSec,
        )
    }
}

internal class ControllerBackendListener(private val controller: PodcastPlayerController) :
    AudioBackendListener {
    override fun onPrepared(durationMs: Long) {
        val entryId = controller.state.value.currentEntryId ?: return
        controller.handleBackendPrepared(entryId, durationMs)
    }

    override fun onPlayStateChanged(
        isPlaying: Boolean,
        isBuffering: Boolean,
        positionMs: Long,
        durationMs: Long,
    ) {
        controller.handleBackendPlayState(
            isNowPlaying = isPlaying,
            isNowBuffering = isBuffering,
            positionMs = positionMs,
            durationMs = durationMs,
            isSuppressed = false,
        )
    }

    override fun onPlayStateChanged(
        isPlaying: Boolean,
        isBuffering: Boolean,
        positionMs: Long,
        durationMs: Long,
        isSuppressed: Boolean,
    ) {
        controller.handleBackendPlayState(
            isNowPlaying = isPlaying,
            isNowBuffering = isBuffering,
            positionMs = positionMs,
            durationMs = durationMs,
            isSuppressed = isSuppressed,
        )
    }

    override fun onPositionSeeked(positionMs: Long) {
        controller.handleBackendPositionSeeked(positionMs)
    }

    override fun onSpeedChanged(speed: Float) {
        controller.handleBackendSpeedChanged(speed)
    }

    override fun onCompletion() {
        controller.handleActiveEpisodeFinished()
    }

    override fun onError() {
        onError(detail = null)
    }

    override fun onError(detail: String?) {
        val entryId = controller.state.value.currentEntryId ?: return
        controller.handleBackendError(entryId, detail)
    }
}

internal fun isLocalAudioSource(source: String): Boolean {
    val trimmed = source.trim()
    return trimmed.startsWith("/") || trimmed.startsWith("file:", ignoreCase = true)
}

internal fun formatPlaybackErrorMessage(
    isLocalFileSource: Boolean,
    isDownloading: Boolean,
    detail: String? = null,
): String {
    val cleanDetail = detail?.trim()?.takeIf { it.isNotEmpty() }
    val detailPart = cleanDetail?.let { " ($it)" }.orEmpty()
    return when {
        isLocalFileSource -> "Playback failed for downloaded episode$detailPart"
        isDownloading -> "Streaming failed$detailPart — episode is downloading"
        cleanDetail == null -> PodcastPlayerController.DEFAULT_PLAYBACK_ERROR_MESSAGE
        isTransientStreamingErrorDetail(cleanDetail) ->
            "Playback failed$detailPart — check connection or download episode"
        else -> "Playback failed$detailPart"
    }
}

private fun isTransientStreamingErrorDetail(detail: String): Boolean =
    detail == "network error" ||
        detail == "connection timed out" ||
        detail == "host unreachable" ||
        detail == "server error" ||
        detail.startsWith("HTTP 5")
