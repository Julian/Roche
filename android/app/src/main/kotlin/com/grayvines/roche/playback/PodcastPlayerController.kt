@file:Suppress("MagicNumber")

package com.grayvines.roche.playback

import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.settings.clampPlaybackSpeed
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.VolumeBoost
import com.grayvines.roche.playback.cast.CastAudioSourceResolver
import com.grayvines.roche.playback.cast.CastBridgeCommand
import com.grayvines.roche.playback.cast.CastRemoteMediaState
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class ProgressSaveReason {
    PERIODIC_TICK,
    SEEK_OR_SKIP,
    PAUSE,
    FINISH,
}

data class AudioPlaybackMetadata(
    val entryId: String,
    val episodeTitle: String,
    val podcastTitle: String,
    val artworkUrl: String?,
    val durationMs: Long,
    val mediaCategory: AudioMediaCategory = AudioMediaCategory.SPOKEN_WORD,
)

data class AudioLoadRequest(
    val source: String,
    val initialPositionMs: Long,
    val fallbackDurationMs: Long,
    val speed: Float,
    val skipSilenceEnabled: Boolean = false,
    val volumeBoost: VolumeBoost = VolumeBoost.DEFAULT_FOR_PODCAST,
    val hasNextQueuedAudio: Boolean = false,
    val mediaCategory: AudioMediaCategory = AudioMediaCategory.SPOKEN_WORD,
    val metadata: AudioPlaybackMetadata? = null,
    val playWhenReady: Boolean = true,
    val remoteAudioUrl: String? = null,
    val publicArtworkUrl: String? = null,
)

interface AudioBackendListener {
    fun onPrepared(durationMs: Long)

    fun onPlayStateChanged(
        isPlaying: Boolean,
        isBuffering: Boolean,
        positionMs: Long,
        durationMs: Long,
    )

    fun onPositionSeeked(positionMs: Long)

    fun onSpeedChanged(speed: Float)

    fun onCompletion()

    fun onError()

    fun onError(detail: String?) {
        onError()
    }
}

data class PodcastPlayerState(
    val currentEntryId: String? = null,
    val currentEpisodeTitle: String = "",
    val currentPodcastTitle: String = "",
    val currentArtworkUrl: String? = null,
    val currentRemoteAudioUrl: String? = null,
    val mediaCategory: AudioMediaCategory = AudioMediaCategory.SPOKEN_WORD,
    val hasNextQueuedAudio: Boolean = false,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playbackSpeed: Float = Settings.DEFAULT_PLAYBACK_SPEED,
    val skipSilenceEnabled: Boolean = false,
    val globalSkipSilenceEnabled: Boolean = false,
    val volumeBoost: VolumeBoost = VolumeBoost.DEFAULT_FOR_PODCAST,
    val globalVolumeBoost: VolumeBoost = VolumeBoost.DEFAULT_FOR_PODCAST,
    val smartRewindEnabled: Boolean = true,
    val sleepTimerMode: SleepTimerMode = SleepTimerMode.Off,
    val sleepTimerRemainingSec: Int? = null,
    val chapters: List<PodcastChapter> = emptyList(),
) {
    val hasActiveEpisode: Boolean
        get() = !currentEntryId.isNullOrBlank()

    val progressFraction: Float
        get() =
            if (durationMs <= 0L) {
                0f
            } else {
                (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
            }

    val currentChapter: PodcastChapter?
        get() = chapters.lastOrNull { it.startMs <= positionMs } ?: chapters.firstOrNull()

    val formattedElapsed: String
        get() = formatPlaybackClock(positionMs)

    val formattedRemainingDuration: String
        get() {
            if (durationMs <= 0L) return "--:--"
            val rem = (durationMs - positionMs).coerceAtLeast(0L)
            val adjustedMs = computeSpeedAdjustedRemainingMs(rem, playbackSpeed)
            val roundedUpMs = if (adjustedMs > 0L) (adjustedMs + 999L) / 1_000L * 1_000L else 0L
            return formatPlaybackClock(roundedUpMs)
        }

    val formattedRemaining: String
        get() = if (durationMs <= 0L) "--:--" else "-$formattedRemainingDuration"

    val formattedMiniRemaining: String
        get() =
            formatAdjustedRemaining(
                remMs = (durationMs - positionMs).coerceAtLeast(0L),
                speed = playbackSpeed,
            )

    val sleepTimerRemainingMinutes: Int?
        get() = sleepTimerRemainingSec?.let { ((it + 59) / 60).coerceAtLeast(1) }

    val sleepTimerBadgeLabel: String?
        get() = formatSleepTimerBadge(sleepTimerMode, sleepTimerRemainingMinutes)

    val sleepTimerContentDescription: String
        get() = formatSleepTimerDescription(sleepTimerMode, sleepTimerRemainingMinutes)
}

@Suppress("ComplexInterface")
interface AudioPlayerBackend {
    fun bindListener(listener: AudioBackendListener?) = Unit

    fun loadAndPlay(request: AudioLoadRequest)

    fun play()

    fun pause()

    fun seekTo(positionMs: Long)

    fun setSpeed(speed: Float)

    fun setSkipSilence(enabled: Boolean) = Unit

    fun setVolumeBoost(boost: VolumeBoost) = Unit

    fun updateHasNextQueuedAudio(hasNext: Boolean) = Unit

    fun updateMediaCategory(category: AudioMediaCategory) = Unit

    suspend fun syncPositionFromPlayer(): Long = currentPositionMs()

    suspend fun sendCastBridgeCommand(command: CastBridgeCommand) = Unit

    fun currentPositionMs(): Long

    fun release()

    /**
     * Detaches local backend state/connection after an external MediaSession/service stop without
     * sending a redundant stop-and-release command back to the service.
     */
    fun detachAfterExternalStop() = Unit
}

class PodcastPlayerController(
    private val scope: CoroutineScope,
    private val backend: AudioPlayerBackend = NoOpAudioPlayerBackend(),
    private val onProgressChanged: (entryId: String, progress: Double) -> Unit = { _, _ -> },
    private val onProgressSaved:
        (entryId: String, progress: Double, reason: ProgressSaveReason) -> Unit =
        { entryId, progress, _ ->
            onProgressChanged(entryId, progress)
        },
    private val onEpisodeCompleted: (controller: PodcastPlayerController, entryId: String) -> Unit =
        { _, _ ->
        },
    private val onSkipToNextRequested: (controller: PodcastPlayerController) -> Unit = {},
    private val onSpeedChangedFromSession:
        (controller: PodcastPlayerController, speed: Float) -> Unit =
        { _, _ ->
        },
    private val onPlaybackError: (String) -> Unit = {},
    private val isEntryDownloading: (String) -> Boolean = { false },
) {
    private val _state = MutableStateFlow(PodcastPlayerState())
    val state: StateFlow<PodcastPlayerState> = _state.asStateFlow()

    @Volatile private var tickerJob: Job? = null
    private val runtime = PlaybackSessionRuntime()
    @Volatile private var skipSilenceSyncedOnce: Boolean = false
    @Volatile private var volumeBoostSyncedOnce: Boolean = false
    @Volatile internal var hasBackgroundObserver: Boolean = false
    internal val settingsSyncLock: Any = Any()
    private val uiErrorListeners = CopyOnWriteArraySet<(String) -> Unit>()
    private val castConnectConflictListeners =
        CopyOnWriteArraySet<(deviceName: String, remoteMedia: CastRemoteMediaState) -> Unit>()

    private val backendListener: AudioBackendListener = ControllerBackendListener(this)

    val activeRemoteAudioUrl: String?
        get() = runtime.activeRemoteAudioUrl

    internal val activeSourceUriOrPath: String
        get() = runtime.activeSourceUriOrPath

    internal val isBackendFailed: Boolean
        get() = runtime.backendFailed

    init {
        backend.bindListener(backendListener)
    }

    internal fun setUiErrorListener(listener: ((String) -> Unit)?) {
        if (listener != null) {
            uiErrorListeners.add(listener)
        }
    }

    internal fun clearUiErrorListener(listener: (String) -> Unit) {
        uiErrorListeners.remove(listener)
    }

    internal fun setCastConnectConflictListener(
        listener: (deviceName: String, remoteMedia: CastRemoteMediaState) -> Unit
    ) {
        castConnectConflictListeners.add(listener)
    }

    internal fun clearCastConnectConflictListener(
        listener: (deviceName: String, remoteMedia: CastRemoteMediaState) -> Unit
    ) {
        castConnectConflictListeners.remove(listener)
    }

    internal fun emitCastConnectConflict(deviceName: String, remoteMedia: CastRemoteMediaState) {
        castConnectConflictListeners.forEach { it.invoke(deviceName, remoteMedia) }
    }

    internal suspend fun sendCastBridgeCommand(command: CastBridgeCommand) {
        backend.sendCastBridgeCommand(command)
    }

    internal fun emitUiMessage(message: String) {
        onPlaybackError(message)
        uiErrorListeners.forEach { it.invoke(message) }
    }

    internal fun handleBackendPlayState(
        isNowPlaying: Boolean,
        isNowBuffering: Boolean,
        positionMs: Long,
        durationMs: Long,
    ) {
        val transition =
            computeBackendPlayStateTransition(
                current = _state.value,
                isNowPlaying = isNowPlaying,
                isNowBuffering = isNowBuffering,
                positionMs = positionMs,
                durationMs = durationMs,
            ) ?: return
        if (transition.clearPausedAt) runtime.pausedAtEpochMs = null
        if (transition.cancelTicker) tickerJob?.cancel()
        if (transition.becamePaused) runtime.pausedAtEpochMs = System.currentTimeMillis()
        _state.value = transition.nextState
        if (transition.startTicker) startTicker()
        if (transition.becamePaused) persistCurrentProgress(ProgressSaveReason.PAUSE)
    }

    internal fun handleBackendPositionSeeked(positionMs: Long) {
        val current = _state.value
        if (!current.hasActiveEpisode) return
        val clamped = positionMs.coerceIn(0L, current.durationMs.coerceAtLeast(1L))
        if (abs(clamped - current.positionMs) < EXTERNAL_SEEK_DELTA_MS) return
        runtime.pendingSkipIntroMs = 0L
        runtime.skipEndingBypassed =
            shouldBypassSkipEndingOnSeek(clamped, current.durationMs, runtime.activeSkipEndingMs)
        syncSleepTimerChapterForPosition(current, clamped)
        _state.update { it.copy(positionMs = clamped) }
        persistCurrentProgress(ProgressSaveReason.SEEK_OR_SKIP)
    }

    internal fun handleBackendSpeedChanged(speed: Float) {
        if (!_state.value.hasActiveEpisode) return
        val clamped = clampPlaybackSpeed(speed)
        val currentSpeed = _state.value.playbackSpeed
        if (abs(clamped - currentSpeed) <= SPEED_CHANGE_EPSILON) return
        // Do not let Chromecast's 2.0x hardware ceiling overwrite a user's saved >2.0x speed.
        if (isCastClampedSpeedEcho(requestedSpeed = currentSpeed, reportedSpeed = clamped)) return
        _state.update { it.copy(playbackSpeed = clamped) }
        onSpeedChangedFromSession(this, clamped)
    }

    internal fun handleCastPlaybackRejected(message: String) {
        runtime.backendFailed = true
        tickerJob?.cancel()
        _state.update { it.copy(isBuffering = false, isPlaying = false) }
        emitUiMessage(message)
    }

    fun playEntry(
        entry: InboxEntry,
        sourceUriOrPath: String,
        speed: Float,
        skipSilenceEnabled: Boolean,
        hasNextQueuedAudio: Boolean = _state.value.hasNextQueuedAudio,
        smartRewindEnabled: Boolean = _state.value.smartRewindEnabled,
        remoteAudioUrl: String? = CastAudioSourceResolver.resolveEntryPublicAudioUrl(entry),
        skipIntroSecs: Int = 0,
        skipEndingSecs: Int = 0,
        globalSkipSilenceEnabled: Boolean = skipSilenceEnabled,
        announceIntroSkip: Boolean = true,
        volumeBoost: VolumeBoost = _state.value.volumeBoost,
        globalVolumeBoost: VolumeBoost = _state.value.globalVolumeBoost,
        initialPositionMsOverride: Long? = null,
        durationMsOverride: Long? = null,
    ) {
        tickerJob?.cancel()
        val resolvedRemoteAudioUrl =
            CastAudioSourceResolver.resolvePublicAudioUrl(remoteAudioUrl, fallbackSource = null)
        val prepared =
            prepareRuntimeForPlayEntry(
                runtime = runtime,
                entry = entry,
                sourceUriOrPath = sourceUriOrPath,
                remoteAudioUrl = resolvedRemoteAudioUrl,
                skipIntroSecs = skipIntroSecs,
                skipEndingSecs = skipEndingSecs,
                sleepTimerMode = _state.value.sleepTimerMode,
                announceIntroSkip = announceIntroSkip,
                initialPositionMsOverride = initialPositionMsOverride,
                durationMsOverride = durationMsOverride,
            )
        var nextState = _state.value
        _state.update { current ->
            buildPlayEntryState(
                    current = current,
                    entry = entry,
                    bounds = prepared.bounds,
                    resolvedArtworkUrl = prepared.resolvedArtworkUrl,
                    resolvedRemoteAudioUrl = resolvedRemoteAudioUrl,
                    clampedSpeed = clampPlaybackSpeed(speed),
                    skipSilenceEnabled = skipSilenceEnabled,
                    globalSkipSilenceEnabled = globalSkipSilenceEnabled,
                    hasNextQueuedAudio = hasNextQueuedAudio,
                    smartRewindEnabled = smartRewindEnabled,
                    parsedChapters = prepared.parsedChapters,
                    volumeBoost = volumeBoost,
                    globalVolumeBoost = globalVolumeBoost,
                )
                .also { nextState = it }
        }
        val announceIntro =
            shouldAnnounceInitialIntroSkip(
                announceIntroSkip,
                initialPositionMsOverride != null,
                prepared.bounds,
                entry,
            )
        if (announceIntro) {
            emitUiMessage(
                formatSkippedIntroMessage((prepared.bounds.initialPositionMs / 1_000L).toInt())
            )
        }
        backend.loadAndPlay(
            buildRetryLoadRequest(
                nextState,
                entry.id,
                sourceUriOrPath,
                resolvedRemoteAudioUrl,
                prepared.publicArtworkUrl,
            )
        )
    }

    internal fun handleBackendError(entryId: String, detail: String? = null) {
        if (_state.value.currentEntryId != entryId) return
        runtime.backendFailed = true
        tickerJob?.cancel()
        _state.update { it.copy(isBuffering = false, isPlaying = false) }
        emitUiMessage(
            formatPlaybackErrorMessage(
                isLocalFileSource = isLocalAudioSource(runtime.activeSourceUriOrPath),
                isDownloading = isEntryDownloading(entryId),
                detail = detail,
            )
        )
    }

    internal fun handleBackendPrepared(entryId: String, durationMs: Long) {
        if (_state.value.currentEntryId != entryId) return
        runtime.backendFailed = false
        val safeDurationMs = durationMs.coerceAtLeast(1_000L)
        val resumeProgress = runtime.pendingResumeProgress
        runtime.pendingResumeProgress = null
        val deferredIntroMs = runtime.pendingSkipIntroMs
        runtime.pendingSkipIntroMs = 0L
        val (correctedPositionMs, shouldSeek) =
            resolvePreparedPosition(
                safeDurationMs = safeDurationMs,
                currentPositionMs = _state.value.positionMs,
                resumeProgress = resumeProgress,
                deferredSkipIntroMs = deferredIntroMs,
            )
        if (shouldSeek) {
            backend.seekTo(correctedPositionMs)
            if (runtime.announceIntroSkip && resumeProgress == null && deferredIntroMs > 0L) {
                emitUiMessage(formatSkippedIntroMessage((deferredIntroMs / 1_000L).toInt()))
            }
        }
        val stillPlaying = _state.value.isPlaying
        if (!stillPlaying) backend.pause()
        _state.update {
            it.copy(
                isBuffering = false,
                isPlaying = stillPlaying,
                positionMs = correctedPositionMs,
                durationMs = safeDurationMs,
            )
        }
        if (stillPlaying) startTicker()
    }

    fun updateSkipTrimSettings(
        skipIntroSecs: Int,
        skipEndingSecs: Int,
        bypassCurrentOutro: Boolean = false,
    ) {
        runtime.updateSkipTrimSettings(
            state = _state.value,
            skipIntroSecs = skipIntroSecs,
            skipEndingSecs = skipEndingSecs,
            bypassCurrentOutro = bypassCurrentOutro,
        )
    }

    internal fun consumeLastSkippedOutroSecs(): Int? = runtime.consumeLastSkippedOutroSecs()

    internal fun consumePauseAfterCompletion(): Boolean = runtime.consumePauseAfterCompletion()

    fun updateHasNextQueuedAudio(hasNext: Boolean) {
        if (_state.value.hasNextQueuedAudio != hasNext) {
            backend.updateHasNextQueuedAudio(hasNext)
            _state.update { it.copy(hasNextQueuedAudio = hasNext) }
        }
    }

    fun updateMediaCategory(category: AudioMediaCategory) {
        if (_state.value.mediaCategory != category) {
            backend.updateMediaCategory(category)
            _state.update { it.copy(mediaCategory = category) }
        }
    }

    fun updateSmartRewindEnabled(enabled: Boolean) {
        if (_state.value.smartRewindEnabled != enabled) {
            _state.update { it.copy(smartRewindEnabled = enabled) }
        }
    }

    fun updateGlobalSkipSilenceEnabled(enabled: Boolean) {
        if (_state.value.globalSkipSilenceEnabled != enabled) {
            _state.update { it.copy(globalSkipSilenceEnabled = enabled) }
        }
    }

    fun updateGlobalVolumeBoost(boost: VolumeBoost) {
        if (_state.value.globalVolumeBoost != boost) {
            _state.update { it.copy(globalVolumeBoost = boost) }
        }
    }

    fun refreshChaptersFromEntry(entry: InboxEntry) {
        if (_state.value.currentEntryId != entry.id) return
        val structured = parseMetadataJsonChapters(entry.metadataJson)
        if (structured.isNotEmpty()) {
            runtime.hasStructuredChapters = true
        }
        val updated = extractBestChaptersFromEntry(entry)
        if (updated.isNotEmpty() && updated != _state.value.chapters) {
            _state.update { it.copy(chapters = updated) }
        }
    }

    fun refreshChaptersFromNotes(entryId: String, vararg notesCandidates: String?) {
        if (_state.value.currentEntryId != entryId || runtime.hasStructuredChapters) return
        val updated = resolveChaptersFromNotes(notesCandidates)
        if (updated.isNotEmpty() && updated != _state.value.chapters) {
            _state.update { it.copy(chapters = updated) }
        }
    }

    fun togglePlayPause(
        smartRewindEnabled: Boolean = _state.value.smartRewindEnabled,
        nowEpochMs: Long = System.currentTimeMillis(),
    ) {
        val current = _state.value
        if (!current.hasActiveEpisode) return
        if (current.isPlaying) {
            pausePlaybackInternal(nowEpochMs = nowEpochMs)
        } else {
            consumeSmartRewindTargetMs(
                    smartRewindEnabled = smartRewindEnabled,
                    nowEpochMs = nowEpochMs,
                )
                ?.let { target ->
                    backend.seekTo(target)
                    _state.update { it.copy(positionMs = target) }
                }
            if (runtime.backendFailed) {
                reloadAfterError()
            } else {
                backend.play()
                _state.update { it.copy(isPlaying = true) }
                startTicker()
            }
        }
    }

    internal fun consumeSmartRewindTargetMs(
        smartRewindEnabled: Boolean = _state.value.smartRewindEnabled,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): Long? {
        val pausedAt = runtime.pausedAtEpochMs
        runtime.pausedAtEpochMs = null
        val snapshot = _state.value
        return computeSmartRewindTargetMs(
            pausedAtEpochMs = pausedAt,
            smartRewindEnabled = smartRewindEnabled,
            nowEpochMs = nowEpochMs,
            currentPositionMs = snapshot.positionMs,
            mediaCategory = snapshot.mediaCategory,
        )
    }

    internal fun requestSkipToNext() {
        onSkipToNextRequested(this)
    }

    private fun reloadAfterError() {
        val refreshed = _state.value
        val entryId = refreshed.currentEntryId ?: return
        runtime.backendFailed = false
        _state.update { it.copy(isBuffering = true, isPlaying = true) }
        backend.loadAndPlay(
            buildRetryLoadRequest(
                state = refreshed,
                entryId = entryId,
                source = runtime.activeSourceUriOrPath,
                remoteAudioUrl = runtime.activeRemoteAudioUrl,
                publicArtworkUrl = runtime.activePublicArtworkUrl,
            )
        )
    }

    private fun pausePlaybackInternal(nowEpochMs: Long) {
        tickerJob?.cancel()
        runtime.pausedAtEpochMs = nowEpochMs
        _state.update { it.copy(isPlaying = false) }
        backend.pause()
        persistCurrentProgress(ProgressSaveReason.PAUSE)
    }

    fun seekToFraction(fraction: Float) {
        val current = _state.value
        if (!current.hasActiveEpisode || current.durationMs <= 0L) return
        val targetMs = (current.durationMs * fraction.coerceIn(0f, 1f)).roundToLong()
        seekToMs(targetMs)
    }

    fun seekToMs(positionMs: Long) {
        val current = _state.value
        if (!current.hasActiveEpisode) return
        val clamped = positionMs.coerceIn(0L, current.durationMs.coerceAtLeast(1L))
        runtime.pendingSkipIntroMs = 0L
        runtime.skipEndingBypassed =
            shouldBypassSkipEndingOnSeek(clamped, current.durationMs, runtime.activeSkipEndingMs)
        syncSleepTimerChapterForPosition(current, clamped)
        // Update state before backend.seekTo so synchronous Media3 discontinuity callbacks
        // are recognized as self-echoes by handleBackendPositionSeeked.
        _state.update { it.copy(positionMs = clamped) }
        backend.seekTo(clamped)
        persistCurrentProgress(ProgressSaveReason.SEEK_OR_SKIP)
    }

    fun skipBySeconds(deltaSeconds: Int) {
        val current = _state.value
        if (!current.hasActiveEpisode) return
        val target =
            (current.positionMs + deltaSeconds * 1_000L).coerceIn(
                0L,
                current.durationMs.coerceAtLeast(1L),
            )
        seekToMs(target)
    }

    fun setPlaybackSpeed(speed: Float) {
        val clamped = clampPlaybackSpeed(speed)
        // Update state before backend.setSpeed so synchronous Media3 parameter callbacks
        // are recognized as self-echoes by handleBackendSpeedChanged.
        _state.update { it.copy(playbackSpeed = clamped) }
        backend.setSpeed(clamped)
    }

    fun setSkipSilence(enabled: Boolean) {
        skipSilenceSyncedOnce = true
        backend.setSkipSilence(enabled)
        _state.update { it.copy(skipSilenceEnabled = enabled) }
    }

    internal fun syncSkipSilenceFromSettings(enabled: Boolean) {
        if (!skipSilenceSyncedOnce || _state.value.skipSilenceEnabled != enabled) {
            setSkipSilence(enabled)
        }
    }

    fun setVolumeBoost(boost: VolumeBoost) {
        volumeBoostSyncedOnce = true
        backend.setVolumeBoost(boost)
        _state.update { it.copy(volumeBoost = boost) }
    }

    internal fun syncVolumeBoostFromSettings(boost: VolumeBoost) {
        if (!volumeBoostSyncedOnce || _state.value.volumeBoost != boost) {
            setVolumeBoost(boost)
        }
    }

    fun setSleepTimerMode(mode: SleepTimerMode) {
        val (normalized, remainingSec) = normalizeSleepTimerMode(mode)
        runtime.sleepTimerChapterIndex =
            if (normalized == SleepTimerMode.EndOfChapter) {
                _state.value.currentChapter?.index
            } else {
                null
            }
        _state.update {
            it.copy(sleepTimerMode = normalized, sleepTimerRemainingSec = remainingSec)
        }
    }

    private fun syncSleepTimerChapterForPosition(state: PodcastPlayerState, posMs: Long) {
        if (state.sleepTimerMode == SleepTimerMode.EndOfChapter) {
            runtime.sleepTimerChapterIndex = resolveChapterIndexAtPosition(state.chapters, posMs)
        }
    }

    internal fun flushCurrentProgressIfNeeded() {
        val s = _state.value
        val hasValidBounds = s.positionMs > 0L && s.durationMs > 0L
        if (!s.isBuffering && s.hasActiveEpisode && hasValidBounds) {
            persistCurrentProgress(ProgressSaveReason.SEEK_OR_SKIP)
        }
    }

    internal fun cancelAutoTickerForTest() {
        tickerJob?.cancel()
    }

    fun stopAndClear() {
        resetControllerState(releaseBackend = true)
    }

    /**
     * Resets controller state after an external MediaSession/service stop and detaches the backend
     * locally without calling [AudioPlayerBackend.release], preventing a redundant STOP_AND_RELEASE
     * loop back to the service.
     */
    internal fun clearStateAfterExternalStop() {
        resetControllerState(releaseBackend = false)
    }

    private fun resetControllerState(releaseBackend: Boolean) {
        tickerJob?.cancel()
        runtime.reset()
        if (releaseBackend) backend.release() else backend.detachAfterExternalStop()
        _state.value = PodcastPlayerState()
    }

    fun releaseController() {
        stopAndClear()
        skipSilenceSyncedOnce = false
        volumeBoostSyncedOnce = false
        backend.bindListener(null)
    }

    internal fun handleActiveEpisodeFinished() {
        val snapshotBeforeFinish = _state.value
        val completedId = snapshotBeforeFinish.currentEntryId ?: return
        tickerJob?.cancel()
        runtime.clearEpisodeCompletionFlags()
        val pauseForSleep =
            snapshotBeforeFinish.sleepTimerMode == SleepTimerMode.EndOfEpisode ||
                snapshotBeforeFinish.sleepTimerMode == SleepTimerMode.EndOfChapter
        when {
            pauseForSleep -> {
                finishWithSleepTimerPause(completedId, snapshotBeforeFinish.durationMs)
            }
            snapshotBeforeFinish.hasNextQueuedAudio -> {
                // Keep the active MediaSession / foreground service alive while transitioning to
                // the
                // next queued episode so Android 12+ never rejects background transition starts.
                backend.pause()
                _state.update { it.copy(isBuffering = true, positionMs = it.durationMs) }
                onEpisodeCompleted(this, completedId)
            }
            else -> {
                _state.update { it.copy(isPlaying = false, positionMs = it.durationMs) }
                onEpisodeCompleted(this, completedId)
                if (_state.value.currentEntryId == completedId && !_state.value.isPlaying) {
                    backend.release()
                }
            }
        }
    }

    private fun finishWithSleepTimerPause(completedId: String, durationMs: Long) {
        runtime.sleepTimerChapterIndex = null
        runtime.pauseAfterCompletion = true
        backend.pause()
        _state.update { buildSleepTimerStoppedState(it, durationMs, durationMs) }
        onEpisodeCompleted(this, completedId)
        if (!hasBackgroundObserver) {
            persistCurrentProgress(ProgressSaveReason.FINISH)
            emitUiMessage(SLEEP_TIMER_END_OF_EPISODE_MESSAGE)
            if (_state.value.currentEntryId == completedId && !_state.value.isPlaying) {
                backend.release()
            }
        }
    }

    private fun persistCurrentProgress(reason: ProgressSaveReason) {
        val s = _state.value
        val entryId = s.currentEntryId ?: return
        if (s.durationMs <= 0L) return
        val progress = (s.positionMs.toDouble() / s.durationMs.toDouble()).coerceIn(0.0, 1.0)
        if (
            reason == ProgressSaveReason.PERIODIC_TICK &&
                !runtime.shouldPersistPeriodic(entryId, progress, MIN_PERIODIC_PROGRESS_DELTA)
        ) {
            return
        }
        runtime.recordPersisted(entryId, progress)
        onProgressSaved(entryId, progress, reason)
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            var tickCount = 0
            while (isActive && _state.value.isPlaying) {
                withContext(Dispatchers.Default) { delay(1_000L) }
                backend.syncPositionFromPlayer()
                tickCount++
                if (!advanceSingleTick(tickCount)) {
                    break
                }
            }
        }
    }

    internal fun advanceSingleTick(tickCount: Int): Boolean {
        val s = _state.value
        if (!s.isPlaying) return false
        val nextPos = backend.currentPositionMs().coerceAtLeast(0L)
        val updatedDuration = maxOf(s.durationMs, nextPos)
        val nextSleep = s.sleepTimerRemainingSec?.let { (it - 1).coerceAtLeast(0) }
        if (handleTickEarlyStop(s, nextPos, updatedDuration, nextSleep)) return false
        if (shouldEmitTickState(s, nextPos, updatedDuration, nextSleep)) {
            _state.update { applyTickAdvanceState(it, nextPos, updatedDuration, nextSleep) }
        }
        if (nextPos != s.positionMs && tickCount % PERIODIC_CHECKPOINT_TICKS == 0) {
            persistCurrentProgress(ProgressSaveReason.PERIODIC_TICK)
        }
        return true
    }

    private fun handleTickEarlyStop(
        s: PodcastPlayerState,
        nextPos: Long,
        updatedDuration: Long,
        nextSleep: Int?,
    ): Boolean {
        val action =
            resolveTickEarlyStopAction(
                state = s,
                nextPos = nextPos,
                updatedDuration = updatedDuration,
                nextSleep = nextSleep,
                runtime = runtime,
            )
        return when (action) {
            TickEarlyStopAction.NONE -> {
                false
            }
            TickEarlyStopAction.SLEEP_COUNTDOWN,
            TickEarlyStopAction.SLEEP_END_OF_CHAPTER -> {
                stopForSleepTimer(nextPos, updatedDuration)
                if (action == TickEarlyStopAction.SLEEP_END_OF_CHAPTER) {
                    emitUiMessage("Sleep timer: paused at end of chapter")
                }
                true
            }
            TickEarlyStopAction.SKIP_ENDING -> {
                val outroSecs = (runtime.activeSkipEndingMs / 1_000L).toInt()
                runtime.lastSkippedOutroSecs = outroSecs
                if (!hasBackgroundObserver) emitUiMessage(formatSkippedOutroMessage(outroSecs))
                handleActiveEpisodeFinished()
                true
            }
        }
    }

    private fun stopForSleepTimer(nextPos: Long, updatedDuration: Long) {
        runtime.sleepTimerChapterIndex = null
        runtime.pausedAtEpochMs = System.currentTimeMillis()
        _state.update { buildSleepTimerStoppedState(it, nextPos, updatedDuration) }
        backend.pause()
        persistCurrentProgress(ProgressSaveReason.PAUSE)
    }

    companion object {
        internal const val DEFAULT_PLAYBACK_ERROR_MESSAGE =
            "Playback failed — check connection or download episode"
        internal const val SLEEP_TIMER_END_OF_EPISODE_MESSAGE =
            "Sleep timer: paused at end of episode"
        internal const val PERIODIC_CHECKPOINT_TICKS = 15

        internal fun isCastClampedSpeedEcho(requestedSpeed: Float, reportedSpeed: Float): Boolean =
            requestedSpeed > MAX_CAST_SPEED + SPEED_CHANGE_EPSILON &&
                abs(reportedSpeed - MAX_CAST_SPEED) <= SPEED_CHANGE_EPSILON
    }
}

private const val MIN_PERIODIC_PROGRESS_DELTA = 0.005
private const val EXTERNAL_SEEK_DELTA_MS = 1_000L
private const val SPEED_CHANGE_EPSILON = 0.001f
private const val MAX_CAST_SPEED = 2.0f

internal class PlaybackSessionRuntime {
    @Volatile var pausedAtEpochMs: Long? = null
    @Volatile var pendingResumeProgress: Double? = null
    @Volatile var pendingSkipIntroMs: Long = 0L
    @Volatile var announceIntroSkip: Boolean = true
    @Volatile var activeSkipEndingMs: Long = 0L
    @Volatile var skipEndingBypassed: Boolean = false
    @Volatile var lastSkippedOutroSecs: Int? = null
    @Volatile var pauseAfterCompletion: Boolean = false
    @Volatile var sleepTimerChapterIndex: Int? = null
    @Volatile var activeSourceUriOrPath: String = ""
    @Volatile var activeRemoteAudioUrl: String? = null
    @Volatile var activePublicArtworkUrl: String? = null
    @Volatile var backendFailed: Boolean = false
    @Volatile var lastPersistedEntryId: String? = null
    @Volatile var lastPersistedProgress: Double = -1.0
    @Volatile var hasStructuredChapters: Boolean = false

    @Suppress("LongParameterList")
    fun prepareForEntry(
        entry: InboxEntry,
        bounds: InitialPlaybackBounds,
        skipEndingMs: Long,
        sleepTimerMode: SleepTimerMode,
        parsedChapters: List<PodcastChapter>,
        hasStructuredChapters: Boolean = false,
        sourceUriOrPath: String,
        remoteAudioUrl: String?,
        publicArtworkUrl: String?,
        announceIntroSkip: Boolean = true,
    ) {
        pendingResumeProgress = bounds.pendingResume
        pendingSkipIntroMs = bounds.pendingSkipIntroMs
        this.announceIntroSkip = announceIntroSkip
        this.hasStructuredChapters = hasStructuredChapters
        activeSkipEndingMs = skipEndingMs
        skipEndingBypassed = false
        lastSkippedOutroSecs = null
        pauseAfterCompletion = false
        sleepTimerChapterIndex =
            if (sleepTimerMode == SleepTimerMode.EndOfChapter) {
                parsedChapters.lastOrNull { it.startMs <= bounds.initialPositionMs }?.index
            } else {
                null
            }
        pausedAtEpochMs = null
        activeSourceUriOrPath = sourceUriOrPath
        activeRemoteAudioUrl = remoteAudioUrl
        activePublicArtworkUrl = publicArtworkUrl
        backendFailed = false
        lastPersistedEntryId = entry.id
        lastPersistedProgress = entry.readProgress.coerceIn(0.0, 1.0)
    }

    fun clearEpisodeCompletionFlags() {
        pendingResumeProgress = null
        pendingSkipIntroMs = 0L
        skipEndingBypassed = false
    }

    fun updateSkipTrimSettings(
        state: PodcastPlayerState,
        skipIntroSecs: Int,
        skipEndingSecs: Int,
        bypassCurrentOutro: Boolean,
    ) {
        val nextEndingMs = clampSkipTrimMs(skipEndingSecs)
        val endingChanged = nextEndingMs != activeSkipEndingMs
        activeSkipEndingMs = nextEndingMs
        if (endingChanged || bypassCurrentOutro) {
            skipEndingBypassed =
                resolveSkipEndingBypass(
                    hasActiveEpisode = state.hasActiveEpisode,
                    positionMs = state.positionMs,
                    durationMs = state.durationMs,
                    nextEndingMs = nextEndingMs,
                    bypassCurrentOutro = bypassCurrentOutro,
                )
        }
        if (pendingSkipIntroMs > 0L) {
            pendingSkipIntroMs = clampSkipTrimMs(skipIntroSecs)
        }
    }

    fun consumeLastSkippedOutroSecs(): Int? = lastSkippedOutroSecs.also {
        lastSkippedOutroSecs = null
    }

    fun consumePauseAfterCompletion(): Boolean = pauseAfterCompletion.also {
        pauseAfterCompletion = false
    }

    fun shouldPersistPeriodic(entryId: String, progress: Double, minDelta: Double): Boolean =
        lastPersistedEntryId != entryId ||
            abs(progress - lastPersistedProgress) >= minDelta ||
            progress >= 0.98

    fun recordPersisted(entryId: String, progress: Double) {
        lastPersistedEntryId = entryId
        lastPersistedProgress = progress
    }

    fun reset() {
        pausedAtEpochMs = null
        pendingResumeProgress = null
        pendingSkipIntroMs = 0L
        announceIntroSkip = true
        activeSkipEndingMs = 0L
        skipEndingBypassed = false
        lastSkippedOutroSecs = null
        pauseAfterCompletion = false
        sleepTimerChapterIndex = null
        activeSourceUriOrPath = ""
        activeRemoteAudioUrl = null
        activePublicArtworkUrl = null
        backendFailed = false
        lastPersistedEntryId = null
        lastPersistedProgress = -1.0
        hasStructuredChapters = false
    }
}
