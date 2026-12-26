package com.grayvines.roche.playback.smarttube

import com.grayvines.roche.core.extractYoutubeVideoId
import com.grayvines.roche.core.runSuspendCatching
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private const val POLL_INTERVAL_MS = 5_000L
private const val PROGRESS_SAVE_MIN_INTERVAL_MS = 15_000L
private const val PROGRESS_SAVE_MIN_DELTA = 0.01
private const val MAX_VIDEO_PROGRESS_FRACTION = 0.97
private const val MIN_VOLUME = 0
private const val MAX_VOLUME = 100
private const val MAX_CONSECUTIVE_POLL_FAILURES = 3
private const val MAX_QUEUED_TRACKED = 50
private const val NO_CONNECTED_TV_ERROR = "No TV connected"
private const val DEFAULT_VIDEO_TITLE = "YouTube Video"

private data class QueuedVideoMeta(
    val entryId: String?,
    val title: String,
    val channel: String,
)

/**
 * Coordinates paired SmartTube TVs, serialized Lounge commands, foreground-only 5-second
 * `nowPlaying` polling with generation-counter race protection, auto-advance isolation, and
 * throttled watch progress sync back to Roche (without ever auto-finishing videos).
 */
class SmartTubeController
internal constructor(
    private val scope: CoroutineScope,
    private val store: SmartTubeDevicesStore,
    private val client: SmartTubeLoungeClient,
    private val onSaveVideoProgress: suspend (entryId: String, progress: Double) -> Unit = { _, _ ->
    },
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val _state = MutableStateFlow(SmartTubeUiState())
    val state: StateFlow<SmartTubeUiState> = _state.asStateFlow()

    private val playbackGeneration = AtomicLong(0L)
    private val isAppInForeground = AtomicBoolean(true)
    private val queuedVideosLock = Any()
    private val queuedMetaByVideoId = LinkedHashMap<String, QueuedVideoMeta>()

    private var pollingJob: Job? = null
    private var consecutivePollFailures: Int = 0
    private var lastSavedEntryId: String? = null
    private var lastSavedProgress: Double = -1.0
    private var lastSavedEpochMs: Long = 0L

    init {
        scope.launch {
            store.state.collect { stored ->
                _state.update { current ->
                    val nextPlayback =
                        if (stored.connectedDeviceId == null) {
                            SmartTubePlaybackState()
                        } else {
                            current.playback
                        }
                    current.copy(
                        devices = stored.devices,
                        connectedDeviceId = stored.connectedDeviceId,
                        playback = nextPlayback,
                    )
                }
                if (stored.connectedDeviceId == null) {
                    stopPolling()
                }
            }
        }
    }

    val isConnected: Boolean
        get() = _state.value.isConnected

    fun setAppForeground(inForeground: Boolean) {
        val prev = isAppInForeground.getAndSet(inForeground)
        if (!inForeground) {
            stopPolling()
        } else if (!prev && _state.value.isCastingVideo) {
            consecutivePollFailures = 0
            scope.launch {
                pollOnce()
                if (isAppInForeground.get() && _state.value.isCastingVideo) {
                    startPolling()
                }
            }
        }
    }

    suspend fun pair(code: String, customName: String? = null): Result<PairedSmartTubeDevice> {
        _state.update { it.copy(isPairing = true, lastError = null) }
        val result = runSuspendCatching {
            val paired = client.pairWithCode(pairingCode = code, customName = customName)
            val existingCustomName =
                if (sanitizeCustomTvName(customName) == null) {
                    _state.value.devices.firstOrNull { it.screenId == paired.screenId }?.name
                } else {
                    null
                }
            val device =
                if (!existingCustomName.isNullOrBlank()) {
                    paired.copy(name = existingCustomName)
                } else {
                    paired
                }
            store.upsertDevice(device)
            store.setConnectedDeviceId(device.id)
            _state.update { current ->
                val updatedDevices =
                    current.devices.filterNot {
                        it.id == device.id || it.screenId == device.screenId
                    } + device
                current.copy(
                    devices = updatedDevices,
                    connectedDeviceId = device.id,
                    availabilityByDeviceId = current.availabilityByDeviceId + (device.id to true),
                    pairSuccessCount = current.pairSuccessCount + 1L,
                    lastError = null,
                )
            }
            device
        }
        _state.update { current ->
            current.copy(
                isPairing = false,
                lastError =
                    result.exceptionOrNull()?.let {
                        sanitizeSmartTubeError(it, "Could not link TV")
                    },
            )
        }
        return result
    }

    suspend fun removeDevice(deviceId: String) {
        val target = _state.value.devices.firstOrNull { it.id == deviceId }
        val wasConnected = _state.value.connectedDeviceId == deviceId
        if (wasConnected) {
            playbackGeneration.incrementAndGet()
            stopPolling()
        }
        if (target != null) {
            client.clearSession(target.screenId)
        }
        store.removeDevice(deviceId)
        _state.update { current ->
            current.copy(
                devices = current.devices.filterNot { it.id == deviceId },
                connectedDeviceId = if (wasConnected) null else current.connectedDeviceId,
                availabilityByDeviceId = current.availabilityByDeviceId - deviceId,
                playback = if (wasConnected) SmartTubePlaybackState() else current.playback,
            )
        }
    }

    suspend fun connect(deviceId: String): Result<PairedSmartTubeDevice> {
        val device =
            _state.value.devices.firstOrNull { it.id == deviceId }
                ?: store.state.first().devices.firstOrNull { it.id == deviceId }
                ?: return Result.failure(SmartTubeUserException("Linked TV not found"))
        _state.update { it.copy(isConnecting = true, lastError = null) }
        val result = runSuspendCatching {
            val (refreshed, online) =
                client.checkAvailability(device, onTokenRefreshed = ::persistRefreshedDevice)
            store.setConnectedDeviceId(refreshed.id)
            _state.update { current ->
                val updatedDevices =
                    current.devices.filterNot {
                        it.id == refreshed.id || it.screenId == refreshed.screenId
                    } + refreshed
                current.copy(
                    devices = updatedDevices,
                    connectedDeviceId = refreshed.id,
                    availabilityByDeviceId =
                        current.availabilityByDeviceId + (refreshed.id to online),
                    lastError = null,
                )
            }
            refreshed
        }
        _state.update { current ->
            current.copy(
                isConnecting = false,
                lastError =
                    result.exceptionOrNull()?.let {
                        sanitizeSmartTubeError(it, "Could not connect to TV")
                    },
            )
        }
        return result
    }

    suspend fun disconnect() {
        maybePersistProgress(force = true)
        playbackGeneration.incrementAndGet()
        stopPolling()
        _state.value.connectedDevice?.let { client.clearSession(it.screenId) }
        store.setConnectedDeviceId(null)
        _state.update {
            it.copy(
                connectedDeviceId = null,
                playback = SmartTubePlaybackState(),
                lastError = null,
            )
        }
    }

    suspend fun refreshAvailability() {
        val devices = _state.value.devices
        if (devices.isEmpty()) return
        _state.update { it.copy(isRefreshingAvailability = true) }
        val updated = LinkedHashMap<String, Boolean>(devices.size)
        for (device in devices) {
            val online = runSuspendCatching {
                client.checkAvailability(device, onTokenRefreshed = ::persistRefreshedDevice).second
            }
                .getOrDefault(false)
            updated[device.id] = online
        }
        _state.update {
            it.copy(
                availabilityByDeviceId = updated,
                isRefreshingAvailability = false,
            )
        }
    }

    suspend fun castVideo(request: SmartTubeVideoRequest): Result<Boolean> {
        val device =
            _state.value.connectedDevice
                ?: return Result.failure(SmartTubeUserException(NO_CONNECTED_TV_ERROR))
        val videoId =
            extractYoutubeVideoId(request.url)
                ?: return Result.failure(SmartTubeUserException("Not a YouTube video URL"))
        val startSec =
            SmartTubeLoungeParser.computeResumeStartSeconds(
                readProgress = request.readProgress,
                durationSeconds = request.durationSeconds,
            )
        val gen = playbackGeneration.incrementAndGet()
        consecutivePollFailures = 0
        val result = runSuspendCatching {
            val cmdResult =
                client.bindAndSendCommand(
                    device = device,
                    command = SmartTubeLoungeClient.CMD_SET_PLAYLIST,
                    params = SmartTubeLoungeClient.setPlaylistParams(videoId, startSec),
                    onTokenRefreshed = ::persistRefreshedDevice,
                )
            if (playbackGeneration.get() != gen) {
                false
            } else {
                if (_state.value.playback.isActive) {
                    maybePersistProgress(force = true)
                }
                applyCastStarted(device.id, request, videoId, startSec, cmdResult.bindState)
                if (isAppInForeground.get()) {
                    startPolling()
                }
                true
            }
        }
        val err = result.exceptionOrNull()
        if (err != null) {
            if (playbackGeneration.get() != gen) {
                return Result.success(false)
            }
            handleCommandError(device.id, err, "Could not cast video to TV")
        }
        return result
    }

    suspend fun queueVideo(
        url: String,
        title: String = "",
        entryId: String? = null,
        channel: String = "",
    ): Result<Unit> {
        val device =
            _state.value.connectedDevice
                ?: return Result.failure(SmartTubeUserException(NO_CONNECTED_TV_ERROR))
        val videoId =
            extractYoutubeVideoId(url)
                ?: return Result.failure(SmartTubeUserException("Not a YouTube video URL"))
        val gen = playbackGeneration.get()
        val result = runSuspendCatching {
            val cmdResult =
                client.bindAndSendCommand(
                    device = device,
                    command = SmartTubeLoungeClient.CMD_ADD_VIDEO,
                    params = mapOf("videoId" to videoId),
                    onTokenRefreshed = ::persistRefreshedDevice,
                )
            trackQueuedVideo(
                videoId = videoId,
                meta =
                    QueuedVideoMeta(
                        entryId = entryId,
                        title = title.ifBlank { DEFAULT_VIDEO_TITLE },
                        channel = channel,
                    ),
            )
            _state.update { current ->
                current.copy(
                    availabilityByDeviceId = current.availabilityByDeviceId + (device.id to true),
                    lastError = null,
                )
            }
            check(cmdResult.device.screenId.isNotBlank())
        }
        result.exceptionOrNull()?.let { err ->
            if (playbackGeneration.get() == gen) {
                handleCommandError(device.id, err, "Could not queue video on TV")
            }
        }
        return result
    }

    suspend fun play(): Result<Unit> =
        sendControlCommand(SmartTubeLoungeClient.CMD_PLAY) { playback ->
            playback.copy(status = SmartTubePlayerStatus.PLAYING)
        }

    suspend fun pause(): Result<Unit> =
        sendControlCommand(SmartTubeLoungeClient.CMD_PAUSE) { playback ->
            playback.copy(status = SmartTubePlayerStatus.PAUSED)
        }

    suspend fun togglePlayPause(): Result<Unit> =
        if (_state.value.playback.isPlaying) pause() else play()

    suspend fun seekTo(seconds: Double): Result<Unit> {
        val playback = _state.value.playback
        val maxSec = playback.durationSec.takeIf { it > 0.0 } ?: Double.MAX_VALUE
        val target = seconds.coerceIn(0.0, maxSec)
        return sendControlCommand(
            command = SmartTubeLoungeClient.CMD_SEEK_TO,
            params = SmartTubeLoungeClient.seekToParams(target),
        ) { current ->
            current.copy(currentTimeSec = target)
        }
    }

    suspend fun seekBy(deltaSeconds: Double): Result<Unit> =
        seekTo(_state.value.playback.currentTimeSec + deltaSeconds)

    suspend fun stop(): Result<Unit> {
        val device =
            _state.value.connectedDevice
                ?: return Result.failure(SmartTubeUserException(NO_CONNECTED_TV_ERROR))
        maybePersistProgress(force = true)
        val gen = playbackGeneration.incrementAndGet()
        stopPolling()
        _state.update { it.copy(playback = SmartTubePlaybackState(), lastError = null) }
        val result = runSuspendCatching {
            client.bindAndSendCommand(
                device = device,
                command = SmartTubeLoungeClient.CMD_STOP_VIDEO,
                onTokenRefreshed = ::persistRefreshedDevice,
            )
            Unit
        }
        result.exceptionOrNull()?.let { err ->
            if (playbackGeneration.get() == gen) {
                handleCommandError(device.id, err, "Failed to stop TV playback")
            }
        }
        return result
    }

    suspend fun setVolume(volume: Int): Result<Unit> {
        val clamped = volume.coerceIn(MIN_VOLUME, MAX_VOLUME)
        val device =
            _state.value.connectedDevice
                ?: return Result.failure(SmartTubeUserException(NO_CONNECTED_TV_ERROR))
        val gen = playbackGeneration.get()
        val result = runSuspendCatching {
            val cmdResult =
                client.bindAndSendCommand(
                    device = device,
                    command = SmartTubeLoungeClient.CMD_SET_VOLUME,
                    params = SmartTubeLoungeClient.setVolumeParams(clamped),
                    onTokenRefreshed = ::persistRefreshedDevice,
                )
            _state.update { current ->
                current.copy(
                    volume = clamped,
                    availabilityByDeviceId = current.availabilityByDeviceId + (device.id to true),
                    lastError = null,
                )
            }
            check(cmdResult.device.screenId.isNotBlank())
        }
        result.exceptionOrNull()?.let { err ->
            if (playbackGeneration.get() == gen) {
                handleCommandError(device.id, err, "TV command failed")
            }
        }
        return result
    }

    private suspend fun sendControlCommand(
        command: String,
        params: Map<String, String> = emptyMap(),
        optimisticPlayback: (SmartTubePlaybackState) -> SmartTubePlaybackState,
    ): Result<Unit> {
        val device =
            _state.value.connectedDevice
                ?: return Result.failure(SmartTubeUserException(NO_CONNECTED_TV_ERROR))
        val gen = playbackGeneration.get()
        val result = runSuspendCatching {
            val cmdResult =
                client.bindAndSendCommand(
                    device = device,
                    command = command,
                    params = params,
                    onTokenRefreshed = ::persistRefreshedDevice,
                )
            if (playbackGeneration.get() == gen) {
                applyIncomingBindState(
                    deviceId = device.id,
                    incoming = cmdResult.bindState,
                    baseTransform = optimisticPlayback,
                )
                maybePersistProgress(force = command == SmartTubeLoungeClient.CMD_PAUSE)
            }
        }
        result.exceptionOrNull()?.let { err ->
            if (playbackGeneration.get() == gen) {
                handleCommandError(device.id, err, "TV command failed")
            }
        }
        return result
    }

    private suspend fun persistRefreshedDevice(refreshed: PairedSmartTubeDevice) {
        _state.update { current ->
            val updatedDevices =
                current.devices.filterNot {
                    it.id == refreshed.id || it.screenId == refreshed.screenId
                } + refreshed
            current.copy(devices = updatedDevices)
        }
        store.upsertDevice(refreshed)
    }

    private suspend fun handleCommandError(deviceId: String, err: Throwable, fallback: String) {
        val errorMessage = sanitizeSmartTubeError(err, fallback)
        if (err is SmartTubeScreenDisconnectedException) {
            maybePersistProgress(force = true)
            stopPolling()
            _state.update { current ->
                current.copy(
                    availabilityByDeviceId = current.availabilityByDeviceId + (deviceId to false),
                    playback = SmartTubePlaybackState(),
                    lastError = errorMessage,
                )
            }
        } else {
            _state.update { it.copy(lastError = errorMessage) }
        }
    }

    private fun applyCastStarted(
        deviceId: String,
        request: SmartTubeVideoRequest,
        videoId: String,
        startSec: Double,
        bindState: ParsedLoungeBindState,
    ) {
        val initialDuration = request.durationSeconds?.toDouble()?.coerceAtLeast(0.0) ?: 0.0
        val base =
            SmartTubePlaybackState(
                status = SmartTubePlayerStatus.PLAYING,
                videoId = videoId,
                entryId = request.entryId,
                title = request.title,
                channel = request.channel.orEmpty(),
                currentTimeSec = startSec,
                durationSec = initialDuration,
            )
        // Ignore stale pre-command events (including videoId-less onStateChange) or trailing IDLE
        // on setPlaylist ACK; only merge when the ACK explicitly names the new videoId.
        val isMatchingUpdate =
            !bindState.screenDisconnected &&
                !bindState.playbackCleared &&
                bindState.playerStatus != SmartTubePlayerStatus.IDLE &&
                bindState.videoId == videoId
        val merged = if (isMatchingUpdate) mergeBindState(base, bindState) else base
        _state.update { current ->
            current.copy(
                availabilityByDeviceId = current.availabilityByDeviceId + (deviceId to true),
                playback = merged,
                volume = bindState.volume ?: current.volume,
                lastError = null,
            )
        }
    }

    private fun startPolling() {
        if (!isAppInForeground.get()) return
        pollingJob?.cancel()
        pollingJob = scope.launch {
            while (isActive && isAppInForeground.get() && _state.value.isCastingVideo) {
                delay(POLL_INTERVAL_MS)
                if (!isAppInForeground.get()) break
                pollOnce()
            }
        }
    }

    private fun stopPolling() {
        pollingJob?.cancel()
        pollingJob = null
    }

    internal suspend fun pollOnce() {
        val device = _state.value.connectedDevice ?: return
        if (!_state.value.playback.isActive) return
        val gen = playbackGeneration.get()
        val outcome = runSuspendCatching {
            val result =
                client.fetchNowPlaying(
                    device = device,
                    onTokenRefreshed = ::persistRefreshedDevice,
                )
            if (playbackGeneration.get() == gen) {
                consecutivePollFailures = 0
                applyIncomingBindState(deviceId = device.id, incoming = result.bindState)
                maybePersistProgress(force = false)
            }
        }
        if (outcome.isFailure && playbackGeneration.get() == gen) {
            consecutivePollFailures++
            if (consecutivePollFailures >= MAX_CONSECUTIVE_POLL_FAILURES) {
                stopPolling()
            }
        }
    }

    private suspend fun applyIncomingBindState(
        deviceId: String,
        incoming: ParsedLoungeBindState,
        baseTransform: (SmartTubePlaybackState) -> SmartTubePlaybackState = { it },
    ) {
        if (incoming.screenDisconnected) {
            maybePersistProgress(force = true)
            stopPolling()
            _state.update { current ->
                current.copy(
                    availabilityByDeviceId = current.availabilityByDeviceId + (deviceId to false),
                    playback = SmartTubePlaybackState(),
                )
            }
            return
        }
        val currentPlayback = _state.value.playback
        val isAutoAdvance =
            incoming.videoId != null &&
                currentPlayback.videoId != null &&
                incoming.videoId != currentPlayback.videoId
        if (isAutoAdvance) {
            // Flush Video A progress before clearing entryId for Video B.
            maybePersistProgress(force = true)
        }
        val nextPlayback =
            if (incoming.playbackCleared) {
                SmartTubePlaybackState()
            } else {
                mergeBindState(baseTransform(currentPlayback), incoming)
            }
        _state.update { current ->
            current.copy(
                availabilityByDeviceId = current.availabilityByDeviceId + (deviceId to true),
                playback = nextPlayback,
                volume = incoming.volume ?: current.volume,
                lastError = null,
            )
        }
        if (!nextPlayback.isActive) {
            stopPolling()
        }
    }

    private fun mergeBindState(
        current: SmartTubePlaybackState,
        incoming: ParsedLoungeBindState,
    ): SmartTubePlaybackState {
        val incomingVideoId = incoming.videoId
        val switchedVideo =
            incomingVideoId != null && current.videoId != null && incomingVideoId != current.videoId
        return if (switchedVideo) {
            val queued = removeQueuedVideo(incomingVideoId)
            SmartTubePlaybackState(
                status = incoming.playerStatus ?: SmartTubePlayerStatus.PLAYING,
                videoId = incomingVideoId,
                entryId = queued?.entryId,
                title = queued?.title ?: DEFAULT_VIDEO_TITLE,
                channel = queued?.channel.orEmpty(),
                currentTimeSec = incoming.currentTimeSec ?: 0.0,
                durationSec = incoming.durationSec?.takeIf { it > 0.0 } ?: 0.0,
            )
        } else {
            current.copy(
                status = incoming.playerStatus ?: current.status,
                videoId = incomingVideoId ?: current.videoId,
                currentTimeSec = incoming.currentTimeSec ?: current.currentTimeSec,
                durationSec = incoming.durationSec?.takeIf { it > 0.0 } ?: current.durationSec,
            )
        }
    }

    private fun trackQueuedVideo(videoId: String, meta: QueuedVideoMeta) {
        synchronized(queuedVideosLock) {
            queuedMetaByVideoId.remove(videoId)
            queuedMetaByVideoId[videoId] = meta
            if (queuedMetaByVideoId.size > MAX_QUEUED_TRACKED) {
                val oldestKey = queuedMetaByVideoId.keys.firstOrNull()
                if (oldestKey != null) {
                    queuedMetaByVideoId.remove(oldestKey)
                }
            }
        }
    }

    private fun removeQueuedVideo(videoId: String): QueuedVideoMeta? =
        synchronized(queuedVideosLock) { queuedMetaByVideoId.remove(videoId) }

    private suspend fun maybePersistProgress(force: Boolean) {
        val playback = _state.value.playback
        val entryId = playback.entryId ?: return
        if (playback.durationSec <= 0.0) return
        val fraction =
            (playback.currentTimeSec / playback.durationSec).coerceIn(
                0.0,
                MAX_VIDEO_PROGRESS_FRACTION,
            )
        val now = clockMs()
        val sameEntry = lastSavedEntryId == entryId
        val delta = abs(fraction - lastSavedProgress)
        val elapsed = now - lastSavedEpochMs
        val shouldSave =
            force ||
                !sameEntry ||
                delta >= PROGRESS_SAVE_MIN_DELTA && elapsed >= PROGRESS_SAVE_MIN_INTERVAL_MS
        if (!shouldSave) return
        lastSavedEntryId = entryId
        lastSavedProgress = fraction
        lastSavedEpochMs = now
        onSaveVideoProgress(entryId, fraction)
    }
}
