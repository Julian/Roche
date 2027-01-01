package com.grayvines.roche.playback

import android.app.PendingIntent
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.ViewConfiguration
import androidx.annotation.OptIn
import androidx.core.graphics.scale
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionCommands
import com.google.common.util.concurrent.ListenableFuture
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.settings.clampPlaybackSpeed
import com.grayvines.roche.model.VolumeBoost
import com.grayvines.roche.playback.cast.CastBridgeCommand
import com.grayvines.roche.playback.cast.CastPlaybackBridge
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.guava.future

/**
 * Application-level host contract implemented by `RocheApp` so `playback` never depends on
 * `MainActivity` or `RocheApp` directly.
 */
interface PodcastPlaybackHost {
    val allowedLocalAudioDirs: List<File>

    val playbackController: PodcastPlayerController

    val playbackResumptionCollaborator: PlaybackResumptionCollaborator
        get() = NoOpPlaybackResumptionCollaborator

    val playbackSessionFile: File?
        get() = null

    fun hasActiveEpisodeInMemory(): Boolean = false

    fun createOpenPlayerPendingIntent(): PendingIntent

    @OptIn(UnstableApi::class) fun createAudioDataSourceFactory(): DataSource.Factory

    suspend fun loadPlaybackArtworkBytes(
        entryId: String?,
        artworkUrl: String?,
        timeoutMs: Long = RESUMPTION_ARTWORK_TIMEOUT_MS,
    ): ByteArray? = null
}

internal data class SessionMetadataKey(
    val entryId: String,
    val episodeTitle: String,
    val podcastTitle: String,
    val artworkUrl: String?,
    val durationMs: Long,
    val mediaCategory: AudioMediaCategory = AudioMediaCategory.SPOKEN_WORD,
    val hasArtworkBytes: Boolean = false,
)

internal fun AudioPlaybackMetadata.toMetadataKey(
    hasArtworkBytes: Boolean = false
): SessionMetadataKey =
    SessionMetadataKey(
        entryId = entryId,
        episodeTitle = episodeTitle,
        podcastTitle = podcastTitle,
        artworkUrl = artworkUrl,
        durationMs = durationMs,
        mediaCategory = mediaCategory,
        hasArtworkBytes = hasArtworkBytes,
    )

internal fun buildMedia3Metadata(
    metadata: AudioPlaybackMetadata,
    artworkBytes: ByteArray?,
): MediaMetadata {
    val isMusic = metadata.mediaCategory == AudioMediaCategory.MUSIC
    val fallbackTitle = if (isMusic) "Track" else "Podcast Episode"
    val fallbackSubtitle = if (isMusic) "Roche" else "Roche Podcasts"
    val mediaType =
        if (isMusic) MediaMetadata.MEDIA_TYPE_MUSIC else MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE
    val title = stripInlineMathDelimiters(metadata.episodeTitle).ifBlank { fallbackTitle }
    val subtitle = stripInlineMathDelimiters(metadata.podcastTitle).ifBlank { fallbackSubtitle }
    val builder =
        MediaMetadata.Builder()
            .setTitle(title)
            .setDisplayTitle(title)
            .setArtist(subtitle)
            .setAlbumTitle(subtitle)
            .setSubtitle(subtitle)
            .setMediaType(mediaType)
            .setIsBrowsable(false)
            .setIsPlayable(true)
    // Intentionally omit setArtworkUri so Media3/SystemUI never performs unvalidated or
    // cleartext artwork fetches; artwork is delivered via artworkData after safe loading.
    if (artworkBytes != null && artworkBytes.isNotEmpty()) {
        builder.setArtworkData(artworkBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
    }
    return builder.build()
}

internal fun compressArtworkBytes(bitmap: Bitmap): ByteArray {
    val maxDim = maxOf(bitmap.width, bitmap.height)
    val scaled =
        if (maxDim > MAX_NOTIFICATION_ARTWORK_PX && maxDim > 0) {
            val scale = MAX_NOTIFICATION_ARTWORK_PX.toFloat() / maxDim.toFloat()
            val targetW = (bitmap.width * scale).toInt().coerceAtLeast(1)
            val targetH = (bitmap.height * scale).toInt().coerceAtLeast(1)
            bitmap.scale(targetW, targetH)
        } else {
            null
        }
    val candidate = scaled ?: bitmap
    val softwareCopy =
        if (candidate.config == Bitmap.Config.HARDWARE) {
            candidate.copy(Bitmap.Config.ARGB_8888, false)
        } else {
            null
        }
    val targetBitmap = softwareCopy ?: candidate
    return try {
        ByteArrayOutputStream().use { out ->
            targetBitmap.compress(Bitmap.CompressFormat.JPEG, ARTWORK_JPEG_QUALITY, out)
            out.toByteArray()
        }
    } finally {
        if (softwareCopy != null && softwareCopy !== candidate) {
            softwareCopy.recycle()
        }
        if (scaled != null && scaled !== bitmap) {
            scaled.recycle()
        }
    }
}

internal fun isAllowedServiceMediaUri(
    isTrustedCaller: Boolean,
    uriString: String?,
    allowedLocalDirs: List<File>,
): Boolean =
    isTrustedCaller &&
        !uriString.isNullOrBlank() &&
        isSafeAudioPlaybackSource(uriString, allowedLocalDirs)

internal fun resolveSafeServiceMediaItems(
    isTrustedCaller: Boolean,
    mediaItems: List<MediaItem>,
    allowedLocalDirs: List<File>,
): List<MediaItem> {
    if (!isTrustedCaller) return emptyList()
    return mediaItems.mapNotNull { item ->
        val requestedUri = item.requestMetadata.mediaUri ?: item.localConfiguration?.uri
        if (
            requestedUri != null &&
                isAllowedServiceMediaUri(isTrustedCaller, requestedUri.toString(), allowedLocalDirs)
        ) {
            val sanitizedRequestMetadata =
                item.requestMetadata.buildUpon().setMediaUri(null).build()
            item
                .buildUpon()
                .setUri(requestedUri)
                .setRequestMetadata(sanitizedRequestMetadata)
                .build()
        } else {
            null
        }
    }
}

@OptIn(UnstableApi::class)
internal class RocheSessionForwardingPlayer(
    player: Player,
    private val hasNextProvider: () -> Boolean,
    private val mediaCategoryProvider: () -> AudioMediaCategory = {
        AudioMediaCategory.SPOKEN_WORD
    },
    private val consumeSmartRewindTargetMs: () -> Long?,
    private val onSkipToNextRequested: () -> Unit,
    private val onStopRequested: () -> Unit,
    private val clampCastSpeed: Boolean = false,
    private val onRequestedSpeedChanged: (Float) -> Unit = {},
) : ForwardingPlayer(player) {
    private val registeredListeners = CopyOnWriteArraySet<Player.Listener>()

    override fun addListener(listener: Player.Listener) {
        registeredListeners.add(listener)
        super.addListener(listener)
    }

    override fun removeListener(listener: Player.Listener) {
        registeredListeners.remove(listener)
        super.removeListener(listener)
    }

    internal fun notifyAvailableCommandsChanged() {
        val commands = availableCommands
        for (listener in registeredListeners) {
            listener.onAvailableCommandsChanged(commands)
        }
    }

    override fun getAvailableCommands(): Player.Commands {
        val builder = super.getAvailableCommands().buildUpon()
        SESSION_ALWAYS_AVAILABLE_PLAYER_COMMANDS.forEach(builder::add)
        if (shouldExposeSeekToNextCommand(mediaCategoryProvider(), hasNextProvider())) {
            SESSION_SEEK_TO_NEXT_PLAYER_COMMANDS.forEach(builder::add)
        } else {
            SESSION_SEEK_TO_NEXT_PLAYER_COMMANDS.forEach(builder::remove)
        }
        return builder.build()
    }

    override fun isCommandAvailable(command: Int): Boolean =
        getAvailableCommands().contains(command)

    override fun play() {
        consumeSmartRewindTargetMs()?.let { targetMs -> super.seekTo(targetMs) }
        super.play()
    }

    override fun seekToPrevious() {
        dispatchTransportSkip(SkipDirection.PREVIOUS)
    }

    override fun seekToPreviousMediaItem() {
        dispatchTransportSkip(SkipDirection.PREVIOUS)
    }

    override fun seekToNext() {
        dispatchTransportSkip(SkipDirection.NEXT)
    }

    override fun seekToNextMediaItem() {
        dispatchTransportSkip(SkipDirection.NEXT)
    }

    private fun dispatchTransportSkip(direction: SkipDirection) {
        when (resolveTransportSkipAction(mediaCategoryProvider(), direction, hasNextProvider())) {
            MediaButtonDispatchAction.SEEK_FORWARD -> super.seekForward()
            MediaButtonDispatchAction.SEEK_BACK -> super.seekBack()
            MediaButtonDispatchAction.SKIP_TO_NEXT -> onSkipToNextRequested()
            MediaButtonDispatchAction.RESTART_TRACK -> super.seekTo(0L)
            MediaButtonDispatchAction.TOGGLE_PLAY_PAUSE,
            MediaButtonDispatchAction.CONSUME_NO_OP,
            MediaButtonDispatchAction.PASS_THROUGH -> Unit
        }
    }

    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        onRequestedSpeedChanged(playbackParameters.speed)
        if (clampCastSpeed) {
            val clamped = CastPlaybackBridge.clampCastPlaybackSpeed(playbackParameters.speed)
            super.setPlaybackParameters(playbackParameters.withSpeed(clamped))
        } else {
            super.setPlaybackParameters(playbackParameters)
        }
    }

    override fun stop() {
        onStopRequested()
    }
}

internal val EXTERNAL_BLOCKED_PLAYER_CMDS: Set<Int> =
    setOf(Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_CHANGE_MEDIA_ITEMS)

internal val TRUSTED_CUSTOM_SESSION_ACTIONS: Set<String> =
    setOf(
        PodcastPlaybackService.ACTION_SET_SKIP_SILENCE,
        PodcastPlaybackService.ACTION_SET_VOLUME_BOOST,
        PodcastPlaybackService.ACTION_SET_HAS_NEXT,
        PodcastPlaybackService.ACTION_SET_MEDIA_CATEGORY,
        PodcastPlaybackService.ACTION_STOP_AND_RELEASE,
        PodcastPlaybackService.ACTION_CAST_BRIDGE_COMMAND,
    )

internal val PUBLIC_TRANSPORT_SESSION_ACTIONS: Set<String> =
    setOf(PodcastPlaybackService.ACTION_SKIP_TO_NEXT_QUEUED)

internal val RESUMPTION_LIBRARY_COMMAND_CODES: Set<Int> =
    setOf(
        SessionCommand.COMMAND_CODE_LIBRARY_GET_LIBRARY_ROOT,
        SessionCommand.COMMAND_CODE_LIBRARY_GET_CHILDREN,
    )

internal fun resolveTrustedCustomSessionActions(isTrustedCaller: Boolean): Set<String> =
    if (isTrustedCaller) TRUSTED_CUSTOM_SESSION_ACTIONS else emptySet()

internal fun resolveAllowedCustomSessionActions(isTrustedCaller: Boolean): Set<String> =
    if (isTrustedCaller) {
        TRUSTED_CUSTOM_SESSION_ACTIONS + PUBLIC_TRANSPORT_SESSION_ACTIONS
    } else {
        PUBLIC_TRANSPORT_SESSION_ACTIONS
    }

internal fun isCustomSessionActionAllowed(action: String, isTrustedCaller: Boolean): Boolean =
    action in resolveAllowedCustomSessionActions(isTrustedCaller)

@OptIn(UnstableApi::class)
internal fun resolveTrustedSessionCommands(isTrustedCaller: Boolean): SessionCommands {
    val commandsBuilder = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
    for (commandCode in RESUMPTION_LIBRARY_COMMAND_CODES) {
        commandsBuilder.add(commandCode)
    }
    for (action in resolveAllowedCustomSessionActions(isTrustedCaller)) {
        commandsBuilder.add(SessionCommand(action, Bundle.EMPTY))
    }
    return commandsBuilder.build()
}

internal fun resolveControllerPlayerCommandSet(
    baseCommands: Set<Int>,
    isTrustedCaller: Boolean,
): Set<Int> =
    if (isTrustedCaller) {
        baseCommands
    } else {
        baseCommands - EXTERNAL_BLOCKED_PLAYER_CMDS
    }

@OptIn(UnstableApi::class)
internal fun resolveControllerPlayerCmds(isTrustedCaller: Boolean): Player.Commands =
    if (isTrustedCaller) {
        MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS
    } else {
        MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
            .apply { EXTERNAL_BLOCKED_PLAYER_CMDS.forEach(::remove) }
            .build()
    }

class PodcastPlaybackService : MediaLibraryService() {
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private var serviceScope: CoroutineScope? = null
    private var exoPlayer: ExoPlayer? = null
    private var volumeBoostEngine: VolumeBoostEngine? = null
    private var audioSessionListener: Player.Listener? = null
    private var castBridge: CastPlaybackBridge? = null
    private var forwardingPlayer: RocheSessionForwardingPlayer? = null
    private var mediaSession: MediaLibrarySession? = null
    private var headsetHookTracker: HeadsetHookMultiTapTracker? = null
    private var pendingStopRunnable: Runnable? = null
    private var hasNextQueuedAudio: Boolean = false
    private var mediaCategory: AudioMediaCategory = AudioMediaCategory.SPOKEN_WORD

    override fun onCreate() {
        super.onCreate()
        ensureSessionCreated()
    }

    private fun activeServiceScope(): CoroutineScope {
        val current = serviceScope
        if (current != null && current.coroutineContext[Job]?.isActive == true) {
            return current
        }
        return CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also {
            serviceScope = it
        }
    }

    @OptIn(UnstableApi::class)
    private fun ensureSessionCreated(): MediaLibrarySession? {
        cancelPendingStop()
        return mediaSession ?: (application as? PodcastPlaybackHost)?.let(::createSessionForHost)
    }

    private fun cancelPendingStop() {
        pendingStopRunnable?.let(mainHandler::removeCallbacks)
        pendingStopRunnable = null
    }

    @OptIn(UnstableApi::class)
    private fun createSessionForHost(host: PodcastPlaybackHost): MediaLibrarySession {
        activeServiceScope()
        val initialState = host.playbackController.state.value
        hasNextQueuedAudio = initialState.hasNextQueuedAudio
        mediaCategory = initialState.mediaCategory
        val player = buildExoPlayer(host, mediaCategory)
        exoPlayer = player
        attachVolumeBoostEngine(player, initialState.volumeBoost)
        headsetHookTracker?.cancel()
        headsetHookTracker = buildHeadsetHookTracker(host)
        val onStop = {
            host.playbackController.flushCurrentProgressIfNeeded()
            host.playbackController.clearStateAfterExternalStop()
            scheduleStopAndRelease()
        }
        val onSpeedChanged: (Float) -> Unit = { speed -> castBridge?.recordRequestedSpeed(speed) }
        val exoForwarding =
            createForwardingPlayer(
                player = player,
                host = host,
                hasNextProvider = { hasNextQueuedAudio },
                mediaCategoryProvider = { mediaCategory },
                onStopRequested = onStop,
                clampCastSpeed = false,
                onRequestedSpeedChanged = onSpeedChanged,
            )
        val bridge =
            buildCastPlaybackBridge(
                host = host,
                player = player,
                exoForwarding = exoForwarding,
                onStop = onStop,
                onSpeedChanged = onSpeedChanged,
            )
        castBridge = bridge
        val initialForwarding = bridge.initialForwardingPlayer()
        forwardingPlayer = initialForwarding
        return MediaLibrarySession.Builder(this, initialForwarding, buildSessionCallback(host))
            .setId("${SESSION_ID}_${sessionSequence.incrementAndGet()}")
            .setSessionActivity(host.createOpenPlayerPendingIntent())
            .setMediaButtonPreferences(buildTransportButtons(mediaCategory, hasNextQueuedAudio))
            .build()
            .also { session ->
                mediaSession = session
                bridge.attachMediaSession(session)
            }
    }

    private fun buildHeadsetHookTracker(host: PodcastPlaybackHost): HeadsetHookMultiTapTracker =
        HeadsetHookMultiTapTracker(
            scheduler =
                DelayedTaskScheduler { delayMs, task ->
                    mainHandler.postDelayed(task, delayMs)
                    CancellableTask { mainHandler.removeCallbacks(task) }
                },
            categoryProvider = { mediaCategory },
            hasNextProvider = { hasNextQueuedAudio },
            onAction = { action ->
                mediaSession?.let { session ->
                    if (session.player.mediaItemCount > 0) {
                        executeMediaButtonDispatchAction(
                            action = action,
                            player = session.player,
                            onSkipToNextRequested = { host.playbackController.requestSkipToNext() },
                        )
                    }
                }
            },
            timeoutMs = ViewConfiguration.getDoubleTapTimeout().toLong(),
        )

    @OptIn(UnstableApi::class)
    private fun buildCastPlaybackBridge(
        host: PodcastPlaybackHost,
        player: ExoPlayer,
        exoForwarding: RocheSessionForwardingPlayer,
        onStop: () -> Unit,
        onSpeedChanged: (Float) -> Unit,
    ): CastPlaybackBridge =
        CastPlaybackBridge(
            context = this,
            exoPlayer = player,
            exoForwardingPlayer = exoForwarding,
            createCastForwardingPlayer = { castPlayer ->
                createForwardingPlayer(
                    player = castPlayer,
                    host = host,
                    hasNextProvider = { hasNextQueuedAudio },
                    mediaCategoryProvider = { mediaCategory },
                    onStopRequested = onStop,
                    clampCastSpeed = true,
                    onRequestedSpeedChanged = onSpeedChanged,
                )
            },
            onActiveForwardingPlayerChanged = { activeForwarding ->
                forwardingPlayer = activeForwarding
                activeForwarding.notifyAvailableCommandsChanged()
            },
            controllerPositionProvider = { host.playbackController.state.value.positionMs },
            onFlushProgressBeforeHandoff = {
                host.playbackController.flushCurrentProgressIfNeeded()
            },
            onCastError = { message -> host.playbackController.emitUiMessage(message) },
            onCastConnectConflict = { deviceName, remoteMedia ->
                host.playbackController.emitCastConnectConflict(deviceName, remoteMedia)
            },
        )

    @OptIn(UnstableApi::class)
    private fun attachVolumeBoostEngine(player: ExoPlayer, initialBoost: VolumeBoost) {
        val engine = VolumeBoostEngine(setPlayerVolume = { volume -> player.volume = volume })
        val listener =
            object : Player.Listener {
                override fun onAudioSessionIdChanged(audioSessionId: Int) {
                    engine.onAudioSessionIdChanged(audioSessionId)
                }
            }
        player.addListener(listener)
        volumeBoostEngine = engine
        audioSessionListener = listener
        engine.setVolumeBoost(initialBoost)
        engine.onAudioSessionIdChanged(player.audioSessionId)
    }

    @OptIn(UnstableApi::class)
    private fun buildExoPlayer(
        host: PodcastPlaybackHost,
        initialCategory: AudioMediaCategory,
    ): ExoPlayer {
        val audioDataSourceFactory = host.createAudioDataSourceFactory()
        return ExoPlayer.Builder(this)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(this).setDataSourceFactory(audioDataSourceFactory)
            )
            .setAudioAttributes(
                buildAudioAttributes(initialCategory),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setSeekBackIncrementMs(SEEK_BACK_INCREMENT_MS)
            .setSeekForwardIncrementMs(SEEK_FORWARD_INCREMENT_MS)
            .build()
    }

    @OptIn(UnstableApi::class)
    private fun buildSessionCallback(host: PodcastPlaybackHost): MediaLibrarySession.Callback =
        RocheMediaLibrarySessionCallback(
            servicePackageName = packageName,
            host = host,
            isCastingActive = { castBridge?.isCastingActive == true },
            onTrustedMediaItemsResolved = ::cancelPendingStop,
            recordRequestedMediaItem = { item -> castBridge?.recordRequestedMediaItem(item) },
            onMediaButtonEventRequested = { session, intent ->
                handleMediaButtonEvent(session, host, intent)
            },
            onPublicTransportCommand = { action -> handlePublicTransportCommand(host, action) },
            onTrustedCustomCommand = ::handleTrustedCustomCommand,
            onGetChildrenAsync = { session, parentId, page, pageSize, params ->
                activeServiceScope().future {
                    resolveLibraryChildrenResult(
                        host = host,
                        currentPlayer = session.player,
                        parentId = parentId,
                        page = page,
                        pageSize = pageSize,
                        params = params,
                    )
                }
            },
            onPlaybackResumptionAsync = { session, isForPlayback ->
                handlePlaybackResumption(session, host, isForPlayback)
            },
        )

    @OptIn(UnstableApi::class)
    private fun handlePlaybackResumption(
        session: MediaSession,
        host: PodcastPlaybackHost,
        isForPlayback: Boolean,
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        if (isForPlayback) {
            cancelPendingStop()
        }
        return activeServiceScope().future {
            if (isForPlayback) {
                resolvePlaybackResumptionForPlayback(
                    host = host,
                    currentPlayer = session.player,
                    isSessionStillActive = { mediaSession === session },
                    isCastingActive = { castBridge?.isCastingActive == true },
                    applyServicePlaybackConfig = { plan, mediaItem ->
                        applyResumedPlaybackConfigOnMain(session, plan, mediaItem)
                    },
                )
            } else {
                resolvePlaybackResumptionForDisplay(host = host, currentPlayer = session.player)
            }
        }
    }

    @OptIn(UnstableApi::class)
    internal fun applyResumedPlaybackConfigOnMain(
        session: MediaSession,
        plan: ResumablePlaybackPlan,
        mediaItem: MediaItem,
    ) {
        val clampedSpeed = clampPlaybackSpeed(plan.playbackSpeed)
        mediaCategory = plan.mediaCategory
        hasNextQueuedAudio = plan.hasNextQueuedAudio
        exoPlayer?.setAudioAttributes(
            buildAudioAttributes(plan.mediaCategory),
            /* handleAudioFocus = */ true,
        )
        exoPlayer?.skipSilenceEnabled = plan.skipSilenceEnabled
        volumeBoostEngine?.setVolumeBoost(plan.volumeBoost)
        exoPlayer?.playbackParameters = PlaybackParameters(clampedSpeed)
        if (castBridge?.isCastingActive == true) {
            session.player.playbackParameters = PlaybackParameters(clampedSpeed)
        }
        castBridge?.recordRequestedSpeed(clampedSpeed)
        castBridge?.recordRequestedMediaItem(mediaItem)
        session.setMediaButtonPreferences(
            buildTransportButtons(plan.mediaCategory, plan.hasNextQueuedAudio)
        )
        forwardingPlayer?.notifyAvailableCommandsChanged()
    }

    internal fun handleMediaButtonEvent(
        session: MediaSession,
        host: PodcastPlaybackHost,
        intent: Intent,
    ): Boolean {
        if (intent.action != Intent.ACTION_MEDIA_BUTTON) return false
        if (session.player.mediaItemCount == 0) {
            headsetHookTracker?.cancel()
            return false
        }
        val keyEvent =
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java) ?: return false
        return dispatchMediaButtonKeyEvent(
            intentAction = intent.action,
            keyCode = keyEvent.keyCode,
            keyAction = keyEvent.action,
            repeatCount = keyEvent.repeatCount,
            isCanceled = keyEvent.isCanceled,
            player = session.player,
            category = mediaCategory,
            hasNextQueuedAudio = hasNextQueuedAudio,
            headsetHookTracker = headsetHookTracker,
            onSkipToNextRequested = { host.playbackController.requestSkipToNext() },
        )
    }

    internal fun handlePublicTransportCommand(host: PodcastPlaybackHost, action: String) {
        if (action == ACTION_SKIP_TO_NEXT_QUEUED && hasNextQueuedAudio) {
            host.playbackController.requestSkipToNext()
        }
    }

    @OptIn(UnstableApi::class)
    internal fun handleTrustedCustomCommand(
        session: MediaSession,
        action: String,
        args: Bundle,
    ) {
        when (action) {
            ACTION_SET_SKIP_SILENCE -> {
                exoPlayer?.skipSilenceEnabled = args.getBoolean(EXTRA_SKIP_SILENCE, false)
            }
            ACTION_SET_VOLUME_BOOST -> {
                val boost = VolumeBoost.fromWireValueOrDefault(args.getString(EXTRA_VOLUME_BOOST))
                volumeBoostEngine?.setVolumeBoost(boost)
            }
            ACTION_SET_HAS_NEXT -> {
                val hasNext = args.getBoolean(EXTRA_HAS_NEXT, false)
                if (hasNextQueuedAudio != hasNext) {
                    hasNextQueuedAudio = hasNext
                    session.setMediaButtonPreferences(buildTransportButtons(mediaCategory, hasNext))
                    forwardingPlayer?.notifyAvailableCommandsChanged()
                }
            }
            ACTION_SET_MEDIA_CATEGORY -> {
                val next =
                    AudioMediaCategory.fromWireValueOrDefault(args.getString(EXTRA_MEDIA_CATEGORY))
                if (mediaCategory != next) {
                    mediaCategory = next
                    exoPlayer?.setAudioAttributes(
                        buildAudioAttributes(next),
                        /* handleAudioFocus = */ true,
                    )
                    session.setMediaButtonPreferences(
                        buildTransportButtons(next, hasNextQueuedAudio)
                    )
                    forwardingPlayer?.notifyAvailableCommandsChanged()
                }
            }
            ACTION_STOP_AND_RELEASE -> {
                scheduleStopAndRelease()
            }
            ACTION_CAST_BRIDGE_COMMAND -> {
                val cmdName = args.getString(EXTRA_CAST_BRIDGE_COMMAND)
                val cmd = cmdName?.let { name ->
                    CastBridgeCommand.entries.firstOrNull { it.name == name }
                }
                if (cmd != null) {
                    castBridge?.handleBridgeCommand(cmd)
                }
            }
        }
    }

    private fun scheduleStopAndRelease() {
        cancelPendingStop()
        val targetSession = mediaSession
        castBridge?.stopAllPlayers()
            ?: exoPlayer?.let { player ->
                player.stop()
                player.clearMediaItems()
            }
        val stopTask = Runnable {
            pendingStopRunnable = null
            if (mediaSession === targetSession) {
                stopAndReleaseService()
            }
        }
        pendingStopRunnable = stopTask
        mainHandler.post(stopTask)
    }

    private fun releaseSessionAndPlayer() {
        cancelPendingStop()
        serviceScope?.cancel()
        serviceScope = null
        headsetHookTracker?.cancel()
        headsetHookTracker = null
        mediaSession?.let { session ->
            if (isSessionAdded(session)) {
                removeSession(session)
            }
            session.release()
        }
        mediaSession = null
        forwardingPlayer = null
        hasNextQueuedAudio = false
        mediaCategory = AudioMediaCategory.SPOKEN_WORD
        castBridge?.release()
        castBridge = null
        audioSessionListener?.let { listener -> exoPlayer?.removeListener(listener) }
        audioSessionListener = null
        volumeBoostEngine?.release()
        volumeBoostEngine = null
        exoPlayer?.let { player ->
            player.stop()
            player.clearMediaItems()
            player.release()
        }
        exoPlayer = null
    }

    private fun stopAndReleaseService() {
        releaseSessionAndPlayer()
        stopSelf()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? =
        ensureSessionCreated()

    private fun persistPlaybackSessionOnTeardown() {
        val host = application as? PodcastPlaybackHost ?: return
        val player = castBridge?.activePlayer() ?: exoPlayer
        val activeEntryId = host.playbackController.state.value.currentEntryId
        val mediaId = player?.currentMediaItem?.mediaId
        val matchesActive = mediaId.isNullOrBlank() || mediaId == activeEntryId
        val hasMatchingMedia = player != null && player.mediaItemCount > 0 && matchesActive
        val livePos =
            if (hasMatchingMedia) {
                player.currentPosition.takeIf { it >= 0L }
            } else {
                null
            }
        val liveDur =
            if (hasMatchingMedia) {
                player.duration.takeIf { it > 0L && it != C.TIME_UNSET }
            } else {
                null
            }
        host.playbackController.persistSessionSnapshotWithLivePosition(
            livePositionMs = livePos,
            liveDurationMs = liveDur,
        )
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        persistPlaybackSessionOnTeardown()
        val player = castBridge?.activePlayer() ?: exoPlayer
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopAndReleaseService()
        }
    }

    override fun onDestroy() {
        persistPlaybackSessionOnTeardown()
        cancelPendingStop()
        releaseSessionAndPlayer()
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    companion object {
        private const val SESSION_ID = "RochePodcastMedia3Session"
        private val sessionSequence = AtomicLong(0L)
        internal const val SEEK_BACK_INCREMENT_MS = 15_000L
        internal const val SEEK_FORWARD_INCREMENT_MS = 30_000L
        const val ACTION_OPEN_PLAYER = "com.grayvines.roche.action.OPEN_PLAYER"
        const val EXTRA_OPEN_FULLSCREEN_PLAYER = "extra_open_fullscreen_player"

        internal const val ACTION_SET_SKIP_SILENCE = "com.grayvines.roche.session.SET_SKIP_SILENCE"
        internal const val ACTION_SET_VOLUME_BOOST = "com.grayvines.roche.session.SET_VOLUME_BOOST"
        internal const val ACTION_SET_HAS_NEXT = "com.grayvines.roche.session.SET_HAS_NEXT"
        internal const val ACTION_SET_MEDIA_CATEGORY =
            "com.grayvines.roche.session.SET_MEDIA_CATEGORY"
        internal const val ACTION_SKIP_TO_NEXT_QUEUED =
            "com.grayvines.roche.session.SKIP_TO_NEXT_QUEUED"
        internal const val ACTION_STOP_AND_RELEASE = "com.grayvines.roche.session.STOP_AND_RELEASE"
        internal const val ACTION_CAST_BRIDGE_COMMAND =
            "com.grayvines.roche.session.CAST_BRIDGE_COMMAND"
        internal const val EXTRA_SKIP_SILENCE = "extra_skip_silence"
        internal const val EXTRA_VOLUME_BOOST = "extra_volume_boost"
        internal const val EXTRA_HAS_NEXT = "extra_has_next"
        internal const val EXTRA_MEDIA_CATEGORY = "extra_media_category"
        internal const val EXTRA_CAST_BRIDGE_COMMAND = "extra_cast_bridge_command"

        internal val COMMAND_SET_SKIP_SILENCE =
            SessionCommand(ACTION_SET_SKIP_SILENCE, Bundle.EMPTY)
        internal val COMMAND_SET_VOLUME_BOOST =
            SessionCommand(ACTION_SET_VOLUME_BOOST, Bundle.EMPTY)
        internal val COMMAND_SET_HAS_NEXT = SessionCommand(ACTION_SET_HAS_NEXT, Bundle.EMPTY)
        internal val COMMAND_SET_MEDIA_CATEGORY =
            SessionCommand(ACTION_SET_MEDIA_CATEGORY, Bundle.EMPTY)
        internal val COMMAND_SKIP_TO_NEXT_QUEUED =
            SessionCommand(ACTION_SKIP_TO_NEXT_QUEUED, Bundle.EMPTY)
        internal val COMMAND_STOP_AND_RELEASE =
            SessionCommand(ACTION_STOP_AND_RELEASE, Bundle.EMPTY)
        internal val COMMAND_CAST_BRIDGE_COMMAND =
            SessionCommand(ACTION_CAST_BRIDGE_COMMAND, Bundle.EMPTY)
    }
}

private const val MAX_NOTIFICATION_ARTWORK_PX = 512
private const val ARTWORK_JPEG_QUALITY = 85

@OptIn(UnstableApi::class)
internal fun createForwardingPlayer(
    player: Player,
    host: PodcastPlaybackHost,
    hasNextProvider: () -> Boolean,
    mediaCategoryProvider: () -> AudioMediaCategory,
    onStopRequested: () -> Unit,
    clampCastSpeed: Boolean,
    onRequestedSpeedChanged: (Float) -> Unit,
): RocheSessionForwardingPlayer =
    RocheSessionForwardingPlayer(
        player = player,
        hasNextProvider = hasNextProvider,
        mediaCategoryProvider = mediaCategoryProvider,
        consumeSmartRewindTargetMs = { host.playbackController.consumeSmartRewindTargetMs() },
        onSkipToNextRequested = { host.playbackController.requestSkipToNext() },
        onStopRequested = onStopRequested,
        clampCastSpeed = clampCastSpeed,
        onRequestedSpeedChanged = onRequestedSpeedChanged,
    )
