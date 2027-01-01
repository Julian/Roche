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
    private val sessionPersistence: PlaybackSessionPersistence = NoOpPlaybackSessionPersistence,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val _state = MutableStateFlow(PodcastPlayerState())
    val state: StateFlow<PodcastPlayerState> = _state.asStateFlow()

    @Volatile private var tickerJob: Job? = null
    private val runtime = PlaybackSessionRuntime()
    private val session =
        PlaybackSessionCoordinator(
            state = _state,
            runtime = runtime,
            sessionPersistence = sessionPersistence,
            clockMs = clockMs,
            cancelTicker = { tickerJob?.cancel() },
        )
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

    internal val needsBackendLoad: Boolean
        get() = runtime.needsBackendLoad

    internal val awaitingPostRestoreSyncReconcile: Boolean
        get() = runtime.awaitingPostRestoreSyncReconcile

    init {
        backend.bindListener(backendListener)
    }

    internal fun currentSessionGeneration(): Long = session.currentGeneration()

    internal fun currentRestoredSessionBaseline(): PersistedPlaybackSession? =
        session.currentRestoredBaseline()

    fun persistSessionSnapshotNow(preserveTimestampWhenPaused: Boolean = false) =
        session.persistNow(preserveTimestampWhenPaused)

    internal fun persistSessionSnapshotWithLivePosition(
        livePositionMs: Long? = null,
        liveDurationMs: Long? = null,
    ) = session.persistWithLivePosition(livePositionMs, liveDurationMs)

    internal fun clearPersistedSessionIfGenerationMatches(expectedGeneration: Long): Boolean =
        session.clearIfGenerationMatches(expectedGeneration)

    internal fun syncActiveEntryArchivedAtSave(entryId: String, archivedAtSave: Boolean) =
        session.syncArchivedAtSave(entryId, archivedAtSave)

    internal fun setUiErrorListener(listener: ((String) -> Unit)?) {
        listener?.let(uiErrorListeners::add)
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

    internal fun emitCastConnectConflict(deviceName: String, remoteMedia: CastRemoteMediaState) =
        castConnectConflictListeners.forEach {
            it.invoke(deviceName, remoteMedia)
        }

    internal suspend fun sendCastBridgeCommand(command: CastBridgeCommand) =
        backend.sendCastBridgeCommand(command)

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
                _state.value,
                isNowPlaying,
                isNowBuffering,
                positionMs,
                durationMs,
            ) ?: return
        if (transition.clearPausedAt) runtime.pausedAtEpochMs = null
        if (transition.cancelTicker) tickerJob?.cancel()
        if (transition.becamePaused) {
            val nowMs = clockMs()
            runtime.pausedAtEpochMs = nowMs
            runtime.lastPositionMutationEpochMs = nowMs
        }
        _state.value = transition.nextState
        if (transition.startTicker) startTicker()
        if (transition.becamePaused) {
            persistCurrentProgress(ProgressSaveReason.PAUSE)
            persistSessionSnapshotNow()
        }
    }

    internal fun handleBackendPositionSeeked(positionMs: Long) {
        if (session.applyExternalSeek(positionMs, EXTERNAL_SEEK_DELTA_MS)) {
            persistCurrentProgress(ProgressSaveReason.SEEK_OR_SKIP)
            persistSessionSnapshotNow()
        }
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

    internal fun restorePausedEntry(
        spec: RestoredPausedEntrySpec,
        expectedGeneration: Long,
    ): Boolean = session.restorePausedEntry(spec, expectedGeneration)

    internal fun clearRestoredPausedEntryIfMatches(
        entryId: String,
        expectedGeneration: Long,
    ): Boolean = session.clearRestoredPausedEntryIfMatches(entryId, expectedGeneration)

    internal fun applyRestoredRemoteProgressUpdate(
        entryId: String,
        positionMs: Long,
        durationMs: Long,
        roomProgress: Double,
        updatedSavedAtEpochMs: Long?,
        expectedGeneration: Long,
    ) =
        session.applyRestoredRemoteProgressUpdate(
            entryId,
            positionMs,
            durationMs,
            roomProgress,
            updatedSavedAtEpochMs,
            expectedGeneration,
        )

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
        val (prepared, nextState) =
            session.commitPlayEntry {
                prepareAndBuildPlayEntryTransition(
                    _state.value,
                    runtime,
                    entry,
                    sourceUriOrPath,
                    resolvedRemoteAudioUrl,
                    clampPlaybackSpeed(speed),
                    skipSilenceEnabled,
                    globalSkipSilenceEnabled,
                    hasNextQueuedAudio,
                    smartRewindEnabled,
                    skipIntroSecs,
                    skipEndingSecs,
                    announceIntroSkip,
                    volumeBoost,
                    globalVolumeBoost,
                    initialPositionMsOverride,
                    durationMsOverride,
                )
            }
        if (
            shouldAnnounceInitialIntroSkip(
                announceIntroSkip,
                initialPositionMsOverride != null,
                prepared.bounds,
                entry,
            )
        ) {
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
        persistSessionSnapshotNow()
    }

    internal fun handleBackendError(entryId: String, detail: String? = null) {
        if (_state.value.currentEntryId != entryId) return
        runtime.backendFailed = true
        tickerJob?.cancel()
        _state.update { it.copy(isBuffering = false, isPlaying = false) }
        val local = isLocalAudioSource(runtime.activeSourceUriOrPath)
        emitUiMessage(formatPlaybackErrorMessage(local, isEntryDownloading(entryId), detail))
    }

    internal fun handleBackendPrepared(entryId: String, durationMs: Long) {
        val current = _state.value
        if (current.currentEntryId != entryId) return
        val update = computeBackendPreparedUpdate(current, runtime, durationMs)
        if (update.shouldSeek) {
            backend.seekTo(update.nextState.positionMs)
            update.introSkipMessage?.let(::emitUiMessage)
        }
        if (!update.stillPlaying) backend.pause()
        runtime.lastPositionMutationEpochMs = clockMs()
        _state.value = update.nextState
        persistSessionSnapshotNow()
        if (update.stillPlaying) startTicker()
    }

    fun updateSkipTrimSettings(
        skipIntroSecs: Int,
        skipEndingSecs: Int,
        bypassCurrentOutro: Boolean = false,
    ) =
        runtime.updateSkipTrimSettings(
            _state.value,
            skipIntroSecs,
            skipEndingSecs,
            bypassCurrentOutro,
        )

    internal fun consumeLastSkippedOutroSecs(): Int? = runtime.consumeLastSkippedOutroSecs()

    internal fun consumePauseAfterCompletion(): Boolean = runtime.consumePauseAfterCompletion()

    fun updateHasNextQueuedAudio(hasNext: Boolean) {
        if (_state.value.hasNextQueuedAudio != hasNext) {
            if (!runtime.needsBackendLoad) backend.updateHasNextQueuedAudio(hasNext)
            _state.update { it.copy(hasNextQueuedAudio = hasNext) }
        }
    }

    fun updateMediaCategory(category: AudioMediaCategory) {
        if (_state.value.mediaCategory != category) {
            if (!runtime.needsBackendLoad) backend.updateMediaCategory(category)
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
        resolveUpdatedChaptersFromEntry(_state.value, runtime, entry)?.let { updated ->
            _state.update { it.copy(chapters = updated) }
        }
    }

    fun refreshChaptersFromNotes(entryId: String, vararg notesCandidates: String?) {
        resolveUpdatedChaptersFromNotes(_state.value, runtime, entryId, notesCandidates)?.let {
            updated ->
            _state.update { it.copy(chapters = updated) }
        }
    }

    fun togglePlayPause(
        smartRewindEnabled: Boolean = _state.value.smartRewindEnabled,
        nowEpochMs: Long = clockMs(),
    ) {
        val current = _state.value
        if (!current.hasActiveEpisode) return
        if (current.isPlaying) {
            pausePlaybackInternal(nowEpochMs = nowEpochMs)
            return
        }
        val needsReload = runtime.backendFailed || runtime.needsBackendLoad
        consumeSmartRewindTargetMs(smartRewindEnabled, nowEpochMs)?.let { target ->
            if (!needsReload) backend.seekTo(target)
            _state.update { it.copy(positionMs = target) }
        }
        if (needsReload) {
            reloadAndStartBackend()
        } else {
            backend.play()
            _state.update { it.copy(isPlaying = true) }
            startTicker()
        }
    }

    internal fun consumeSmartRewindTargetMs(
        smartRewindEnabled: Boolean = _state.value.smartRewindEnabled,
        nowEpochMs: Long = clockMs(),
    ): Long? {
        val pausedAt = runtime.pausedAtEpochMs
        runtime.pausedAtEpochMs = null
        val s = _state.value
        return computeSmartRewindTargetMs(
            pausedAt,
            smartRewindEnabled,
            nowEpochMs,
            s.positionMs,
            s.mediaCategory,
        )
    }

    internal fun requestSkipToNext() = onSkipToNextRequested(this)

    private fun reloadAndStartBackend() {
        val loadRequest = session.prepareReloadAndStart() ?: return
        backend.loadAndPlay(loadRequest)
        persistSessionSnapshotNow()
    }

    private fun pausePlaybackInternal(nowEpochMs: Long) {
        tickerJob?.cancel()
        runtime.pausedAtEpochMs = nowEpochMs
        runtime.lastPositionMutationEpochMs = nowEpochMs
        _state.update { it.copy(isPlaying = false) }
        backend.pause()
        persistCurrentProgress(ProgressSaveReason.PAUSE)
        persistSessionSnapshotNow()
    }

    fun seekToFraction(fraction: Float) {
        val current = _state.value
        if (!current.hasActiveEpisode || current.durationMs <= 0L) return
        val targetMs = (current.durationMs * fraction.coerceIn(0f, 1f)).roundToLong()
        seekToMs(targetMs)
    }

    fun seekToMs(positionMs: Long) {
        val (clamped, shouldSeekBackend) = session.applyUserSeek(positionMs) ?: return
        // State was updated before backend.seekTo so synchronous Media3 discontinuity callbacks
        // are recognized as self-echoes by handleBackendPositionSeeked.
        if (shouldSeekBackend) backend.seekTo(clamped)
        persistCurrentProgress(ProgressSaveReason.SEEK_OR_SKIP)
        persistSessionSnapshotNow()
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
        if (!runtime.needsBackendLoad) backend.setSpeed(clamped)
    }

    fun setSkipSilence(enabled: Boolean) {
        skipSilenceSyncedOnce = true
        if (!runtime.needsBackendLoad) backend.setSkipSilence(enabled)
        _state.update { it.copy(skipSilenceEnabled = enabled) }
    }

    internal fun syncSkipSilenceFromSettings(enabled: Boolean) {
        if (!skipSilenceSyncedOnce || _state.value.skipSilenceEnabled != enabled) {
            setSkipSilence(enabled)
        }
    }

    fun setVolumeBoost(boost: VolumeBoost) {
        volumeBoostSyncedOnce = true
        if (!runtime.needsBackendLoad) backend.setVolumeBoost(boost)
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
            _state.value.currentChapter?.index?.takeIf { normalized == SleepTimerMode.EndOfChapter }
        _state.update {
            it.copy(sleepTimerMode = normalized, sleepTimerRemainingSec = remainingSec)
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

    fun stopAndClear() = resetControllerState(releaseBackend = true, clearPersistedSession = true)

    /**
     * Resets controller state after an external MediaSession/service stop and detaches the backend
     * locally without calling [AudioPlayerBackend.release], preventing a redundant STOP_AND_RELEASE
     * loop back to the service.
     */
    internal fun clearStateAfterExternalStop() =
        resetControllerState(releaseBackend = false, clearPersistedSession = true)

    private fun resetControllerState(releaseBackend: Boolean, clearPersistedSession: Boolean) {
        val (resetSeq, wasNeedsBackendLoad) = session.beginReset(clearPersistedSession)
        if (releaseBackend) {
            if (!wasNeedsBackendLoad) backend.release()
        } else {
            backend.detachAfterExternalStop()
        }
        session.finishReset(resetSeq)
    }

    fun releaseController() {
        resetControllerState(releaseBackend = true, clearPersistedSession = false)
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
        if (!snapshotBeforeFinish.hasNextQueuedAudio || pauseForSleep) {
            session.markTerminalCompletionClear()
        }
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
        if (nextPos != s.positionMs) {
            runtime.lastPositionMutationEpochMs = clockMs()
            if (tickCount % PERIODIC_CHECKPOINT_TICKS == 0) {
                persistCurrentProgress(ProgressSaveReason.PERIODIC_TICK)
            }
            if (tickCount % SESSION_SNAPSHOT_TICKS == 0) {
                persistSessionSnapshotNow()
            }
        }
        return true
    }

    private fun handleTickEarlyStop(
        s: PodcastPlayerState,
        nextPos: Long,
        updatedDuration: Long,
        nextSleep: Int?,
    ): Boolean =
        when (resolveTickEarlyStopAction(s, nextPos, updatedDuration, nextSleep, runtime)) {
            TickEarlyStopAction.NONE -> {
                false
            }
            TickEarlyStopAction.SLEEP_COUNTDOWN,
            TickEarlyStopAction.SLEEP_END_OF_CHAPTER -> {
                val endOfChapter = s.sleepTimerMode == SleepTimerMode.EndOfChapter
                stopForSleepTimer(nextPos, updatedDuration)
                if (endOfChapter) emitUiMessage("Sleep timer: paused at end of chapter")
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

    private fun stopForSleepTimer(nextPos: Long, updatedDuration: Long) {
        val nowMs = clockMs()
        runtime.sleepTimerChapterIndex = null
        runtime.pausedAtEpochMs = nowMs
        runtime.lastPositionMutationEpochMs = nowMs
        _state.update { buildSleepTimerStoppedState(it, nextPos, updatedDuration) }
        backend.pause()
        persistCurrentProgress(ProgressSaveReason.PAUSE)
        persistSessionSnapshotNow()
    }

    companion object {
        internal const val DEFAULT_PLAYBACK_ERROR_MESSAGE =
            "Playback failed — check connection or download episode"
        internal const val SLEEP_TIMER_END_OF_EPISODE_MESSAGE =
            "Sleep timer: paused at end of episode"
        internal const val PERIODIC_CHECKPOINT_TICKS = 15
        internal const val SESSION_SNAPSHOT_TICKS = 3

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
    @Volatile var needsBackendLoad: Boolean = false
    @Volatile var awaitingPostRestoreSyncReconcile: Boolean = false
    @Volatile var sessionPersistenceSuppressed: Boolean = true
    @Volatile var activeEntryArchivedAtSave: Boolean = false
    @Volatile var lastPersistedEntryId: String? = null
    @Volatile var lastPersistedProgress: Double = -1.0
    @Volatile var lastPersistedRoomProgress: Double? = null
    @Volatile var restoredSavedAtEpochMs: Long = 0L
    @Volatile var lastPositionMutationEpochMs: Long = 0L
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
        skipEndingBypassed =
            shouldBypassSkipEndingOnSeek(
                targetPosMs = bounds.initialPositionMs,
                durationMs = bounds.estimatedDurationMs,
                activeSkipEndingMs = skipEndingMs,
            )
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
        needsBackendLoad = false
        awaitingPostRestoreSyncReconcile = false
        sessionPersistenceSuppressed = false
        activeEntryArchivedAtSave = entry.isArchived
        val clampedProgress = entry.readProgress.coerceIn(0.0, 1.0)
        lastPersistedEntryId = entry.id
        lastPersistedProgress = clampedProgress
        lastPersistedRoomProgress = clampedProgress
        restoredSavedAtEpochMs = 0L
    }

    @Suppress("LongParameterList")
    fun prepareForRestoredEntry(
        entry: InboxEntry,
        positionMs: Long,
        durationMs: Long,
        skipEndingMs: Long,
        hasStructuredChapters: Boolean,
        sourceUriOrPath: String,
        remoteAudioUrl: String?,
        publicArtworkUrl: String?,
        pausedAtEpochMs: Long?,
        wasArchivedAtSave: Boolean,
        lastPersistedRoomProgress: Double?,
        savedAtEpochMs: Long,
    ) {
        pendingResumeProgress = null
        pendingSkipIntroMs = 0L
        announceIntroSkip = false
        this.hasStructuredChapters = hasStructuredChapters
        activeSkipEndingMs = skipEndingMs
        skipEndingBypassed =
            shouldBypassSkipEndingOnSeek(
                targetPosMs = positionMs,
                durationMs = durationMs,
                activeSkipEndingMs = skipEndingMs,
            )
        lastSkippedOutroSecs = null
        pauseAfterCompletion = false
        sleepTimerChapterIndex = null
        this.pausedAtEpochMs = pausedAtEpochMs
        activeSourceUriOrPath = sourceUriOrPath
        activeRemoteAudioUrl = remoteAudioUrl
        activePublicArtworkUrl = publicArtworkUrl
        backendFailed = false
        needsBackendLoad = true
        awaitingPostRestoreSyncReconcile = true
        sessionPersistenceSuppressed = false
        activeEntryArchivedAtSave = wasArchivedAtSave
        val resolvedProgress = lastPersistedRoomProgress ?: entry.readProgress.coerceIn(0.0, 1.0)
        lastPersistedEntryId = entry.id
        lastPersistedProgress = resolvedProgress
        this.lastPersistedRoomProgress = resolvedProgress
        restoredSavedAtEpochMs = savedAtEpochMs
        lastPositionMutationEpochMs = savedAtEpochMs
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
        lastPersistedRoomProgress = progress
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
        needsBackendLoad = false
        awaitingPostRestoreSyncReconcile = false
        sessionPersistenceSuppressed = true
        activeEntryArchivedAtSave = false
        lastPersistedEntryId = null
        lastPersistedProgress = -1.0
        lastPersistedRoomProgress = null
        restoredSavedAtEpochMs = 0L
        lastPositionMutationEpochMs = 0L
        hasStructuredChapters = false
    }
}
