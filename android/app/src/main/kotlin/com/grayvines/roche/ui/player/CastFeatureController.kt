package com.grayvines.roche.ui.player

import com.grayvines.roche.playback.cast.CastSessionManager
import com.grayvines.roche.playback.smarttube.SmartTubeController
import com.grayvines.roche.playback.smarttube.SmartTubeVideoRequest
import com.grayvines.roche.playback.smarttube.VideoTapDestination
import com.grayvines.roche.playback.smarttube.resolveVideoTapDestination
import com.grayvines.roche.playback.smarttube.sanitizeSmartTubeError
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
    private val onCloseContextSheet: () -> Unit,
    private val onPauseLocalAudio: () -> Unit = {},
    private val hydrateVideoRequest: suspend (SmartTubeVideoRequest) -> SmartTubeVideoRequest = {
        it
    },
) {
    private val externalEffects = Channel<VideoLaunchEffect>(Channel.BUFFERED)
    val videoLaunchEffects: Flow<VideoLaunchEffect> = externalEffects.receiveAsFlow()

    suspend fun execute(action: MainAction.CastMutation) {
        if (executeChromecastAction(action)) return
        when (action) {
            is MainAction.PairSmartTube -> performPairSmartTube(action.code, action.name)
            is MainAction.ConnectSmartTube -> performConnectSmartTube(action.deviceId)
            is MainAction.DisconnectSmartTube -> performDisconnectSmartTube()
            is MainAction.RemoveSmartTubeDevice -> performRemoveSmartTube(action.deviceId)
            is MainAction.RefreshSmartTubeAvailability -> smartTubeController?.refreshAvailability()
            is MainAction.OpenVideo -> performOpenVideo(action)
            is MainAction.QueueVideoOnSmartTube -> performQueueVideo(action)
            else -> executeSmartTubeControl(action)
        }
    }

    private fun executeChromecastAction(action: MainAction.CastMutation): Boolean {
        val handled: Unit? =
            when (action) {
                is MainAction.StartCastDiscovery -> castSessionManager?.startDiscovery() ?: Unit
                is MainAction.StopCastDiscovery -> castSessionManager?.stopDiscovery() ?: Unit
                is MainAction.RestartCastDiscovery -> castSessionManager?.restartDiscovery() ?: Unit
                is MainAction.SelectCastRoute ->
                    castSessionManager?.selectRoute(action.routeId) ?: Unit
                is MainAction.DisconnectCast -> performDisconnectCast()
                is MainAction.SetCastVolume -> castSessionManager?.setVolume(action.volume) ?: Unit
                else -> null
            }
        return handled != null
    }

    private fun performDisconnectCast() {
        castSessionManager?.disconnect()
        showStatusMessage("Disconnected from Chromecast")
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
        controller.disconnect()
        showStatusMessage(prevName?.let { "Disconnected from $it" } ?: "Disconnected from TV")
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
        when (resolveVideoTapDestination(isConnected, request)) {
            is VideoTapDestination.CastToSmartTube -> {
                val tvName = controller?.state?.value?.connectedDevice?.name ?: DEFAULT_TV_LABEL
                controller
                    ?.castVideo(request)
                    ?.onSuccess { applied ->
                        if (applied) {
                            onPauseLocalAudio()
                            showStatusMessage("Casting to $tvName")
                        }
                    }
                    ?.onFailure { err ->
                        showStatusMessage(sanitizeSmartTubeError(err, "Could not cast video to TV"))
                    }
            }
            is VideoTapDestination.OpenExternal -> {
                externalEffects.trySend(VideoLaunchEffect.OpenExternalUrl(action.url))
            }
        }
    }

    private suspend fun performQueueVideo(action: MainAction.QueueVideoOnSmartTube) {
        onCloseContextSheet()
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
