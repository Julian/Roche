package com.grayvines.roche.ui.player

import com.grayvines.roche.data.FeedRepository
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.model.VolumeBoost
import com.grayvines.roche.playback.PodcastPlaybackOrchestrator
import com.grayvines.roche.playback.PodcastPlayerController
import com.grayvines.roche.playback.SleepTimerMode
import com.grayvines.roche.playback.formatSleepTimerToast
import com.grayvines.roche.ui.shell.MainAction
import kotlinx.coroutines.flow.first

internal data class PlaybackHostCallbacks(
    val onOpenFullscreenPlayer: (entryId: String, closeReader: Boolean) -> Unit,
    val onCloseFullscreenPlayer: () -> Unit,
    val onClearAllModals: () -> Unit,
    val onClearPlayerModals: () -> Unit,
    val onCloseReaderForPlayback: (entryId: String) -> Unit,
    val onShowStatusMessage: (String) -> Unit,
)

internal class PlaybackFeatureController(
    private val playerController: PodcastPlayerController,
    private val playbackOrchestrator: PodcastPlaybackOrchestrator,
    private val settingsRepository: SettingsRepository,
    private val feedsRepository: FeedRepository,
    private val callbacks: PlaybackHostCallbacks,
) {
    suspend fun execute(action: MainAction.PlaybackMutation) {
        when (action) {
            is MainAction.PlayAudioEntry -> playAudioEntry(action.entryId, action.openFullscreen)
            MainAction.TogglePlayPause -> performTogglePlayPause()
            is MainAction.SeekPlayerToFraction -> playerController.seekToFraction(action.fraction)
            is MainAction.SeekPlayerToMs -> playerController.seekToMs(action.positionMs)
            is MainAction.SkipPlayerBySeconds -> playerController.skipBySeconds(action.deltaSeconds)
            MainAction.SkipToNextQueuedAudio -> performSkipToNextQueuedAudio()
            MainAction.DismissMiniPlayer -> performDismissMiniPlayer()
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
        }
    }

    suspend fun playAudioEntry(entryId: String, openFullscreen: Boolean = true) {
        playbackOrchestrator.playAudioEntry(
            playerController = playerController,
            entryId = entryId,
            toggleIfCurrent = !openFullscreen,
            onPlaybackStarted = {
                if (openFullscreen) {
                    callbacks.onCloseReaderForPlayback(entryId)
                    callbacks.onOpenFullscreenPlayer(entryId, true)
                    callbacks.onClearAllModals()
                }
            },
        )
    }

    private suspend fun performTogglePlayPause() {
        val smartRewind = settingsRepository.settings.first().smartRewindEnabled
        playerController.togglePlayPause(smartRewindEnabled = smartRewind)
    }

    private fun performDismissMiniPlayer() {
        playerController.flushCurrentProgressIfNeeded()
        playerController.stopAndClear()
        callbacks.onCloseFullscreenPlayer()
        callbacks.onClearPlayerModals()
    }

    private suspend fun performSkipToNextQueuedAudio() {
        val wasIdle = !playerController.state.value.hasActiveEpisode
        playbackOrchestrator.performSkipToNextQueuedAudio(
            playerController = playerController,
            onPlaybackStarted = {
                if (wasIdle) {
                    playerController.state.value.currentEntryId?.let { activeId ->
                        callbacks.onOpenFullscreenPlayer(activeId, false)
                    }
                    callbacks.onClearPlayerModals()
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
        callbacks.onShowStatusMessage(formatSleepTimerToast(mode))
    }

    private suspend fun performSetRememberPodcastSpeed(feedId: String, enabled: Boolean) {
        val currentSpeed = playerController.state.value.playbackSpeed
        feedsRepository.setFeedPlaybackSpeed(
            feedId = feedId,
            speed = if (enabled) currentSpeed else null,
        )
    }
}
