@file:Suppress("TooManyFunctions", "MagicNumber")

package com.grayvines.roche.playback

import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.settings.clampPlaybackSpeed
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.playback.cast.CastAudioSourceResolver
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
)

data class AudioLoadRequest(
    val source: String,
    val initialPositionMs: Long,
    val fallbackDurationMs: Long,
    val speed: Float,
    val skipSilenceEnabled: Boolean = false,
    val hasNextQueuedAudio: Boolean = false,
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
}

data class PodcastPlayerState(
    val currentEntryId: String? = null,
    val currentEpisodeTitle: String = "",
    val currentPodcastTitle: String = "",
    val currentArtworkUrl: String? = null,
    val hasNextQueuedAudio: Boolean = false,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playbackSpeed: Float = Settings.DEFAULT_PLAYBACK_SPEED,
    val skipSilenceEnabled: Boolean = false,
    val smartRewindEnabled: Boolean = true,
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

    val formattedRemaining: String
        get() {
            val rem = (durationMs - positionMs).coerceAtLeast(0L)
            return "-${formatPlaybackClock(rem)}"
        }

    val formattedMiniRemaining: String
        get() =
            formatAdjustedRemaining(
                remMs = (durationMs - positionMs).coerceAtLeast(0L),
                speed = playbackSpeed,
            )

    val formattedSpeedAdjustedRemaining: String
        get() = "$formattedMiniRemaining (at ${formatPlaybackSpeedLabel(playbackSpeed)})"

    val sleepTimerRemainingMinutes: Int?
        get() = sleepTimerRemainingSec?.let { ((it + 59) / 60).coerceAtLeast(1) }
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

    fun updateHasNextQueuedAudio(hasNext: Boolean) = Unit

    fun updateMetadata(metadata: AudioPlaybackMetadata?) = Unit

    suspend fun syncPositionFromPlayer(): Long = currentPositionMs()

    fun currentPositionMs(): Long

    fun durationMs(): Long

    fun isPlaying(): Boolean

    fun release()

    /**
     * Detaches local backend state/connection after an external MediaSession/service stop without
     * sending a redundant stop-and-release command back to the service.
     */
    fun detachAfterExternalStop() = Unit
}

@Suppress("LongParameterList")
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
) {
    private val _state = MutableStateFlow(PodcastPlayerState())
    val state: StateFlow<PodcastPlayerState> = _state.asStateFlow()

    @Volatile private var tickerJob: Job? = null
    @Volatile private var pausedAtEpochMs: Long? = null
    @Volatile private var pendingResumeProgress: Double? = null
    @Volatile private var pendingSkipIntroMs: Long = 0L
    @Volatile private var activeSkipEndingMs: Long = 0L
    @Volatile private var skipEndingBypassed: Boolean = false
    @Volatile private var lastSkippedOutroSecs: Int? = null
    @Volatile private var activeSourceUriOrPath: String = ""
    @Volatile private var activeRemoteAudioUrl: String? = null
    @Volatile private var activePublicArtworkUrl: String? = null
    @Volatile private var backendFailed: Boolean = false
    @Volatile private var skipSilenceSyncedOnce: Boolean = false
    @Volatile private var lastPersistedEntryId: String? = null
    @Volatile private var lastPersistedProgress: Double = -1.0
    @Volatile internal var hasBackgroundObserver: Boolean = false
    internal val settingsSyncLock: Any = Any()
    private val uiErrorListeners = CopyOnWriteArraySet<(String) -> Unit>()

    private val backendListener =
        object : AudioBackendListener {
            override fun onPrepared(durationMs: Long) {
                val entryId = _state.value.currentEntryId ?: return
                handleBackendPrepared(entryId, durationMs)
            }

            override fun onPlayStateChanged(
                isPlaying: Boolean,
                isBuffering: Boolean,
                positionMs: Long,
                durationMs: Long,
            ) {
                handleBackendPlayState(isPlaying, isBuffering, positionMs, durationMs)
            }

            override fun onPositionSeeked(positionMs: Long) {
                handleBackendPositionSeeked(positionMs)
            }

            override fun onSpeedChanged(speed: Float) {
                handleBackendSpeedChanged(speed)
            }

            override fun onCompletion() {
                handleActiveEpisodeFinished()
            }

            override fun onError() {
                val entryId = _state.value.currentEntryId ?: return
                handleBackendError(entryId)
            }
        }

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
        val current = _state.value
        if (!current.hasActiveEpisode) return
        val safePos = positionMs.coerceAtLeast(0L)
        val safeDur = if (durationMs > 0L) durationMs else current.durationMs
        val wasPlaying = current.isPlaying
        if (wasPlaying == isNowPlaying && current.isBuffering == isNowBuffering) {
            if (safeDur != current.durationMs) {
                _state.update { it.copy(durationMs = safeDur) }
            }
            return
        }
        if (isNowPlaying) {
            pausedAtEpochMs = null
            _state.update {
                it.copy(
                    isPlaying = true,
                    isBuffering = isNowBuffering,
                    positionMs = safePos,
                    durationMs = safeDur,
                )
            }
            startTicker()
        } else {
            tickerJob?.cancel()
            val becamePaused = wasPlaying
            if (becamePaused) {
                pausedAtEpochMs = System.currentTimeMillis()
            }
            _state.update {
                it.copy(
                    isPlaying = false,
                    isBuffering = isNowBuffering,
                    positionMs = safePos,
                    durationMs = safeDur,
                )
            }
            if (becamePaused) {
                persistCurrentProgress(ProgressSaveReason.PAUSE)
            }
        }
    }

    internal fun handleBackendPositionSeeked(positionMs: Long) {
        val current = _state.value
        if (!current.hasActiveEpisode) return
        val clamped = positionMs.coerceIn(0L, current.durationMs.coerceAtLeast(1L))
        if (abs(clamped - current.positionMs) < EXTERNAL_SEEK_DELTA_MS) return
        pendingSkipIntroMs = 0L
        skipEndingBypassed =
            shouldBypassSkipEndingOnSeek(clamped, current.durationMs, activeSkipEndingMs)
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
        backendFailed = true
        tickerJob?.cancel()
        _state.update { it.copy(isBuffering = false, isPlaying = false) }
        emitUiMessage(message)
    }

    @Suppress("LongParameterList")
    fun playEntry(
        entry: InboxEntry,
        sourceUriOrPath: String,
        speed: Float,
        skipSilenceEnabled: Boolean,
        hasNextQueuedAudio: Boolean = _state.value.hasNextQueuedAudio,
        smartRewindEnabled: Boolean = _state.value.smartRewindEnabled,
        remoteAudioUrl: String? =
            CastAudioSourceResolver.resolvePublicAudioUrl(entry.audioUrl, entry.url),
        skipIntroSecs: Int = 0,
        skipEndingSecs: Int = 0,
    ) {
        tickerJob?.cancel()
        val clampedSpeed = clampPlaybackSpeed(speed)
        val bounds = resolveInitialPlaybackBounds(entry, skipIntroSecs)
        pendingResumeProgress = bounds.pendingResume
        pendingSkipIntroMs = bounds.pendingSkipIntroMs
        activeSkipEndingMs = clampSkipTrimMs(skipEndingSecs)
        skipEndingBypassed = false
        lastSkippedOutroSecs = null
        val parsedChapters = extractBestChaptersFromEntry(entry)
        val resolvedArtworkUrl = resolvePlayerArtworkUrl(entry)
        val publicArtworkUrl = resolvePlayerPublicArtworkUrl(entry)
        pausedAtEpochMs = null
        activeSourceUriOrPath = sourceUriOrPath
        activeRemoteAudioUrl = remoteAudioUrl
        activePublicArtworkUrl = publicArtworkUrl
        backendFailed = false
        lastPersistedEntryId = entry.id
        lastPersistedProgress = entry.readProgress.coerceIn(0.0, 1.0)
        _state.update { current ->
            current.copy(
                currentEntryId = entry.id,
                currentEpisodeTitle = entry.title,
                currentPodcastTitle = entry.feedTitle,
                currentArtworkUrl = resolvedArtworkUrl,
                hasNextQueuedAudio = hasNextQueuedAudio,
                isPlaying = true,
                isBuffering = true,
                positionMs = bounds.initialPositionMs,
                durationMs = bounds.estimatedDurationMs,
                playbackSpeed = clampedSpeed,
                skipSilenceEnabled = skipSilenceEnabled,
                smartRewindEnabled = smartRewindEnabled,
                chapters = parsedChapters,
            )
        }
        val metadata =
            AudioPlaybackMetadata(
                entryId = entry.id,
                episodeTitle = entry.title,
                podcastTitle = entry.feedTitle,
                artworkUrl = resolvedArtworkUrl,
                durationMs = bounds.estimatedDurationMs,
            )
        backend.loadAndPlay(
            AudioLoadRequest(
                source = sourceUriOrPath,
                initialPositionMs = bounds.initialPositionMs,
                fallbackDurationMs = bounds.estimatedDurationMs,
                speed = clampedSpeed,
                skipSilenceEnabled = skipSilenceEnabled,
                hasNextQueuedAudio = hasNextQueuedAudio,
                metadata = metadata,
                playWhenReady = true,
                remoteAudioUrl = remoteAudioUrl,
                publicArtworkUrl = publicArtworkUrl,
            )
        )
    }

    internal fun handleBackendError(entryId: String) {
        if (_state.value.currentEntryId != entryId) return
        backendFailed = true
        tickerJob?.cancel()
        _state.update { it.copy(isBuffering = false, isPlaying = false) }
        emitUiMessage(DEFAULT_PLAYBACK_ERROR_MESSAGE)
    }

    internal fun handleBackendPrepared(entryId: String, durationMs: Long) {
        if (_state.value.currentEntryId != entryId) return
        backendFailed = false
        val safeDurationMs = durationMs.coerceAtLeast(1_000L)
        val resumeProgress = pendingResumeProgress
        pendingResumeProgress = null
        val deferredIntroMs = pendingSkipIntroMs
        pendingSkipIntroMs = 0L
        val (correctedPositionMs, shouldSeek) =
            resolvePreparedPosition(
                safeDurationMs = safeDurationMs,
                currentPositionMs = _state.value.positionMs,
                resumeProgress = resumeProgress,
                deferredSkipIntroMs = deferredIntroMs,
            )
        if (shouldSeek) {
            backend.seekTo(correctedPositionMs)
        }
        val stillPlaying = _state.value.isPlaying
        if (!stillPlaying) {
            backend.pause()
        }
        _state.update {
            it.copy(
                isBuffering = false,
                isPlaying = stillPlaying,
                positionMs = correctedPositionMs,
                durationMs = safeDurationMs,
            )
        }
        if (stillPlaying) {
            startTicker()
        }
    }

    fun updateSkipTrimSettings(
        skipIntroSecs: Int,
        skipEndingSecs: Int,
        bypassCurrentOutro: Boolean = false,
    ) {
        val nextEndingMs = clampSkipTrimMs(skipEndingSecs)
        val endingChanged = nextEndingMs != activeSkipEndingMs
        activeSkipEndingMs = nextEndingMs
        if (endingChanged || bypassCurrentOutro) {
            val current = _state.value
            skipEndingBypassed =
                resolveSkipEndingBypass(
                    hasActiveEpisode = current.hasActiveEpisode,
                    positionMs = current.positionMs,
                    durationMs = current.durationMs,
                    nextEndingMs = nextEndingMs,
                    bypassCurrentOutro = bypassCurrentOutro,
                )
        }
        if (pendingSkipIntroMs > 0L) {
            pendingSkipIntroMs = clampSkipTrimMs(skipIntroSecs)
        }
    }

    internal fun consumeLastSkippedOutroSecs(): Int? {
        val value = lastSkippedOutroSecs
        lastSkippedOutroSecs = null
        return value
    }

    fun updateHasNextQueuedAudio(hasNext: Boolean) {
        if (_state.value.hasNextQueuedAudio != hasNext) {
            backend.updateHasNextQueuedAudio(hasNext)
            _state.update { it.copy(hasNextQueuedAudio = hasNext) }
        }
    }

    fun updateSmartRewindEnabled(enabled: Boolean) {
        if (_state.value.smartRewindEnabled != enabled) {
            _state.update { it.copy(smartRewindEnabled = enabled) }
        }
    }

    fun refreshChaptersFromEntry(entry: InboxEntry) {
        if (_state.value.currentEntryId != entry.id) return
        val updated = extractBestChaptersFromEntry(entry)
        if (updated.isNotEmpty() && updated != _state.value.chapters) {
            _state.update { it.copy(chapters = updated) }
        }
    }

    fun refreshChaptersFromNotes(entryId: String, vararg notesCandidates: String?) {
        if (_state.value.currentEntryId != entryId) return
        val updated =
            notesCandidates
                .filterNotNull()
                .firstNotNullOfOrNull { notes ->
                    parseChaptersFromEpisodeNotes(notes).takeIf { it.isNotEmpty() }
                }
                .orEmpty()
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
            if (backendFailed) {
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
        val pausedAt = pausedAtEpochMs
        pausedAtEpochMs = null
        return computeSmartRewindTargetMs(
            pausedAtEpochMs = pausedAt,
            smartRewindEnabled = smartRewindEnabled,
            nowEpochMs = nowEpochMs,
            currentPositionMs = _state.value.positionMs,
        )
    }

    internal fun requestSkipToNext() {
        onSkipToNextRequested(this)
    }

    private fun reloadAfterError() {
        val refreshed = _state.value
        val entryId = refreshed.currentEntryId ?: return
        backendFailed = false
        _state.update { it.copy(isBuffering = true, isPlaying = true) }
        val metadata =
            AudioPlaybackMetadata(
                entryId = entryId,
                episodeTitle = refreshed.currentEpisodeTitle,
                podcastTitle = refreshed.currentPodcastTitle,
                artworkUrl = refreshed.currentArtworkUrl,
                durationMs = refreshed.durationMs,
            )
        backend.loadAndPlay(
            AudioLoadRequest(
                source = activeSourceUriOrPath,
                initialPositionMs = refreshed.positionMs,
                fallbackDurationMs = refreshed.durationMs,
                speed = refreshed.playbackSpeed,
                skipSilenceEnabled = refreshed.skipSilenceEnabled,
                hasNextQueuedAudio = refreshed.hasNextQueuedAudio,
                metadata = metadata,
                playWhenReady = true,
                remoteAudioUrl = activeRemoteAudioUrl,
                publicArtworkUrl = activePublicArtworkUrl,
            )
        )
    }

    private fun pausePlaybackInternal(nowEpochMs: Long) {
        tickerJob?.cancel()
        pausedAtEpochMs = nowEpochMs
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
        pendingSkipIntroMs = 0L
        skipEndingBypassed =
            shouldBypassSkipEndingOnSeek(clamped, current.durationMs, activeSkipEndingMs)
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

    fun setSleepTimerMinutes(minutes: Int?) {
        val seconds = minutes?.takeIf { it > 0 }?.times(60)
        _state.update { it.copy(sleepTimerRemainingSec = seconds) }
    }

    fun completeActiveEpisodeNow() {
        handleActiveEpisodeFinished()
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
        pausedAtEpochMs = null
        pendingResumeProgress = null
        pendingSkipIntroMs = 0L
        activeSkipEndingMs = 0L
        skipEndingBypassed = false
        lastSkippedOutroSecs = null
        activeSourceUriOrPath = ""
        activeRemoteAudioUrl = null
        activePublicArtworkUrl = null
        backendFailed = false
        lastPersistedEntryId = null
        lastPersistedProgress = -1.0
        if (releaseBackend) {
            backend.release()
        } else {
            backend.detachAfterExternalStop()
        }
        _state.value = PodcastPlayerState()
    }

    fun releaseController() {
        stopAndClear()
        skipSilenceSyncedOnce = false
        backend.bindListener(null)
    }

    internal fun handleActiveEpisodeFinished() {
        val snapshotBeforeFinish = _state.value
        val completedId = snapshotBeforeFinish.currentEntryId ?: return
        tickerJob?.cancel()
        pendingResumeProgress = null
        pendingSkipIntroMs = 0L
        skipEndingBypassed = false
        if (snapshotBeforeFinish.hasNextQueuedAudio) {
            // Keep the active MediaSession / foreground service alive while transitioning to the
            // next queued episode so Android 12+ never rejects background transition starts.
            backend.pause()
            _state.update {
                it.copy(
                    isBuffering = true,
                    positionMs = it.durationMs,
                )
            }
            onEpisodeCompleted(this, completedId)
        } else {
            _state.update {
                it.copy(
                    isPlaying = false,
                    positionMs = it.durationMs,
                )
            }
            onEpisodeCompleted(this, completedId)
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
        if (reason == ProgressSaveReason.PERIODIC_TICK) {
            val sameEntry = lastPersistedEntryId == entryId
            val delta = abs(progress - lastPersistedProgress)
            if (sameEntry && delta < MIN_PERIODIC_PROGRESS_DELTA && progress < 0.98) {
                return
            }
        }
        lastPersistedEntryId = entryId
        lastPersistedProgress = progress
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
        var keepRunning = s.isPlaying
        if (keepRunning) {
            val nextPos = backend.currentPositionMs().coerceAtLeast(0L)
            val updatedDuration = maxOf(s.durationMs, nextPos)
            val nextSleep = s.sleepTimerRemainingSec?.let { (it - 1).coerceAtLeast(0) }
            if (nextSleep == 0) {
                stopForSleepTimer(nextPos, updatedDuration)
                keepRunning = false
            } else if (
                shouldTriggerSkipEnding(
                    positionMs = nextPos,
                    durationMs = updatedDuration,
                    activeSkipEndingMs = activeSkipEndingMs,
                    skipEndingBypassed = skipEndingBypassed,
                )
            ) {
                val outroSecs = (activeSkipEndingMs / 1_000L).toInt()
                lastSkippedOutroSecs = outroSecs
                if (!hasBackgroundObserver) {
                    emitUiMessage(formatSkippedOutroMessage(outroSecs))
                }
                handleActiveEpisodeFinished()
                keepRunning = false
            } else {
                val positionChanged = nextPos != s.positionMs
                if (shouldEmitTickState(s, nextPos, updatedDuration, nextSleep)) {
                    _state.update {
                        it.copy(
                            positionMs = nextPos,
                            durationMs = updatedDuration,
                            sleepTimerRemainingSec = nextSleep,
                        )
                    }
                }
                if (positionChanged && tickCount % PERIODIC_CHECKPOINT_TICKS == 0) {
                    persistCurrentProgress(ProgressSaveReason.PERIODIC_TICK)
                }
            }
        }
        return keepRunning
    }

    private fun shouldEmitTickState(
        current: PodcastPlayerState,
        nextPos: Long,
        updatedDuration: Long,
        nextSleep: Int?,
    ): Boolean =
        nextPos / 1_000L != current.positionMs / 1_000L ||
            updatedDuration != current.durationMs ||
            nextSleep != current.sleepTimerRemainingSec

    private fun stopForSleepTimer(nextPos: Long, updatedDuration: Long) {
        pausedAtEpochMs = System.currentTimeMillis()
        _state.update {
            it.copy(
                positionMs = nextPos,
                durationMs = updatedDuration,
                isPlaying = false,
                sleepTimerRemainingSec = null,
            )
        }
        backend.pause()
        persistCurrentProgress(ProgressSaveReason.PAUSE)
    }

    companion object {
        internal const val DEFAULT_PLAYBACK_ERROR_MESSAGE =
            "Playback failed — check connection or download episode"
        internal const val PERIODIC_CHECKPOINT_TICKS = 15
        private const val MIN_PERIODIC_PROGRESS_DELTA = 0.005
        private const val EXTERNAL_SEEK_DELTA_MS = 1_000L
        private const val SPEED_CHANGE_EPSILON = 0.001f
        private const val MAX_CAST_SPEED = 2.0f

        internal fun isCastClampedSpeedEcho(requestedSpeed: Float, reportedSpeed: Float): Boolean =
            requestedSpeed > MAX_CAST_SPEED + SPEED_CHANGE_EPSILON &&
                abs(reportedSpeed - MAX_CAST_SPEED) <= SPEED_CHANGE_EPSILON
    }
}
