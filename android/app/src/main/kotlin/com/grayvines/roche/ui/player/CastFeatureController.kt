package com.grayvines.roche.ui.player

import com.grayvines.roche.core.extractYoutubeVideoId
import com.grayvines.roche.playback.cast.CastSessionManager
import com.grayvines.roche.playback.smarttube.SmartTubeController
import com.grayvines.roche.playback.smarttube.SmartTubePlaybackState
import com.grayvines.roche.playback.smarttube.SmartTubeVideoRequest
import com.grayvines.roche.playback.smarttube.sanitizeSmartTubeError
import com.grayvines.roche.playback.smarttube.shouldCastVideoToSmartTube
import com.grayvines.roche.ui.shell.MainAction
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow

sealed interface VideoLaunchEffect {
    data class OpenExternalUrl(val url: String) : VideoLaunchEffect
}

internal class CastFeatureController(
    private val castSessionManager: CastSessionManager?,
    private val smartTubeController: SmartTubeController?,
    private val showStatusMessage: (String) -> Unit,
    private val onPauseLocalAudio: () -> Unit = {},
    private val onPrepareDetachCastKeepPlaying: suspend () -> Unit = {},
    private val onPrepareStopCastRemote: suspend () -> Unit = {},
    private val hydrateVideoRequest: suspend (SmartTubeVideoRequest) -> SmartTubeVideoRequest = {
        it
    },
    private val onOpenSmartTubeConflict:
        (
            deviceName: String,
            currentPlayback: SmartTubePlaybackState,
            requested: SmartTubeVideoRequest,
        ) -> Unit =
        { _, _, _ ->
        },
    private val onCloseSmartTubeConflict: () -> Unit = {},
    private val onOpenSmartTubeRemote: () -> Unit = {},
) {
    private val externalEffects = Channel<VideoLaunchEffect>(Channel.BUFFERED)
    val videoLaunchEffects: Flow<VideoLaunchEffect> = externalEffects.receiveAsFlow()

    @Volatile private var inFlightPreflightUrl: String? = null

    suspend fun execute(action: MainAction.CastMutation) {
        if (executeChromecastAction(action)) return
        when (action) {
            is MainAction.PairSmartTube -> performPairSmartTube(action.code, action.name)
            is MainAction.ConnectSmartTube -> performConnectSmartTube(action.deviceId)
            is MainAction.DisconnectSmartTube -> performDisconnectSmartTube()
            is MainAction.RemoveSmartTubeDevice -> performRemoveSmartTube(action.deviceId)
            is MainAction.RefreshSmartTubeAvailability -> smartTubeController?.refreshAvailability()
            is MainAction.OpenVideo -> performOpenVideo(action)
            is MainAction.ConfirmReplaceSmartTubeVideo -> performConfirmReplaceVideo(action.request)
            is MainAction.OpenVideoLocally -> performOpenVideoLocally(action.url)
            is MainAction.QueueVideoOnSmartTube -> performQueueVideo(action)
            else -> executeSmartTubeControl(action)
        }
    }

    private suspend fun executeChromecastAction(action: MainAction.CastMutation): Boolean =
        executeChromecastDiscoveryAction(action) || executeChromecastRemoteAction(action)

    private suspend fun executeChromecastDiscoveryAction(action: MainAction.CastMutation): Boolean {
        val handled =
            when (action) {
                is MainAction.StartCastDiscovery -> castSessionManager?.startDiscovery() ?: Unit
                is MainAction.StopCastDiscovery -> castSessionManager?.stopDiscovery() ?: Unit
                is MainAction.RestartCastDiscovery -> castSessionManager?.restartDiscovery() ?: Unit
                is MainAction.SelectCastRoute ->
                    castSessionManager?.selectRoute(action.routeId) ?: Unit
                is MainAction.DisconnectCast -> performDisconnectCast(stopCasting = true)
                is MainAction.DetachCastKeepPlaying -> performDisconnectCast(stopCasting = false)
                else -> null
            }
        return handled != null
    }

    private suspend fun executeChromecastRemoteAction(action: MainAction.CastMutation): Boolean {
        val handled =
            when (action) {
                is MainAction.CastRemoteTogglePlayPause ->
                    castSessionManager?.toggleRemotePlayPause() ?: Unit
                is MainAction.CastRemoteSeekBy ->
                    castSessionManager?.seekRemoteBy(action.deltaMs) ?: Unit
                is MainAction.CastRemoteSeekTo ->
                    castSessionManager?.seekRemoteTo(action.positionMs) ?: Unit
                is MainAction.CastRemoteStop -> performStopCastRemote()
                is MainAction.SetCastVolume -> castSessionManager?.setVolume(action.volume) ?: Unit
                else -> null
            }
        return handled != null
    }

    private suspend fun performDisconnectCast(stopCasting: Boolean) {
        val prevName = castSessionManager?.state?.value?.connectedDeviceName ?: "Chromecast"
        val hadActiveMedia = castSessionManager?.state?.value?.hasActiveRemoteMedia == true
        if (!stopCasting) {
            onPrepareDetachCastKeepPlaying()
        }
        castSessionManager?.disconnect(stopCasting = stopCasting)
        val msg =
            if (!stopCasting && hadActiveMedia) {
                "Disconnected from $prevName — playback continues on device"
            } else {
                "Disconnected from $prevName"
            }
        showStatusMessage(msg)
    }

    private suspend fun performStopCastRemote() {
        onPrepareStopCastRemote()
        castSessionManager?.stopRemoteMedia()
        castSessionManager?.disconnect(stopCasting = true)
        showStatusMessage("Stopped Chromecast playback")
    }

    private suspend fun executeSmartTubeControl(action: MainAction.CastMutation) {
        val controller = smartTubeController ?: return
        val result =
            when (action) {
                MainAction.SmartTubeTogglePlayPause -> controller.togglePlayPause()
                is MainAction.SmartTubeSeekTo -> controller.seekTo(action.seconds)
                is MainAction.SmartTubeSeekBy -> controller.seekBy(action.deltaSeconds)
                MainAction.SmartTubeStop -> controller.stop()
                is MainAction.SmartTubeSetVolume -> controller.setVolume(action.volume)
                else -> Result.success(Unit)
            }
        result.onFailure { err ->
            showStatusMessage(sanitizeSmartTubeError(err, "TV command failed"))
        }
    }

    private suspend fun performPairSmartTube(code: String, name: String?) {
        val controller = smartTubeController ?: return
        controller
            .pair(code = code, customName = name)
            .onSuccess { device -> showStatusMessage("Linked ${device.name}") }
            .onFailure { err ->
                showStatusMessage(sanitizeSmartTubeError(err, "TV linking failed"))
            }
    }

    private suspend fun performConnectSmartTube(deviceId: String) {
        val controller = smartTubeController ?: return
        controller
            .connect(deviceId)
            .onSuccess { device -> showStatusMessage("Connected to ${device.name}") }
            .onFailure { err ->
                showStatusMessage(sanitizeSmartTubeError(err, "Could not connect to TV"))
            }
    }

    private suspend fun performDisconnectSmartTube() {
        val controller = smartTubeController ?: return
        val prevName = controller.state.value.connectedDevice?.name
        val wasPlaying = controller.state.value.playback.isActive
        controller.disconnect()
        val label = prevName ?: "TV"
        showStatusMessage(
            if (wasPlaying) {
                "Disconnected from $label — playback continues on TV"
            } else {
                "Disconnected from $label"
            }
        )
    }

    private suspend fun performRemoveSmartTube(deviceId: String) {
        val controller = smartTubeController ?: return
        val removedName =
            controller.state.value.devices.firstOrNull { it.id == deviceId }?.name
                ?: DEFAULT_TV_LABEL
        controller.removeDevice(deviceId)
        showStatusMessage("Removed $removedName")
    }

    private suspend fun performOpenVideo(action: MainAction.OpenVideo) {
        if (inFlightPreflightUrl == action.url) return
        val rawRequest =
            SmartTubeVideoRequest(
                entryId = action.entryId,
                url = action.url,
                title = action.title,
                channel = action.channel,
                readProgress = action.readProgress,
                durationSeconds = action.durationSeconds,
            )
        val controller = smartTubeController
        val isConnected = controller?.isConnected == true
        val request = if (isConnected) hydrateVideoRequest(rawRequest) else rawRequest
        if (!shouldCastVideoToSmartTube(isConnected, request.url) || controller == null) {
            externalEffects.trySend(VideoLaunchEffect.OpenExternalUrl(action.url))
            return
        }
        inFlightPreflightUrl = action.url
        try {
            val tvName = controller.state.value.connectedDevice?.name ?: DEFAULT_TV_LABEL
            if (checkAndHandleSmartTubePreflight(controller, tvName, request)) {
                return
            }
            castVideoNow(controller, tvName, request)
        } finally {
            if (inFlightPreflightUrl == action.url) {
                inFlightPreflightUrl = null
            }
        }
    }

    private suspend fun checkAndHandleSmartTubePreflight(
        controller: SmartTubeController,
        tvName: String,
        request: SmartTubeVideoRequest,
    ): Boolean {
        val requestedVideoId = extractYoutubeVideoId(request.url) ?: return false
        if (!controller.state.value.playback.isActive) {
            showStatusMessage("Checking $tvName…")
        }
        val conflict = controller.preflightPlaybackConflictCheck(requestedVideoId)
        val live = controller.state.value.playback
        return when {
            conflict != null -> {
                onOpenSmartTubeConflict(tvName, conflict, request)
                true
            }
            live.isActive && live.videoId == requestedVideoId -> {
                onOpenSmartTubeRemote()
                showStatusMessage("Already playing on $tvName")
                true
            }
            else -> {
                false
            }
        }
    }

    private suspend fun performConfirmReplaceVideo(request: SmartTubeVideoRequest) {
        onCloseSmartTubeConflict()
        val controller = smartTubeController ?: return
        val tvName = controller.state.value.connectedDevice?.name ?: DEFAULT_TV_LABEL
        castVideoNow(controller, tvName, request)
    }

    private fun performOpenVideoLocally(url: String) {
        onCloseSmartTubeConflict()
        externalEffects.trySend(VideoLaunchEffect.OpenExternalUrl(url))
    }

    private suspend fun castVideoNow(
        controller: SmartTubeController,
        tvName: String,
        request: SmartTubeVideoRequest,
    ) {
        controller
            .castVideo(request)
            .onSuccess { applied ->
                if (applied) {
                    onPauseLocalAudio()
                    showStatusMessage("Casting to $tvName")
                }
            }
            .onFailure { err ->
                showStatusMessage(sanitizeSmartTubeError(err, "Could not cast video to TV"))
            }
    }

    private suspend fun performQueueVideo(action: MainAction.QueueVideoOnSmartTube) {
        val controller = smartTubeController
        if (controller == null || !controller.isConnected) {
            showStatusMessage("Connect a linked TV first")
            return
        }
        val hydrated =
            hydrateVideoRequest(
                SmartTubeVideoRequest(
                    entryId = action.entryId,
                    url = action.url,
                    title = action.title,
                    channel = action.channel,
                )
            )
        val tvName = controller.state.value.connectedDevice?.name ?: DEFAULT_TV_LABEL
        controller
            .queueVideo(
                url = hydrated.url,
                title = hydrated.title,
                entryId = hydrated.entryId,
                channel = hydrated.channel.orEmpty(),
            )
            .onSuccess { showStatusMessage("Queued on $tvName") }
            .onFailure { err ->
                showStatusMessage(sanitizeSmartTubeError(err, "Could not queue video on TV"))
            }
    }

    private companion object {
        const val DEFAULT_TV_LABEL = "Linked TV"
    }
}
