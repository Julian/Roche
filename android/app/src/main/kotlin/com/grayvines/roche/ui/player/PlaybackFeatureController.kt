package com.grayvines.roche.ui.player

import com.grayvines.roche.data.FeedRepository
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.model.VolumeBoost
import com.grayvines.roche.playback.AudioMediaCategory
import com.grayvines.roche.playback.PodcastPlaybackOrchestrator
import com.grayvines.roche.playback.PodcastPlayerController
import com.grayvines.roche.playback.SleepTimerMode
import com.grayvines.roche.playback.cast.CastAudioSourceResolver
import com.grayvines.roche.playback.cast.CastBridgeCommand
import com.grayvines.roche.playback.cast.CastHandoffLogic
import com.grayvines.roche.playback.cast.CastRemoteMediaState
import com.grayvines.roche.playback.cast.CastSessionManager
import com.grayvines.roche.playback.cast.ChromecastUiState
import com.grayvines.roche.playback.formatSleepTimerToast
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.formatErrorDetail
import kotlinx.coroutines.flow.first

private const val DEFAULT_CHROMECAST_LABEL = "Chromecast"
private const val DEFAULT_EPISODE_LABEL = "Podcast Episode"

internal data class PlaybackHostCallbacks(
    val onOpenFullscreenPlayer: (entryId: String, closeReader: Boolean) -> Unit,
    val onCloseFullscreenPlayer: () -> Unit,
    val onClearAllModals: () -> Unit,
    val onClearPlayerModals: () -> Unit,
    val onCloseReaderForPlayback: (entryId: String) -> Unit,
    val onShowStatusMessage: (String) -> Unit,
    val onOpenCastAudioConflict:
        (
            deviceName: String,
            remoteMedia: CastRemoteMediaState,
            requestedEntryId: String,
            requestedTitle: String,
            openFullscreen: Boolean,
        ) -> Unit =
        { _, _, _, _, _ ->
        },
    val onCloseCastAudioConflict: () -> Unit = {},
)

internal class PlaybackFeatureController(
    private val playerController: PodcastPlayerController,
    private val playbackOrchestrator: PodcastPlaybackOrchestrator,
    private val settingsRepository: SettingsRepository,
    private val feedsRepository: FeedRepository,
    private val callbacks: PlaybackHostCallbacks,
    private val castSessionManager: CastSessionManager? = null,
    private val resolveEntryTitle: suspend (entryId: String) -> String? = { null },
    private val resolveEntryRemoteAudioUrl: suspend (entryId: String) -> String? = { null },
    private val castStateProvider: () -> ChromecastUiState? = { castSessionManager?.state?.value },
    private val disconnectCastAndAwait: suspend (stopCasting: Boolean) -> Unit = { stopCasting ->
        castSessionManager?.disconnectAndAwait(stopCasting = stopCasting)
    },
) {
    suspend fun execute(action: MainAction.PlaybackMutation) {
        when (action) {
            is MainAction.PlayAudioEntry -> playAudioEntry(action.entryId, action.openFullscreen)
            is MainAction.ConfirmReplaceCastAudio ->
                performConfirmReplaceCastAudio(action.entryId, action.openFullscreen)
            is MainAction.ConfirmPlayAudioLocally ->
                performConfirmPlayAudioLocally(action.entryId, action.openFullscreen)
            MainAction.TogglePlayPause -> performTogglePlayPause()
            is MainAction.SeekPlayerToFraction -> playerController.seekToFraction(action.fraction)
            is MainAction.SeekPlayerToMs -> playerController.seekToMs(action.positionMs)
            is MainAction.SkipPlayerBySeconds -> playerController.skipBySeconds(action.deltaSeconds)
            MainAction.SkipToNextQueuedAudio -> performSkipToNextQueuedAudio()
            MainAction.DismissMiniPlayer -> performDismissMiniPlayer()
            else -> executeSettingsMutation(action)
        }
    }

    private suspend fun executeSettingsMutation(action: MainAction.PlaybackMutation) {
        when (action) {
            is MainAction.SetPlaybackSpeed ->
                playbackOrchestrator.performSetPlaybackSpeed(
                    playerController = playerController,
                    speed = action.speed,
                    applyToCurrentPodcast = action.applyToCurrentPodcast,
                )
            is MainAction.SetRememberPodcastSpeed ->
                performSetRememberPodcastSpeed(action.feedId, action.enabled)
            is MainAction.SetSkipSilence -> performSetSkipSilence(action.enabled)
            is MainAction.SetDefaultVolumeBoost -> performSetDefaultVolumeBoost(action.volumeBoost)
            is MainAction.SetSmartRewind -> performSetSmartRewind(action.enabled)
            is MainAction.SetSleepTimerMode -> performSetSleepTimerMode(action.mode)
            else -> Unit
        }
    }

    private suspend fun performConfirmReplaceCastAudio(entryId: String, openFullscreen: Boolean) {
        callbacks.onCloseCastAudioConflict()
        if (playerController.state.value.currentEntryId == entryId) {
            playerController.flushCurrentProgressIfNeeded()
        }
        val canCast =
            CastAudioSourceResolver.isValidPublicCastUrl(resolveEntryRemoteAudioUrl(entryId))
        if (canCast) {
            playerController.sendCastBridgeCommand(CastBridgeCommand.FORCE_CAST_HANDOFF)
        } else {
            callbacks.onShowStatusMessage("This episode is stored locally and can't be cast")
        }
        playAudioEntryInternal(
            entryId = entryId,
            openFullscreen = openFullscreen,
            toggleIfCurrent = false,
            forceReload = canCast,
        )
    }

    private suspend fun performConfirmPlayAudioLocally(entryId: String, openFullscreen: Boolean) {
        callbacks.onCloseCastAudioConflict()
        val deviceName = castStateProvider()?.connectedDeviceName ?: DEFAULT_CHROMECAST_LABEL
        // Synchronously detach MediaSession back to ExoPlayer and await Cast session teardown
        // before starting local playback so the new episode can NEVER race onto Chromecast.
        playerController.sendCastBridgeCommand(CastBridgeCommand.DETACH_TO_LOCAL)
        disconnectCastAndAwait(false)
        callbacks.onShowStatusMessage(
            "Disconnected from $deviceName — playback continues on device"
        )
        playAudioEntryInternal(
            entryId = entryId,
            openFullscreen = openFullscreen,
            toggleIfCurrent = false,
        )
    }

    suspend fun playAudioEntry(entryId: String, openFullscreen: Boolean = true) {
        val currentLocalId = playerController.state.value.currentEntryId
        val remoteMedia = activeCastRemoteMediaOrNull()
        val localMatchesRemote =
            currentLocalId != null &&
                CastHandoffLogic.matchesLocalAudio(
                    localMediaId = currentLocalId,
                    localRemoteAudioUrl = playerController.activeRemoteAudioUrl,
                    remoteMediaId = remoteMedia?.mediaId,
                    remoteContentId = remoteMedia?.contentId,
                    remoteHasActiveMedia = remoteMedia != null,
                )
        // Clicking the already-loaded local episode (while Chromecast plays external audio)
        // toggles local playback instead of prompting a bogus Cast conflict.
        if (
            currentLocalId == entryId && !localMatchesRemote && !playerController.needsBackendLoad
        ) {
            playAudioEntryInternal(entryId = entryId, openFullscreen = openFullscreen)
            return
        }
        if (
            remoteMedia != null &&
                !localMatchesRemote &&
                handleRemoteCastBeforePlay(
                    entryId = entryId,
                    openFullscreen = openFullscreen,
                    remoteMedia = remoteMedia,
                )
        ) {
            return
        }
        playAudioEntryInternal(entryId = entryId, openFullscreen = openFullscreen)
    }

    private fun activeCastRemoteMediaOrNull(): CastRemoteMediaState? {
        val castState = castStateProvider() ?: return null
        return castState.remoteMedia?.takeIf { castState.isConnected && it.isActive }
    }

    private suspend fun handleRemoteCastBeforePlay(
        entryId: String,
        openFullscreen: Boolean,
        remoteMedia: CastRemoteMediaState,
    ): Boolean {
        val requestedRemoteUrl = resolveEntryRemoteAudioUrl(entryId)
        val sameAsRemote =
            CastHandoffLogic.matchesLocalAudio(
                localMediaId = entryId,
                localRemoteAudioUrl = requestedRemoteUrl,
                remoteMediaId = remoteMedia.mediaId,
                remoteContentId = remoteMedia.contentId,
                remoteHasActiveMedia = true,
            )
        val deviceName = castStateProvider()?.connectedDeviceName ?: DEFAULT_CHROMECAST_LABEL
        return if (sameAsRemote) {
            if (playerController.state.value.currentEntryId != entryId) {
                callbacks.onShowStatusMessage("Already playing on $deviceName")
                true
            } else {
                false
            }
        } else {
            val requestedTitle =
                resolveEntryTitle(entryId)?.takeIf { it.isNotBlank() } ?: DEFAULT_EPISODE_LABEL
            callbacks.onOpenCastAudioConflict(
                deviceName,
                remoteMedia,
                entryId,
                requestedTitle,
                openFullscreen,
            )
            true
        }
    }

    private suspend fun playAudioEntryInternal(
        entryId: String,
        openFullscreen: Boolean,
        toggleIfCurrent: Boolean = !openFullscreen,
        forceReload: Boolean = false,
    ): Boolean =
        playbackOrchestrator.playAudioEntry(
            playerController = playerController,
            entryId = entryId,
            toggleIfCurrent = toggleIfCurrent,
            forceReload = forceReload,
            onPlaybackStarted = {
                if (openFullscreen) {
                    callbacks.onClearAllModals()
                    callbacks.onCloseReaderForPlayback(entryId)
                    callbacks.onOpenFullscreenPlayer(entryId, true)
                }
            },
        )

    private suspend fun performTogglePlayPause() {
        val current = playerController.state.value
        val entryId = current.currentEntryId
        if (entryId != null && !current.isPlaying && !playerController.isBackendSuppressed) {
            if (playerController.needsBackendLoad) {
                val remoteMedia = activeCastRemoteMediaOrNull()
                if (
                    remoteMedia != null &&
                        handleRemoteCastBeforePlay(
                            entryId = entryId,
                            openFullscreen = false,
                            remoteMedia = remoteMedia,
                        )
                ) {
                    return
                }
            }
            val handled =
                playAudioEntryInternal(
                    entryId = entryId,
                    openFullscreen = false,
                    toggleIfCurrent = false,
                    forceReload =
                        playerController.isBackendFailed || playerController.needsBackendLoad,
                )
            if (handled) return
        }
        val smartRewind = settingsRepository.settings.first().smartRewindEnabled
        playerController.togglePlayPause(smartRewindEnabled = smartRewind)
    }

    private fun performDismissMiniPlayer() {
        callbacks.onClearPlayerModals()
        playerController.flushCurrentProgressIfNeeded()
        playerController.stopAndClear()
        callbacks.onCloseFullscreenPlayer()
    }

    private suspend fun performSkipToNextQueuedAudio() {
        val currentId = playerController.state.value.currentEntryId
        val wasIdle = currentId.isNullOrBlank()
        val remoteMedia =
            if (wasIdle || playerController.needsBackendLoad) {
                activeCastRemoteMediaOrNull()
            } else {
                null
            }
        val localMatchesRemote =
            currentId != null &&
                CastHandoffLogic.matchesLocalAudio(
                    localMediaId = currentId,
                    localRemoteAudioUrl = playerController.activeRemoteAudioUrl,
                    remoteMediaId = remoteMedia?.mediaId,
                    remoteContentId = remoteMedia?.contentId,
                    remoteHasActiveMedia = remoteMedia != null,
                )
        if (remoteMedia != null && !localMatchesRemote) {
            val nextEntry =
                playbackOrchestrator.peekNextQueuedAudioEntry(excludeEntryId = currentId)
            if (
                nextEntry != null &&
                    handleRemoteCastBeforePlay(
                        entryId = nextEntry.id,
                        openFullscreen = wasIdle,
                        remoteMedia = remoteMedia,
                    )
            ) {
                return
            }
        }
        playbackOrchestrator.performSkipToNextQueuedAudio(
            playerController = playerController,
            onPlaybackStarted = {
                if (wasIdle) {
                    callbacks.onClearPlayerModals()
                    playerController.state.value.currentEntryId?.let { activeId ->
                        callbacks.onOpenFullscreenPlayer(activeId, false)
                    }
                }
            },
        )
    }

    private suspend fun performSetSkipSilence(enabled: Boolean) {
        settingsRepository.update { it.copy(skipSilenceEnabled = enabled) }
        playbackOrchestrator.syncPlayerFromLatestSettings(
            playerController = playerController,
            fallbackSkipSilence = enabled,
        )
    }

    private suspend fun performSetDefaultVolumeBoost(volumeBoost: VolumeBoost) {
        settingsRepository.update { it.copy(defaultVolumeBoost = volumeBoost) }
        playbackOrchestrator.syncPlayerFromLatestSettings(
            playerController = playerController,
            fallbackVolumeBoost = volumeBoost,
        )
    }

    private suspend fun performSetSmartRewind(enabled: Boolean) {
        settingsRepository.update { it.copy(smartRewindEnabled = enabled) }
        playbackOrchestrator.syncPlayerFromLatestSettings(
            playerController = playerController,
            fallbackSmartRewind = enabled,
        )
    }

    private fun performSetSleepTimerMode(mode: SleepTimerMode) {
        playerController.setSleepTimerMode(mode)
        callbacks.onShowStatusMessage(
            formatSleepTimerToast(
                mode = mode,
                mediaCategory = playerController.state.value.mediaCategory,
            )
        )
    }

    private suspend fun performSetRememberPodcastSpeed(feedId: String, enabled: Boolean) {
        if (playerController.state.value.mediaCategory == AudioMediaCategory.MUSIC) return
        val currentSpeed = playerController.state.value.playbackSpeed
        feedsRepository
            .setFeedPlaybackSpeed(
                feedId = feedId,
                speed = if (enabled) currentSpeed else null,
            )
            .onFailure { error ->
                callbacks.onShowStatusMessage(
                    "Feed update failed (${formatErrorDetail(error, "error")})"
                )
            }
    }
}
