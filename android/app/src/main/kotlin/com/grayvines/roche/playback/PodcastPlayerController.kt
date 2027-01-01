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

    fun onPlayStateChanged(
        isPlaying: Boolean,
        isBuffering: Boolean,
        positionMs: Long,
        durationMs: Long,
        isSuppressed: Boolean,
    ) {
        onPlayStateChanged(isPlaying, isBuffering, positionMs, durationMs)
    }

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

    /**
     * Attaches the backend to playback initiated directly by `PodcastPlaybackService` (for example
     * via `MediaSession.Callback.onPlaybackResumption`) without issuing a duplicate `setMediaItem`
     * or `prepare` call.
     */
    fun attachToRunningSession(
        request: AudioLoadRequest,
        preloadedArtworkBytes: ByteArray? = null,
    ) = Unit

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

    fun isRemotePlaybackActive(): Boolean = false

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
    private val monotonicClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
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

    internal val isBackendSuppressed: Boolean
        get() = runtime.backendSuppressed

    internal val backendSuppressedFlow: StateFlow<Boolean>
        get() = runtime.backendSuppressedFlow

    internal val isRemotePlaybackActive: Boolean
        get() = backend.isRemotePlaybackActive()

    internal val needsBackendLoad: Boolean
        get() = runtime.needsBackendLoad

    internal val awaitingPostRestoreSyncReconcile: Boolean
        get() = runtime.awaitingPostRestoreSyncReconcile

    init {
        backend.bindListener(backendListener)
    }

    internal fun currentMonotonicMs(): Long = monotonicClockMs()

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
        isSuppressed: Boolean = false,
    ) {
        val action =
            applyBackendPlayStateToRuntime(
                current = _state.value,
                runtime = runtime,
                isNowPlaying = isNowPlaying,
                isNowBuffering = isNowBuffering,
                positionMs = positionMs,
                durationMs = durationMs,
                isSuppressed = isSuppressed,
                nowEpochMs = clockMs(),
                nowMonotonicMs = monotonicClockMs(),
            ) ?: return
        if (action.cancelTicker) tickerJob?.cancel()
        _state.value = action.nextState
        action.smartRewindSeekMs?.let(backend::seekTo)
        if (action.startTicker) startTicker()
        if (action.becamePaused) {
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
        tickerJob?.cancel()
        applyCastRejectedState(_state, runtime, monotonicClockMs())
        emitUiMessage(message)
    }

    internal fun restorePausedEntry(
        spec: RestoredPausedEntrySpec,
        expectedGeneration: Long,
    ): Boolean = session.restorePausedEntry(spec, expectedGeneration)

    internal fun snapshotActiveForResumption(): ResumablePlaybackPlan? =
        session.snapshotActiveForResumption()

    internal fun attachServiceResumedEntry(
        plan: ResumablePlaybackPlan,
        startPositionMs: Long,
        artworkBytes: ByteArray?,
        expectedGeneration: Long,
    ): Boolean {
        val loadRequest =
            session.commitServiceResumedEntry(plan, startPositionMs, expectedGeneration)
                ?: return false
        runtime.resumeSleepTimerCountdown(monotonicClockMs())
        backend.attachToRunningSession(loadRequest, preloadedArtworkBytes = artworkBytes)
        persistSessionSnapshotNow()
        return true
    }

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
        runtime.resumeSleepTimerCountdown(monotonicClockMs())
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

    internal suspend fun reloadActiveSourceIfChanged(
        entryId: String,
        sourceUriOrPath: String,
        remoteAudioUrl: String?,
    ): Boolean =
        reloadActiveSourceIfChangedInternal(
            state = _state,
            runtime = runtime,
            session = session,
            backend = backend,
            entryId = entryId,
            sourceUriOrPath = sourceUriOrPath,
            remoteAudioUrl = remoteAudioUrl,
        )

    internal fun handleBackendError(entryId: String, detail: String? = null) {
        if (_state.value.currentEntryId != entryId) return
        tickerJob?.cancel()
        val msg =
            applyBackendErrorState(
                state = _state,
                runtime = runtime,
                nowMonotonicMs = monotonicClockMs(),
                isDownloading = isEntryDownloading(entryId),
                detail = detail,
            )
        emitUiMessage(msg)
    }

    internal fun handleBackendPrepared(entryId: String, durationMs: Long) {
        val current = _state.value
        if (current.currentEntryId != entryId) return
        val update = computeBackendPreparedUpdate(current, runtime, durationMs)
        val mutatedPosition = update.stillPlaying || update.shouldSeek
        if (mutatedPosition) {
            runtime.lastPositionMutationEpochMs = clockMs()
        }
        // Commit state before backend.seekTo so synchronous Media3 onPositionDiscontinuity
        // callbacks see the updated durationMs and positionMs as a self-echo.
        _state.value = update.nextState
        if (update.shouldSeek) {
            backend.seekTo(update.nextState.positionMs)
            update.introSkipMessage?.let(::emitUiMessage)
        }
        if (!update.stillPlaying && !update.wasBackendFailed) backend.pause()
        persistSessionSnapshotNow(preserveTimestampWhenPaused = !mutatedPosition)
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
        if (current.isPlaying || runtime.backendSuppressed) {
            pausePlaybackInternal(nowEpochMs = nowEpochMs)
            return
        }
        val needsReload = runtime.backendFailed || runtime.needsBackendLoad
        consumeSmartRewindTargetMs(smartRewindEnabled, nowEpochMs)?.let { target ->
            if (!needsReload) backend.seekTo(target)
            _state.update { it.copy(positionMs = target) }
        }
        runtime.resumeSleepTimerCountdown(monotonicClockMs())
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
        applyUserPauseState(_state, runtime, nowEpochMs, monotonicClockMs())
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
        runtime.armSleepTimerCountdown(
            remainingSec = remainingSec,
            isPlaying = _state.value.isPlaying,
            nowMonotonicMs = monotonicClockMs(),
        )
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

    internal fun handleActiveEpisodeFinished() =
        handleActiveEpisodeFinishedInternal(
            controller = this,
            state = _state,
            runtime = runtime,
            session = session,
            backend = backend,
            cancelTicker = { tickerJob?.cancel() },
            onEpisodeCompleted = onEpisodeCompleted,
            onPersistProgress = ::persistCurrentProgress,
            onEmitUiMessage = ::emitUiMessage,
        )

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

    internal fun advanceSingleTick(
        tickCount: Int,
        nowMonotonicMs: Long = monotonicClockMs(),
    ): Boolean {
        val s = _state.value
        if (!s.isPlaying) return false
        val nextPos = backend.currentPositionMs().coerceAtLeast(0L)
        val updatedDuration = maxOf(s.durationMs, nextPos)
        val nextSleep =
            runtime.computeSleepTimerRemainingSec(s.sleepTimerRemainingSec, nowMonotonicMs)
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
        runtime.clearSleepTimerCountdown()
        runtime.backendSuppressed = false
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

internal suspend fun reloadActiveSourceIfChangedInternal(
    state: MutableStateFlow<PodcastPlayerState>,
    runtime: PlaybackSessionRuntime,
    session: PlaybackSessionCoordinator,
    backend: AudioPlayerBackend,
    entryId: String,
    sourceUriOrPath: String,
    remoteAudioUrl: String?,
): Boolean {
    val current = state.value
    val matchesReady = current.currentEntryId == entryId && !current.isBuffering
    if (!matchesReady || runtime.needsBackendLoad || backend.isRemotePlaybackActive()) {
        return false
    }
    val livePos =
        if (current.isPlaying) {
            backend.syncPositionFromPlayer().takeIf { it >= 0L }
        } else {
            null
        }
    val loadRequest =
        session.prepareActiveSourceReload(
            entryId = entryId,
            sourceUriOrPath = sourceUriOrPath,
            remoteAudioUrl = remoteAudioUrl,
            livePositionMs = livePos,
        ) ?: return false
    backend.loadAndPlay(loadRequest)
    return true
}

internal fun applyCastRejectedState(
    state: MutableStateFlow<PodcastPlayerState>,
    runtime: PlaybackSessionRuntime,
    nowMonotonicMs: Long,
) {
    runtime.backendFailed = true
    runtime.backendSuppressed = false
    val pausedSleepSec = runtime.pauseSleepTimerCountdown(nowMonotonicMs)
    state.update {
        applyPausedSleepTimerToState(
            state = it.copy(isBuffering = false, isPlaying = false),
            runtime = runtime,
            pausedSleepSec = pausedSleepSec,
        )
    }
}

internal fun applyBackendErrorState(
    state: MutableStateFlow<PodcastPlayerState>,
    runtime: PlaybackSessionRuntime,
    nowMonotonicMs: Long,
    isDownloading: Boolean,
    detail: String?,
): String {
    applyCastRejectedState(state, runtime, nowMonotonicMs)
    val local = isLocalAudioSource(runtime.activeSourceUriOrPath)
    return formatPlaybackErrorMessage(local, isDownloading, detail)
}

internal fun applyUserPauseState(
    state: MutableStateFlow<PodcastPlayerState>,
    runtime: PlaybackSessionRuntime,
    nowEpochMs: Long,
    nowMonotonicMs: Long,
) {
    runtime.backendSuppressed = false
    runtime.pausedAtEpochMs = runtime.pausedAtEpochMs ?: nowEpochMs
    runtime.lastPositionMutationEpochMs = nowEpochMs
    val pausedSleepSec = runtime.pauseSleepTimerCountdown(nowMonotonicMs)
    state.update {
        applyPausedSleepTimerToState(
            state = it.copy(isPlaying = false, isBuffering = false),
            runtime = runtime,
            pausedSleepSec = pausedSleepSec,
        )
    }
}

internal fun handleActiveEpisodeFinishedInternal(
    controller: PodcastPlayerController,
    state: MutableStateFlow<PodcastPlayerState>,
    runtime: PlaybackSessionRuntime,
    session: PlaybackSessionCoordinator,
    backend: AudioPlayerBackend,
    cancelTicker: () -> Unit,
    onEpisodeCompleted: (PodcastPlayerController, String) -> Unit,
    onPersistProgress: (ProgressSaveReason) -> Unit,
    onEmitUiMessage: (String) -> Unit,
) {
    val snapshotBeforeFinish = state.value
    val completedId = snapshotBeforeFinish.currentEntryId ?: return
    cancelTicker()
    runtime.clearEpisodeCompletionFlags()
    val pauseForSleep =
        snapshotBeforeFinish.sleepTimerMode == SleepTimerMode.EndOfEpisode ||
            snapshotBeforeFinish.sleepTimerMode == SleepTimerMode.EndOfChapter
    if (!snapshotBeforeFinish.hasNextQueuedAudio || pauseForSleep) {
        session.markTerminalCompletionClear()
    }
    when {
        pauseForSleep -> {
            finishWithSleepTimerPauseInternal(
                controller = controller,
                state = state,
                runtime = runtime,
                backend = backend,
                completedId = completedId,
                durationMs = snapshotBeforeFinish.durationMs,
                onEpisodeCompleted = onEpisodeCompleted,
                onPersistProgress = onPersistProgress,
                onEmitUiMessage = onEmitUiMessage,
            )
        }
        snapshotBeforeFinish.hasNextQueuedAudio -> {
            // Keep the active MediaSession / foreground service alive while transitioning to the
            // next queued episode so Android 12+ never rejects background transition starts.
            backend.pause()
            state.update { it.copy(isBuffering = true, positionMs = it.durationMs) }
            onEpisodeCompleted(controller, completedId)
        }
        else -> {
            state.update { it.copy(isPlaying = false, positionMs = it.durationMs) }
            onEpisodeCompleted(controller, completedId)
            if (state.value.currentEntryId == completedId && !state.value.isPlaying) {
                backend.release()
            }
        }
    }
}

private fun finishWithSleepTimerPauseInternal(
    controller: PodcastPlayerController,
    state: MutableStateFlow<PodcastPlayerState>,
    runtime: PlaybackSessionRuntime,
    backend: AudioPlayerBackend,
    completedId: String,
    durationMs: Long,
    onEpisodeCompleted: (PodcastPlayerController, String) -> Unit,
    onPersistProgress: (ProgressSaveReason) -> Unit,
    onEmitUiMessage: (String) -> Unit,
) {
    runtime.sleepTimerChapterIndex = null
    runtime.clearSleepTimerCountdown()
    runtime.backendSuppressed = false
    runtime.pauseAfterCompletion = true
    backend.pause()
    state.update { buildSleepTimerStoppedState(it, durationMs, durationMs) }
    onEpisodeCompleted(controller, completedId)
    if (!controller.hasBackgroundObserver) {
        onPersistProgress(ProgressSaveReason.FINISH)
        onEmitUiMessage(PodcastPlayerController.SLEEP_TIMER_END_OF_EPISODE_MESSAGE)
        if (state.value.currentEntryId == completedId && !state.value.isPlaying) {
            backend.release()
        }
    }
}

internal class PlaybackSessionRuntime {
    @Volatile var pausedAtEpochMs: Long? = null
    @Volatile var pendingResumeProgress: Double? = null
    @Volatile var estimatedResumeDurationMs: Long = 0L
    @Volatile var pendingSkipIntroMs: Long = 0L
    @Volatile var announceIntroSkip: Boolean = true
    @Volatile var activeSkipEndingMs: Long = 0L
    @Volatile var skipEndingBypassed: Boolean = false
    @Volatile var lastSkippedOutroSecs: Int? = null
    @Volatile var pauseAfterCompletion: Boolean = false
    @Volatile var sleepTimerChapterIndex: Int? = null
    @Volatile var sleepTimerDeadlineMs: Long? = null
    @Volatile var sleepTimerPausedRemainingMs: Long? = null
    @Volatile var activeSourceUriOrPath: String = ""
    @Volatile var activeRemoteAudioUrl: String? = null
    @Volatile var activePublicArtworkUrl: String? = null
    @Volatile var backendFailed: Boolean = false
    val backendSuppressedFlow = MutableStateFlow(false)
    var backendSuppressed: Boolean
        get() = backendSuppressedFlow.value
        set(value) {
            backendSuppressedFlow.value = value
        }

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
        estimatedResumeDurationMs = bounds.estimatedResumeDurationMs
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
        backendSuppressed = false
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
        estimatedResumeDurationMs = 0L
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
        clearSleepTimerCountdown()
        this.pausedAtEpochMs = pausedAtEpochMs
        activeSourceUriOrPath = sourceUriOrPath
        activeRemoteAudioUrl = remoteAudioUrl
        activePublicArtworkUrl = publicArtworkUrl
        backendFailed = false
        backendSuppressed = false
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
        estimatedResumeDurationMs = 0L
        pendingSkipIntroMs = 0L
        skipEndingBypassed = false
    }

    fun clearSleepTimerCountdown() {
        sleepTimerDeadlineMs = null
        sleepTimerPausedRemainingMs = null
    }

    fun armSleepTimerCountdown(remainingSec: Int?, isPlaying: Boolean, nowMonotonicMs: Long) {
        if (remainingSec == null || remainingSec <= 0) {
            clearSleepTimerCountdown()
            return
        }
        val remainingMs = remainingSec.toLong() * 1_000L
        if (isPlaying) {
            sleepTimerDeadlineMs = nowMonotonicMs + remainingMs
            sleepTimerPausedRemainingMs = null
        } else {
            sleepTimerDeadlineMs = null
            sleepTimerPausedRemainingMs = remainingMs
        }
    }

    fun pauseSleepTimerCountdown(nowMonotonicMs: Long): Int? {
        val deadline = sleepTimerDeadlineMs ?: return null
        val remMs = (deadline - nowMonotonicMs).coerceAtLeast(0L)
        sleepTimerDeadlineMs = null
        sleepTimerPausedRemainingMs = remMs
        return if (remMs <= 0L) 0 else ((remMs + 999L) / 1_000L).toInt()
    }

    fun resumeSleepTimerCountdown(nowMonotonicMs: Long) {
        val pausedRem = sleepTimerPausedRemainingMs ?: return
        sleepTimerDeadlineMs = nowMonotonicMs + pausedRem
        sleepTimerPausedRemainingMs = null
    }

    fun computeSleepTimerRemainingSec(currentRemainingSec: Int?, nowMonotonicMs: Long): Int? {
        if (currentRemainingSec == null) return null
        val deadline = sleepTimerDeadlineMs
        val pausedRem = sleepTimerPausedRemainingMs
        return if (deadline != null) {
            val remMs = deadline - nowMonotonicMs
            if (remMs <= 0L) 0 else ((remMs + 999L) / 1_000L).toInt()
        } else if (pausedRem != null) {
            if (pausedRem <= 0L) 0 else ((pausedRem + 999L) / 1_000L).toInt()
        } else {
            (currentRemainingSec - 1).coerceAtLeast(0)
        }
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
        estimatedResumeDurationMs = 0L
        pendingSkipIntroMs = 0L
        announceIntroSkip = true
        activeSkipEndingMs = 0L
        skipEndingBypassed = false
        lastSkippedOutroSecs = null
        pauseAfterCompletion = false
        sleepTimerChapterIndex = null
        clearSleepTimerCountdown()
        activeSourceUriOrPath = ""
        activeRemoteAudioUrl = null
        activePublicArtworkUrl = null
        backendFailed = false
        backendSuppressed = false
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
