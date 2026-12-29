package com.grayvines.roche.playback.smarttube

import com.grayvines.roche.core.extractYoutubeVideoId
import com.grayvines.roche.core.runSuspendCatching
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val PREFLIGHT_STALE_MS = 5_000L
private const val MIN_VOLUME = 0
private const val MAX_VOLUME = 100
private const val NO_CONNECTED_TV_ERROR = "No TV connected"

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
    private val metadataResolver: SmartTubeVideoMetadataResolver? = null,
) {
    private val _state = MutableStateFlow(SmartTubeUiState())
    val state: StateFlow<SmartTubeUiState> = _state.asStateFlow()

    private val playbackGeneration = AtomicLong(0L)
    private val isAppInForeground = AtomicBoolean(true)
    private val queuedVideos = SmartTubeQueuedVideoTracker()
    private val progressSync = SmartTubeProgressSync(clockMs, onSaveVideoProgress)
    private val metadataCoordinator = SmartTubeMetadataCoordinator(scope, metadataResolver)
    private val poller =
        SmartTubeForegroundPoller(
            scope = scope,
            isAppInForeground = isAppInForeground,
            shouldKeepPolling = { _state.value.isCastingVideo },
            pollOnce = ::pollOnce,
        )

    @Volatile private var lastNowPlayingCheckedAtMs: Long = 0L
    private var hasObservedInitialStoreState: Boolean = false

    init {
        scope.launch {
            store.state.collect { stored ->
                val isColdStartRestore =
                    !hasObservedInitialStoreState && stored.connectedDeviceId != null
                hasObservedInitialStoreState = true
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
                    poller.stop()
                } else if (
                    isColdStartRestore && isAppInForeground.get() && !_state.value.playback.isActive
                ) {
                    scope.launch { refreshConnectedNowPlaying(force = true) }
                }
            }
        }
    }

    val isConnected: Boolean
        get() = _state.value.isConnected

    fun setAppForeground(inForeground: Boolean) {
        val prev = isAppInForeground.getAndSet(inForeground)
        if (!inForeground) {
            poller.stop()
        } else if (!prev && _state.value.isConnected) {
            poller.resetFailures()
            scope.launch {
                refreshConnectedNowPlaying(force = true)
                if (isAppInForeground.get() && _state.value.isCastingVideo) {
                    poller.start()
                }
            }
        }
    }

    suspend fun pair(code: String, customName: String? = null): Result<PairedSmartTubeDevice> {
        _state.update { it.copy(isPairing = true, lastError = null) }
        val result = runSuspendCatching {
            val paired = client.pairWithCode(pairingCode = code, customName = customName)
            val device =
                resolvePairedDeviceWithExistingName(paired, customName, _state.value.devices)
            if (_state.value.connectedDeviceId != device.id) {
                resetActiveSessionForDeviceSwitch()
            }
            store.upsertDevice(device)
            store.setConnectedDeviceId(device.id)
            _state.update { current -> applyPairedDeviceState(current, device) }
            runSuspendCatching { refreshConnectedNowPlaying(force = true) }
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
            poller.stop()
            metadataCoordinator.cancel()
            lastNowPlayingCheckedAtMs = 0L
        }
        if (target != null) {
            client.clearSession(target.screenId)
        }
        store.removeDevice(deviceId)
        _state.update { current -> applyRemovedDeviceState(current, deviceId, wasConnected) }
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
            if (_state.value.connectedDeviceId != refreshed.id) {
                resetActiveSessionForDeviceSwitch()
            }
            store.setConnectedDeviceId(refreshed.id)
            _state.update { current -> applyConnectedDeviceState(current, refreshed, online) }
            if (online) {
                runSuspendCatching { refreshConnectedNowPlaying(force = true) }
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
        poller.stop()
        metadataCoordinator.cancel()
        lastNowPlayingCheckedAtMs = 0L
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
        val discoveredPlaybacks = LinkedHashMap<String, SmartTubePlaybackState>()
        try {
            for (device in devices) {
                if (_state.value.devices.none { it.id == device.id }) continue
                val online = runSuspendCatching {
                    client
                        .checkAvailability(device, onTokenRefreshed = ::persistRefreshedDevice)
                        .second
                }
                    .getOrDefault(false)
                updated[device.id] = online
                if (online && device.id != _state.value.connectedDeviceId) {
                    probeUnconnectedSmartTubePlayback(
                            device = device,
                            client = client,
                            metadataResolver = metadataResolver,
                            onTokenRefreshed = ::persistRefreshedDevice,
                        )
                        ?.let { pb -> discoveredPlaybacks[device.id] = pb }
                }
            }
            _state.update { current ->
                val mergedPlaybacks =
                    buildMergedDevicePlaybacks(current, updated, discoveredPlaybacks)
                current.copy(
                    availabilityByDeviceId = updated,
                    playbackByDeviceId = mergedPlaybacks,
                )
            }
        } finally {
            _state.update { it.copy(isRefreshingAvailability = false) }
        }
        val connectedId = _state.value.connectedDeviceId
        if (connectedId != null && updated[connectedId] == true) {
            runSuspendCatching { refreshConnectedNowPlaying(force = true) }
        }
    }

    private suspend fun resetActiveSessionForDeviceSwitch() {
        maybePersistProgress(force = true)
        playbackGeneration.incrementAndGet()
        poller.stop()
        metadataCoordinator.cancel()
        lastNowPlayingCheckedAtMs = 0L
    }

    /**
     * Checks live TV playback before launching a new video so callers never silently hijack a TV
     * that is already playing another video (including videos started outside Roche).
     */
    suspend fun preflightPlaybackConflictCheck(requestedVideoId: String): SmartTubePlaybackState? {
        if (!isConnected) return null
        val isStale = clockMs() - lastNowPlayingCheckedAtMs > PREFLIGHT_STALE_MS
        if (!_state.value.playback.isActive || isStale) {
            runSuspendCatching { refreshConnectedNowPlaying(force = true) }
        }
        metadataCoordinator.awaitInFlight()
        val live = _state.value.playback
        return live.takeIf { it.isActive && it.videoId != requestedVideoId }
    }

    suspend fun refreshConnectedNowPlaying(force: Boolean = false): SmartTubePlaybackState {
        val device = _state.value.connectedDevice ?: return SmartTubePlaybackState()
        if (!force && clockMs() - lastNowPlayingCheckedAtMs <= PREFLIGHT_STALE_MS) {
            return _state.value.playback
        }
        val gen = playbackGeneration.get()
        val outcome = runSuspendCatching {
            val result =
                client.fetchNowPlaying(
                    device = device,
                    onTokenRefreshed = ::persistRefreshedDevice,
                )
            applyFetchedNowPlaying(device.id, gen, result.bindState)
        }
        if (outcome.isFailure) {
            recordPollFailure(gen)
        }
        return _state.value.playback
    }

    private suspend fun applyFetchedNowPlaying(
        deviceId: String,
        expectedGen: Long,
        bindState: ParsedLoungeBindState,
    ) {
        if (playbackGeneration.get() != expectedGen || _state.value.connectedDeviceId != deviceId) {
            return
        }
        lastNowPlayingCheckedAtMs = clockMs()
        poller.resetFailures()
        applyIncomingBindState(
            deviceId = deviceId,
            incoming = bindState,
            allowDiscoverFromIdle = true,
        )
        if (_state.value.playback.isActive) {
            maybePersistProgress(force = false)
            poller.start()
        }
    }

    private fun recordPollFailure(expectedGen: Long) {
        if (playbackGeneration.get() == expectedGen) {
            poller.recordFailure()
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
        poller.resetFailures()
        val result = runSuspendCatching {
            val cmdResult =
                client.bindAndSendCommand(
                    device = device,
                    command = SmartTubeLoungeClient.CMD_SET_PLAYLIST,
                    params = SmartTubeLoungeClient.setPlaylistParams(videoId, startSec),
                    onTokenRefreshed = ::persistRefreshedDevice,
                )
            if (playbackGeneration.get() != gen || _state.value.connectedDeviceId != device.id) {
                false
            } else {
                if (_state.value.playback.isActive) {
                    maybePersistProgress(force = true)
                }
                applyCastStarted(device.id, request, videoId, startSec, cmdResult.bindState)
                poller.start()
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
            queuedVideos.track(
                videoId = videoId,
                meta =
                    QueuedVideoMeta(
                        entryId = entryId,
                        title = title.ifBlank { SMARTTUBE_DEFAULT_VIDEO_TITLE },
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
        val prevPlayback = _state.value.playback
        maybePersistProgress(force = true)
        val gen = playbackGeneration.incrementAndGet()
        poller.stop()
        metadataCoordinator.cancel()
        _state.update {
            it.copy(
                playback = SmartTubePlaybackState(),
                playbackByDeviceId = it.playbackByDeviceId - device.id,
                lastError = null,
            )
        }
        val result = runSuspendCatching {
            client.bindAndSendCommand(
                device = device,
                command = SmartTubeLoungeClient.CMD_STOP_VIDEO,
                onTokenRefreshed = ::persistRefreshedDevice,
            )
            Unit
        }
        result.exceptionOrNull()?.let { err ->
            if (playbackGeneration.get() == gen && _state.value.connectedDeviceId == device.id) {
                if (err !is SmartTubeScreenDisconnectedException && prevPlayback.isActive) {
                    _state.update { current ->
                        current.copy(
                            playback = prevPlayback,
                            playbackByDeviceId =
                                updatePlaybackMap(
                                    current.playbackByDeviceId,
                                    device.id,
                                    prevPlayback,
                                ),
                        )
                    }
                    poller.start()
                }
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
            if (playbackGeneration.get() == gen && _state.value.connectedDeviceId == device.id) {
                applyIncomingBindState(
                    deviceId = device.id,
                    incoming = cmdResult.bindState,
                    baseTransform = optimisticPlayback,
                )
                maybePersistProgress(force = command == SmartTubeLoungeClient.CMD_PAUSE)
            }
        }
        result.exceptionOrNull()?.let { err ->
            if (playbackGeneration.get() == gen && _state.value.connectedDeviceId == device.id) {
                handleCommandError(device.id, err, "TV command failed")
            }
        }
        return result
    }

    private suspend fun persistRefreshedDevice(refreshed: PairedSmartTubeDevice) {
        if (_state.value.devices.none { it.id == refreshed.id }) {
            return
        }
        _state.update { current ->
            if (current.devices.none { it.id == refreshed.id }) {
                current
            } else {
                current.copy(devices = upsertSmartTubeDevice(current.devices, refreshed))
            }
        }
        store.updateDeviceIfPresent(refreshed)
    }

    private suspend fun handleCommandError(deviceId: String, err: Throwable, fallback: String) {
        val errorMessage = sanitizeSmartTubeError(err, fallback)
        if (err is SmartTubeScreenDisconnectedException) {
            maybePersistProgress(force = true)
            poller.stop()
            metadataCoordinator.cancel()
            _state.update { current ->
                applyDisconnectedScreenUiState(current, deviceId, errorMessage)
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
        val base = buildInitialCastPlayback(request, videoId, startSec)
        val merged =
            if (isMatchingCastStartAck(videoId, bindState)) {
                mergeSmartTubeBindState(base, bindState, queuedVideos::remove)
            } else {
                base
            }
        lastNowPlayingCheckedAtMs = clockMs()
        metadataCoordinator.cancel()
        _state.update { current ->
            applyCastStartedUiState(current, deviceId, merged, bindState.volume)
        }
    }

    internal suspend fun pollOnce() {
        val device = _state.value.connectedDevice ?: return
        if (!_state.value.playback.isActive) return
        refreshConnectedNowPlaying(force = true)
    }

    private suspend fun applyIncomingBindState(
        deviceId: String,
        incoming: ParsedLoungeBindState,
        baseTransform: (SmartTubePlaybackState) -> SmartTubePlaybackState = { it },
        allowDiscoverFromIdle: Boolean = false,
    ) {
        if (incoming.screenDisconnected) {
            maybePersistProgress(force = true)
            poller.stop()
            metadataCoordinator.cancel()
            _state.update { current -> applyDisconnectedScreenUiState(current, deviceId) }
            return
        }
        val currentPlayback = _state.value.playback
        val isAutoAdvance = isSmartTubeVideoSwitch(currentPlayback, incoming)
        val isDiscoverFromIdle =
            isSmartTubeIdleDiscovery(currentPlayback, incoming, allowDiscoverFromIdle)
        if (isAutoAdvance) {
            maybePersistProgress(force = true)
        }
        val nextPlayback =
            resolveNextSmartTubePlayback(
                currentPlayback = currentPlayback,
                incoming = incoming,
                baseTransform = baseTransform,
                allowDiscoverFromIdle = allowDiscoverFromIdle,
                isDiscoverFromIdle = isDiscoverFromIdle,
                consumeQueued = queuedVideos::remove,
            )
        _state.update { current ->
            applyCastStartedUiState(current, deviceId, nextPlayback, incoming.volume)
        }
        metadataCoordinator.scheduleIfNeeded(
            deviceId = deviceId,
            playback = nextPlayback,
            isNewVideo = isDiscoverFromIdle || isAutoAdvance,
            expectedGen = playbackGeneration.get(),
            onResolved = ::onExternalMetadataResolved,
        )
        if (!nextPlayback.isActive) {
            poller.stop()
        }
    }

    private fun onExternalMetadataResolved(
        deviceId: String,
        videoId: String,
        expectedGen: Long,
        resolved: ResolvedSmartTubeVideoMeta,
    ) {
        if (playbackGeneration.get() != expectedGen) return
        val currentState = _state.value
        val matchesActiveVideo =
            currentState.connectedDeviceId == deviceId && currentState.playback.videoId == videoId
        if (!matchesActiveVideo) return
        _state.update { state ->
            applyResolvedSmartTubeMetadata(state, deviceId, videoId, resolved)
        }
    }

    private suspend fun maybePersistProgress(force: Boolean) {
        progressSync.maybePersist(_state.value.playback, force)
    }
}
