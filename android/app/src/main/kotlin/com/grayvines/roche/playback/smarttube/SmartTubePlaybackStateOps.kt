package com.grayvines.roche.playback.smarttube

import com.grayvines.roche.core.runSuspendCatching
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal const val SMARTTUBE_DEFAULT_VIDEO_TITLE = "YouTube Video"
internal const val SMARTTUBE_MAX_VIDEO_PROGRESS_FRACTION = 0.97
private const val PROGRESS_SAVE_MIN_INTERVAL_MS = 15_000L
private const val PROGRESS_SAVE_MIN_DELTA = 0.01
private const val MAX_QUEUED_TRACKED = 50
private const val PREFLIGHT_METADATA_TIMEOUT_MS = 1_500L
private const val POLL_INTERVAL_MS = 5_000L
private const val MAX_CONSECUTIVE_POLL_FAILURES = 3

internal data class QueuedVideoMeta(
    val entryId: String?,
    val title: String,
    val channel: String,
)

internal class SmartTubeQueuedVideoTracker {
    private val lock = Any()
    private val queuedMetaByVideoId = LinkedHashMap<String, QueuedVideoMeta>()

    fun track(videoId: String, meta: QueuedVideoMeta) {
        synchronized(lock) {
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

    fun remove(videoId: String): QueuedVideoMeta? =
        synchronized(lock) { queuedMetaByVideoId.remove(videoId) }
}

internal class SmartTubeProgressSync(
    private val clockMs: () -> Long,
    private val onSaveVideoProgress: suspend (entryId: String, progress: Double) -> Unit,
) {
    private val lock = Any()
    private var lastSavedEntryId: String? = null
    private var lastSavedProgress: Double = -1.0
    private var lastSavedEpochMs: Long = 0L

    suspend fun maybePersist(playback: SmartTubePlaybackState, force: Boolean) {
        // Never write back watch progress automatically for externally-started TV videos so we
        // never regress higher or finished local progress on a shared household TV.
        if (playback.origin != SmartTubePlaybackOrigin.ROCHE) return
        val entryId = playback.entryId ?: return
        if (playback.durationSec <= 0.0) return
        val fraction =
            (playback.currentTimeSec / playback.durationSec).coerceIn(
                0.0,
                SMARTTUBE_MAX_VIDEO_PROGRESS_FRACTION,
            )
        val now = clockMs()
        val shouldSave =
            synchronized(lock) {
                val sameEntry = lastSavedEntryId == entryId
                val delta = abs(fraction - lastSavedProgress)
                val elapsed = now - lastSavedEpochMs
                val accept =
                    force ||
                        !sameEntry ||
                        delta >= PROGRESS_SAVE_MIN_DELTA && elapsed >= PROGRESS_SAVE_MIN_INTERVAL_MS
                if (accept) {
                    lastSavedEntryId = entryId
                    lastSavedProgress = fraction
                    lastSavedEpochMs = now
                }
                accept
            }
        if (shouldSave) {
            onSaveVideoProgress(entryId, fraction)
        }
    }
}

internal fun upsertSmartTubeDevice(
    devices: List<PairedSmartTubeDevice>,
    device: PairedSmartTubeDevice,
): List<PairedSmartTubeDevice> =
    devices.filterNot { it.id == device.id || it.screenId == device.screenId } + device

internal fun updatePlaybackMap(
    existing: Map<String, SmartTubePlaybackState>,
    deviceId: String,
    playback: SmartTubePlaybackState,
): Map<String, SmartTubePlaybackState> =
    if (playback.isActive) {
        existing + (deviceId to playback)
    } else {
        existing - deviceId
    }

internal fun buildInitialCastPlayback(
    request: SmartTubeVideoRequest,
    videoId: String,
    startSec: Double,
): SmartTubePlaybackState =
    SmartTubePlaybackState(
        status = SmartTubePlayerStatus.PLAYING,
        videoId = videoId,
        entryId = request.entryId,
        title = request.title,
        channel = request.channel.orEmpty(),
        currentTimeSec = startSec,
        durationSec = request.durationSeconds?.toDouble()?.coerceAtLeast(0.0) ?: 0.0,
    )

internal fun isMatchingCastStartAck(
    videoId: String,
    bindState: ParsedLoungeBindState,
): Boolean =
    !bindState.screenDisconnected &&
        !bindState.playbackCleared &&
        bindState.playerStatus != SmartTubePlayerStatus.IDLE &&
        bindState.videoId == videoId

internal fun isSmartTubeVideoSwitch(
    current: SmartTubePlaybackState,
    incoming: ParsedLoungeBindState,
): Boolean =
    incoming.videoId != null && current.videoId != null && incoming.videoId != current.videoId

internal fun isSmartTubeIdleDiscovery(
    current: SmartTubePlaybackState,
    incoming: ParsedLoungeBindState,
    allowDiscoverFromIdle: Boolean,
): Boolean =
    allowDiscoverFromIdle &&
        !current.isActive &&
        !incoming.playbackCleared &&
        !incoming.videoId.isNullOrBlank() &&
        incoming.playerStatus != SmartTubePlayerStatus.IDLE

internal fun resolveNextSmartTubePlayback(
    currentPlayback: SmartTubePlaybackState,
    incoming: ParsedLoungeBindState,
    baseTransform: (SmartTubePlaybackState) -> SmartTubePlaybackState,
    allowDiscoverFromIdle: Boolean,
    isDiscoverFromIdle: Boolean,
    consumeQueued: (String) -> QueuedVideoMeta?,
): SmartTubePlaybackState =
    when {
        incoming.playbackCleared -> SmartTubePlaybackState()
        isDiscoverFromIdle ->
            buildDiscoveredSmartTubePlayback(
                incoming = incoming,
                queued = incoming.videoId?.let(consumeQueued),
            )
        !allowDiscoverFromIdle || currentPlayback.isActive ->
            mergeSmartTubeBindState(
                current = baseTransform(currentPlayback),
                incoming = incoming,
                consumeQueued = consumeQueued,
            )
        else -> currentPlayback
    }

internal fun buildDiscoveredSmartTubePlayback(
    incoming: ParsedLoungeBindState,
    queued: QueuedVideoMeta?,
): SmartTubePlaybackState {
    val vid = incoming.videoId ?: return SmartTubePlaybackState()
    return SmartTubePlaybackState(
        status = incoming.playerStatus ?: SmartTubePlayerStatus.PLAYING,
        videoId = vid,
        entryId = queued?.entryId,
        title = queued?.title ?: SMARTTUBE_DEFAULT_VIDEO_TITLE,
        channel = queued?.channel.orEmpty(),
        currentTimeSec = incoming.currentTimeSec ?: 0.0,
        durationSec = incoming.durationSec?.takeIf { it > 0.0 } ?: 0.0,
        origin =
            if (queued != null) {
                SmartTubePlaybackOrigin.ROCHE
            } else {
                SmartTubePlaybackOrigin.EXTERNAL
            },
    )
}

internal fun mergeSmartTubeBindState(
    current: SmartTubePlaybackState,
    incoming: ParsedLoungeBindState,
    consumeQueued: (String) -> QueuedVideoMeta?,
): SmartTubePlaybackState {
    val incomingVideoId = incoming.videoId
    val switchedVideo =
        incomingVideoId != null && current.videoId != null && incomingVideoId != current.videoId
    return if (switchedVideo) {
        buildDiscoveredSmartTubePlayback(incoming, consumeQueued(incomingVideoId))
    } else {
        current.copy(
            status = incoming.playerStatus ?: current.status,
            videoId = incomingVideoId ?: current.videoId,
            currentTimeSec = incoming.currentTimeSec ?: current.currentTimeSec,
            durationSec = incoming.durationSec?.takeIf { it > 0.0 } ?: current.durationSec,
        )
    }
}

internal fun applyResolvedSmartTubeMetadata(
    state: SmartTubeUiState,
    deviceId: String,
    videoId: String,
    resolved: ResolvedSmartTubeVideoMeta,
): SmartTubeUiState {
    val updatedPlayback =
        if (state.connectedDeviceId == deviceId && state.playback.videoId == videoId) {
            state.playback.copy(
                entryId = state.playback.entryId ?: resolved.entryId,
                title = resolved.title.ifBlank { state.playback.title },
                channel = resolved.channel.ifBlank { state.playback.channel },
            )
        } else {
            state.playback
        }
    val existingPerDevice = state.playbackByDeviceId[deviceId]
    val updatedMap =
        if (existingPerDevice != null && existingPerDevice.videoId == videoId) {
            state.playbackByDeviceId +
                (deviceId to
                    existingPerDevice.copy(
                        entryId = existingPerDevice.entryId ?: resolved.entryId,
                        title = resolved.title.ifBlank { existingPerDevice.title },
                        channel = resolved.channel.ifBlank { existingPerDevice.channel },
                    ))
        } else {
            state.playbackByDeviceId
        }
    return state.copy(playback = updatedPlayback, playbackByDeviceId = updatedMap)
}

internal fun resolvePairedDeviceWithExistingName(
    paired: PairedSmartTubeDevice,
    customName: String?,
    existingDevices: List<PairedSmartTubeDevice>,
): PairedSmartTubeDevice {
    val existingCustomName =
        if (sanitizeCustomTvName(customName) == null) {
            existingDevices.firstOrNull { it.screenId == paired.screenId }?.name
        } else {
            null
        }
    return if (!existingCustomName.isNullOrBlank()) {
        paired.copy(name = existingCustomName)
    } else {
        paired
    }
}

internal fun applyPairedDeviceState(
    current: SmartTubeUiState,
    device: PairedSmartTubeDevice,
): SmartTubeUiState =
    current.copy(
        devices = upsertSmartTubeDevice(current.devices, device),
        connectedDeviceId = device.id,
        availabilityByDeviceId = current.availabilityByDeviceId + (device.id to true),
        playback = SmartTubePlaybackState(),
        pairSuccessCount = current.pairSuccessCount + 1L,
        lastError = null,
    )

internal fun applyConnectedDeviceState(
    current: SmartTubeUiState,
    refreshed: PairedSmartTubeDevice,
    online: Boolean,
): SmartTubeUiState {
    val preservedPlayback =
        when {
            current.connectedDeviceId == refreshed.id -> current.playback
            online -> current.playbackByDeviceId[refreshed.id] ?: SmartTubePlaybackState()
            else -> SmartTubePlaybackState()
        }
    return current.copy(
        devices = upsertSmartTubeDevice(current.devices, refreshed),
        connectedDeviceId = refreshed.id,
        availabilityByDeviceId = current.availabilityByDeviceId + (refreshed.id to online),
        playback = preservedPlayback,
        lastError = null,
    )
}

internal fun applyRemovedDeviceState(
    current: SmartTubeUiState,
    deviceId: String,
    wasConnected: Boolean,
): SmartTubeUiState =
    current.copy(
        devices = current.devices.filterNot { it.id == deviceId },
        connectedDeviceId = if (wasConnected) null else current.connectedDeviceId,
        availabilityByDeviceId = current.availabilityByDeviceId - deviceId,
        playbackByDeviceId = current.playbackByDeviceId - deviceId,
        playback = if (wasConnected) SmartTubePlaybackState() else current.playback,
    )

internal fun buildMergedDevicePlaybacks(
    current: SmartTubeUiState,
    updatedAvailability: Map<String, Boolean>,
    discoveredPlaybacks: Map<String, SmartTubePlaybackState>,
): Map<String, SmartTubePlaybackState> {
    val next = LinkedHashMap<String, SmartTubePlaybackState>(current.playbackByDeviceId)
    for ((id, online) in updatedAvailability) {
        if (!online) {
            next.remove(id)
        } else if (id != current.connectedDeviceId) {
            val pb = discoveredPlaybacks[id]
            if (pb != null && pb.isActive) {
                next[id] = pb
            } else {
                next.remove(id)
            }
        }
    }
    return next
}

internal suspend fun probeUnconnectedSmartTubePlayback(
    device: PairedSmartTubeDevice,
    client: SmartTubeLoungeClient,
    metadataResolver: SmartTubeVideoMetadataResolver?,
    onTokenRefreshed: suspend (PairedSmartTubeDevice) -> Unit,
): SmartTubePlaybackState? {
    val fetched = runSuspendCatching {
        client.fetchNowPlaying(device, onTokenRefreshed = onTokenRefreshed).bindState
    }
    val bindState = fetched.getOrNull() ?: return null
    val isIdle =
        bindState.screenDisconnected ||
            bindState.playbackCleared ||
            bindState.videoId.isNullOrBlank() ||
            bindState.playerStatus == SmartTubePlayerStatus.IDLE
    if (isIdle) return null
    val base = buildDiscoveredSmartTubePlayback(bindState, queued = null)
    val resolved = metadataResolver?.let { r ->
        runSuspendCatching { r.resolve(bindState.videoId) }.getOrNull()
    }
    return if (resolved != null) {
        base.copy(
            entryId = resolved.entryId,
            title = resolved.title.ifBlank { base.title },
            channel = resolved.channel.ifBlank { base.channel },
        )
    } else {
        base
    }
}

internal fun applyCastStartedUiState(
    current: SmartTubeUiState,
    deviceId: String,
    merged: SmartTubePlaybackState,
    volume: Int?,
): SmartTubeUiState =
    current.copy(
        availabilityByDeviceId = current.availabilityByDeviceId + (deviceId to true),
        playbackByDeviceId = updatePlaybackMap(current.playbackByDeviceId, deviceId, merged),
        playback = merged,
        volume = volume ?: current.volume,
        lastError = null,
    )

internal fun applyDisconnectedScreenUiState(
    current: SmartTubeUiState,
    deviceId: String,
    errorMessage: String? = null,
): SmartTubeUiState =
    current.copy(
        availabilityByDeviceId = current.availabilityByDeviceId + (deviceId to false),
        playbackByDeviceId = current.playbackByDeviceId - deviceId,
        playback = SmartTubePlaybackState(),
        lastError = errorMessage ?: current.lastError,
    )

internal class SmartTubeForegroundPoller(
    private val scope: CoroutineScope,
    private val isAppInForeground: AtomicBoolean,
    private val shouldKeepPolling: () -> Boolean,
    private val pollOnce: suspend () -> Unit,
) {
    private val lock = Any()
    private var pollingJob: Job? = null
    private var consecutiveFailures: Int = 0

    fun resetFailures() {
        synchronized(lock) { consecutiveFailures = 0 }
    }

    fun recordFailure() {
        val shouldStop =
            synchronized(lock) {
                consecutiveFailures++
                consecutiveFailures >= MAX_CONSECUTIVE_POLL_FAILURES
            }
        if (shouldStop) {
            stop()
        }
    }

    fun start() {
        synchronized(lock) {
            if (isAppInForeground.get() && pollingJob?.isActive != true) {
                pollingJob = scope.launch {
                    while (
                        coroutineContext[Job]?.isActive == true &&
                            isAppInForeground.get() &&
                            shouldKeepPolling()
                    ) {
                        delay(POLL_INTERVAL_MS)
                        if (!isAppInForeground.get()) break
                        pollOnce()
                    }
                }
            }
        }
    }

    fun stop() {
        val jobToCancel =
            synchronized(lock) {
                val prev = pollingJob
                pollingJob = null
                prev
            }
        jobToCancel?.cancel()
    }
}

internal class SmartTubeMetadataCoordinator(
    private val scope: CoroutineScope,
    private val resolver: SmartTubeVideoMetadataResolver?,
) {
    private val lock = Any()
    private var metadataJob: Job? = null

    fun cancel() {
        val jobToCancel =
            synchronized(lock) {
                val prev = metadataJob
                metadataJob = null
                prev
            }
        jobToCancel?.cancel()
    }

    suspend fun awaitInFlight() {
        val activeJob = synchronized(lock) { metadataJob }
        if (activeJob != null && activeJob.isActive) {
            withTimeoutOrNull(PREFLIGHT_METADATA_TIMEOUT_MS) { activeJob.join() }
        }
    }

    fun scheduleIfNeeded(
        deviceId: String,
        playback: SmartTubePlaybackState,
        isNewVideo: Boolean,
        expectedGen: Long,
        onResolved:
            (
                deviceId: String,
                videoId: String,
                expectedGen: Long,
                ResolvedSmartTubeVideoMeta,
            ) -> Unit,
    ) {
        val activeResolver = resolver ?: return
        val videoId = playback.videoId ?: return
        val missingTitle =
            playback.title.isBlank() || playback.title == SMARTTUBE_DEFAULT_VIDEO_TITLE
        val shouldResolve =
            playback.isActive &&
                playback.origin == SmartTubePlaybackOrigin.EXTERNAL &&
                (isNewVideo || missingTitle)
        if (!shouldResolve) return
        val job = scope.launch {
            val resolved = runSuspendCatching { activeResolver.resolve(videoId) }.getOrNull()
            if (resolved != null) {
                onResolved(deviceId, videoId, expectedGen, resolved)
            }
        }
        val prev =
            synchronized(lock) {
                val old = metadataJob
                metadataJob = job
                old
            }
        prev?.cancel()
    }
}
