package com.grayvines.roche.playback

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.SessionCommand
import com.grayvines.roche.model.EntryKind

enum class AudioMediaCategory(val wireValue: String) {
    SPOKEN_WORD("spoken_word"),
    MUSIC("music");

    companion object {
        fun fromEntryKind(kind: EntryKind): AudioMediaCategory =
            if (kind == EntryKind.SONG) MUSIC else SPOKEN_WORD

        fun fromWireValueOrDefault(raw: String?): AudioMediaCategory {
            val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return SPOKEN_WORD
            return entries.firstOrNull { it.wireValue.equals(clean, ignoreCase = true) }
                ?: SPOKEN_WORD
        }
    }
}

enum class SkipDirection {
    NEXT,
    PREVIOUS,
}

enum class MediaButtonDispatchAction {
    SEEK_FORWARD,
    SEEK_BACK,
    SKIP_TO_NEXT,
    RESTART_TRACK,
    TOGGLE_PLAY_PAUSE,
    CONSUME_NO_OP,
    PASS_THROUGH,
}

fun resolveTransportSkipAction(
    category: AudioMediaCategory,
    direction: SkipDirection,
    hasNextQueuedAudio: Boolean,
): MediaButtonDispatchAction =
    when (category) {
        AudioMediaCategory.SPOKEN_WORD ->
            when (direction) {
                SkipDirection.NEXT -> MediaButtonDispatchAction.SEEK_FORWARD
                SkipDirection.PREVIOUS -> MediaButtonDispatchAction.SEEK_BACK
            }
        AudioMediaCategory.MUSIC ->
            when (direction) {
                SkipDirection.NEXT ->
                    if (hasNextQueuedAudio) {
                        MediaButtonDispatchAction.SKIP_TO_NEXT
                    } else {
                        MediaButtonDispatchAction.CONSUME_NO_OP
                    }
                SkipDirection.PREVIOUS -> MediaButtonDispatchAction.RESTART_TRACK
            }
    }

fun resolveMediaKeyEventAction(
    keyCode: Int,
    action: Int,
    repeatCount: Int,
    category: AudioMediaCategory,
    hasNextQueuedAudio: Boolean,
): MediaButtonDispatchAction =
    when (keyCode) {
        KeyEvent.KEYCODE_MEDIA_NEXT ->
            if (action == KeyEvent.ACTION_DOWN && repeatCount == 0) {
                resolveTransportSkipAction(category, SkipDirection.NEXT, hasNextQueuedAudio)
            } else {
                MediaButtonDispatchAction.CONSUME_NO_OP
            }
        KeyEvent.KEYCODE_MEDIA_PREVIOUS ->
            if (action == KeyEvent.ACTION_DOWN && repeatCount == 0) {
                resolveTransportSkipAction(category, SkipDirection.PREVIOUS, hasNextQueuedAudio)
            } else {
                MediaButtonDispatchAction.CONSUME_NO_OP
            }
        else -> MediaButtonDispatchAction.PASS_THROUGH
    }

internal fun executeMediaButtonDispatchAction(
    action: MediaButtonDispatchAction,
    player: Player,
    onSkipToNextRequested: () -> Unit,
): Boolean =
    when (action) {
        MediaButtonDispatchAction.SEEK_FORWARD -> {
            player.seekForward()
            true
        }
        MediaButtonDispatchAction.SEEK_BACK -> {
            player.seekBack()
            true
        }
        MediaButtonDispatchAction.SKIP_TO_NEXT -> {
            onSkipToNextRequested()
            true
        }
        MediaButtonDispatchAction.RESTART_TRACK -> {
            player.seekTo(0L)
            true
        }
        MediaButtonDispatchAction.TOGGLE_PLAY_PAUSE -> {
            togglePlayPauseOnPlayer(player)
            true
        }
        MediaButtonDispatchAction.CONSUME_NO_OP -> {
            true
        }
        MediaButtonDispatchAction.PASS_THROUGH -> {
            false
        }
    }

internal fun togglePlayPauseOnPlayer(player: Player) {
    val shouldPlay =
        !player.playWhenReady ||
            player.playbackState == Player.STATE_IDLE ||
            player.playbackState == Player.STATE_ENDED ||
            player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE
    if (shouldPlay) {
        when (player.playbackState) {
            Player.STATE_IDLE -> player.prepare()
            Player.STATE_ENDED -> player.seekToDefaultPosition()
            else -> Unit
        }
        player.play()
    } else {
        player.pause()
    }
}

@Suppress("LongParameterList")
internal fun dispatchMediaButtonKeyEvent(
    intentAction: String?,
    keyCode: Int?,
    keyAction: Int,
    repeatCount: Int,
    isCanceled: Boolean,
    player: Player,
    category: AudioMediaCategory,
    hasNextQueuedAudio: Boolean,
    headsetHookTracker: HeadsetHookMultiTapTracker?,
    onSkipToNextRequested: () -> Unit,
): Boolean {
    if (intentAction != Intent.ACTION_MEDIA_BUTTON || keyCode == null) {
        return false
    }
    if (player.mediaItemCount == 0) {
        headsetHookTracker?.cancel()
        return false
    }
    return if (keyCode == KeyEvent.KEYCODE_HEADSETHOOK) {
        headsetHookTracker?.onKeyEvent(keyAction, repeatCount, isCanceled) ?: false
    } else {
        val action =
            resolveMediaKeyEventAction(
                keyCode = keyCode,
                action = keyAction,
                repeatCount = repeatCount,
                category = category,
                hasNextQueuedAudio = hasNextQueuedAudio,
            )
        executeMediaButtonDispatchAction(
            action = action,
            player = player,
            onSkipToNextRequested = onSkipToNextRequested,
        )
    }
}

internal fun interface CancellableTask {
    fun cancel()
}

internal fun interface DelayedTaskScheduler {
    fun schedule(delayMs: Long, task: Runnable): CancellableTask
}

internal class HeadsetHookMultiTapTracker(
    private val scheduler: DelayedTaskScheduler,
    private val categoryProvider: () -> AudioMediaCategory,
    private val hasNextProvider: () -> Boolean,
    private val onAction: (MediaButtonDispatchAction) -> Unit,
    private val timeoutMs: Long = DEFAULT_HEADSET_MULTI_TAP_TIMEOUT_MS,
) {
    private var tapCount: Int = 0
    private var pendingTask: CancellableTask? = null
    private var pendingGeneration: Long = 0L
    private var inLongPress: Boolean = false

    fun onKeyEvent(action: Int, repeatCount: Int, isCanceled: Boolean = false): Boolean =
        when {
            repeatCount > 0 -> handleLongPress(action)
            action == KeyEvent.ACTION_DOWN -> handleTapDown(isCanceled)
            action == KeyEvent.ACTION_UP -> handleTapUp(isCanceled)
            else -> false
        }

    fun cancel() {
        pendingGeneration += 1L
        pendingTask?.cancel()
        pendingTask = null
        tapCount = 0
        inLongPress = false
    }

    private fun handleLongPress(action: Int): Boolean {
        pendingGeneration += 1L
        pendingTask?.cancel()
        pendingTask = null
        tapCount = 0
        inLongPress = action == KeyEvent.ACTION_DOWN
        return false
    }

    private fun handleTapDown(isCanceled: Boolean): Boolean {
        pendingGeneration += 1L
        pendingTask?.cancel()
        pendingTask = null
        return if (isCanceled) {
            tapCount = 0
            inLongPress = false
            false
        } else {
            inLongPress = false
            tapCount += 1
            true
        }
    }

    private fun handleTapUp(isCanceled: Boolean): Boolean =
        when {
            inLongPress -> {
                inLongPress = false
                false
            }
            isCanceled -> {
                pendingGeneration += 1L
                pendingTask?.cancel()
                pendingTask = null
                tapCount = 0
                false
            }
            tapCount > 0 -> {
                scheduleTapResolution()
                true
            }
            else -> {
                false
            }
        }

    private fun scheduleTapResolution() {
        val generation = ++pendingGeneration
        pendingTask =
            scheduler.schedule(timeoutMs) {
                if (pendingGeneration == generation) {
                    pendingTask = null
                    val resolvedTaps = tapCount
                    tapCount = 0
                    val action =
                        when {
                            resolvedTaps == SINGLE_TAP_COUNT ->
                                MediaButtonDispatchAction.TOGGLE_PLAY_PAUSE
                            resolvedTaps == DOUBLE_TAP_COUNT ->
                                resolveTransportSkipAction(
                                    category = categoryProvider(),
                                    direction = SkipDirection.NEXT,
                                    hasNextQueuedAudio = hasNextProvider(),
                                )
                            resolvedTaps >= TRIPLE_TAP_COUNT ->
                                resolveTransportSkipAction(
                                    category = categoryProvider(),
                                    direction = SkipDirection.PREVIOUS,
                                    hasNextQueuedAudio = hasNextProvider(),
                                )
                            else -> MediaButtonDispatchAction.CONSUME_NO_OP
                        }
                    onAction(action)
                }
            }
    }
}

internal data class TransportButtonSpec(
    val icon: Int,
    val displayName: String,
    val slot: Int,
    val playerCommand: Int? = null,
    val sessionAction: String? = null,
)

@OptIn(UnstableApi::class)
internal fun resolveTransportButtonSpecs(
    category: AudioMediaCategory,
    hasNextQueuedAudio: Boolean,
): List<TransportButtonSpec> = buildList {
    when (category) {
        AudioMediaCategory.SPOKEN_WORD -> {
            add(
                TransportButtonSpec(
                    icon = CommandButton.ICON_SKIP_BACK_15,
                    displayName = "Rewind 15s",
                    slot = CommandButton.SLOT_BACK,
                    playerCommand = Player.COMMAND_SEEK_BACK,
                )
            )
            add(
                TransportButtonSpec(
                    icon = CommandButton.ICON_SKIP_FORWARD_30,
                    displayName = "Fast-forward 30s",
                    slot = CommandButton.SLOT_FORWARD,
                    playerCommand = Player.COMMAND_SEEK_FORWARD,
                )
            )
            if (hasNextQueuedAudio) {
                add(
                    TransportButtonSpec(
                        icon = CommandButton.ICON_NEXT,
                        displayName = "Next episode",
                        slot = CommandButton.SLOT_OVERFLOW,
                        sessionAction = PodcastPlaybackService.ACTION_SKIP_TO_NEXT_QUEUED,
                    )
                )
            }
        }
        AudioMediaCategory.MUSIC -> {
            add(
                TransportButtonSpec(
                    icon = CommandButton.ICON_PREVIOUS,
                    displayName = "Restart track",
                    slot = CommandButton.SLOT_BACK,
                    playerCommand = Player.COMMAND_SEEK_TO_PREVIOUS,
                )
            )
            if (hasNextQueuedAudio) {
                add(
                    TransportButtonSpec(
                        icon = CommandButton.ICON_NEXT,
                        displayName = "Next track",
                        slot = CommandButton.SLOT_FORWARD,
                        playerCommand = Player.COMMAND_SEEK_TO_NEXT,
                    )
                )
            }
        }
    }
}

@OptIn(UnstableApi::class)
internal fun buildTransportButtons(
    category: AudioMediaCategory,
    hasNextQueuedAudio: Boolean,
): List<CommandButton> =
    resolveTransportButtonSpecs(category, hasNextQueuedAudio).map { spec ->
        CommandButton.Builder(spec.icon)
            .setDisplayName(spec.displayName)
            .setSlots(spec.slot)
            .apply {
                val playerCmd = spec.playerCommand
                val sessionAct = spec.sessionAction
                if (playerCmd != null) {
                    setPlayerCommand(playerCmd)
                } else if (sessionAct != null) {
                    val command =
                        if (sessionAct == PodcastPlaybackService.ACTION_SKIP_TO_NEXT_QUEUED) {
                            PodcastPlaybackService.COMMAND_SKIP_TO_NEXT_QUEUED
                        } else {
                            SessionCommand(sessionAct, Bundle.EMPTY)
                        }
                    setSessionCommand(command)
                }
            }
            .build()
    }

internal val SESSION_ALWAYS_AVAILABLE_PLAYER_COMMANDS: Set<Int> =
    setOf(
        Player.COMMAND_PLAY_PAUSE,
        Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
        Player.COMMAND_SEEK_BACK,
        Player.COMMAND_SEEK_FORWARD,
        Player.COMMAND_SET_SPEED_AND_PITCH,
        Player.COMMAND_STOP,
        Player.COMMAND_SEEK_TO_PREVIOUS,
        Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
    )

internal val SESSION_SEEK_TO_NEXT_PLAYER_COMMANDS: Set<Int> =
    setOf(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)

internal fun shouldExposeSeekToNextCommand(
    category: AudioMediaCategory,
    hasNextQueuedAudio: Boolean,
): Boolean = category == AudioMediaCategory.SPOKEN_WORD || hasNextQueuedAudio

internal fun resolveSessionAvailableCommandSet(
    baseCommands: Set<Int>,
    category: AudioMediaCategory,
    hasNextQueuedAudio: Boolean,
): Set<Int> {
    val withBase = baseCommands + SESSION_ALWAYS_AVAILABLE_PLAYER_COMMANDS
    return if (shouldExposeSeekToNextCommand(category, hasNextQueuedAudio)) {
        withBase + SESSION_SEEK_TO_NEXT_PLAYER_COMMANDS
    } else {
        withBase - SESSION_SEEK_TO_NEXT_PLAYER_COMMANDS
    }
}

internal fun buildAudioAttributes(category: AudioMediaCategory): AudioAttributes {
    val contentType =
        when (category) {
            AudioMediaCategory.SPOKEN_WORD -> C.AUDIO_CONTENT_TYPE_SPEECH
            AudioMediaCategory.MUSIC -> C.AUDIO_CONTENT_TYPE_MUSIC
        }
    return AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(contentType).build()
}

private const val DEFAULT_HEADSET_MULTI_TAP_TIMEOUT_MS = 300L
private const val SINGLE_TAP_COUNT = 1
private const val DOUBLE_TAP_COUNT = 2
private const val TRIPLE_TAP_COUNT = 3
