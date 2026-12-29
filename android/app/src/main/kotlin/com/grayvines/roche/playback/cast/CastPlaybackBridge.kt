package com.grayvines.roche.playback.cast

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.cast.RemoteCastPlayer
import androidx.media3.cast.SessionAvailabilityListener
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.playback.PodcastPlaybackService
import com.grayvines.roche.playback.RocheSessionForwardingPlayer

private const val CAST_STATUS_SETTLE_TIMEOUT_MS = 600L

enum class CastBridgeCommand {
    FORCE_CAST_HANDOFF,
    DETACH_TO_LOCAL,
    PREPARE_DETACH_KEEP_PLAYING,
    PREPARE_CAST_STOP,
}

internal object CastHandoffLogic {
    fun shouldAcceptCastPositionTick(
        mediaItemCount: Int,
        playbackState: Int,
        positionMs: Long,
    ): Boolean = mediaItemCount > 0 && playbackState != Player.STATE_IDLE && positionMs > 0L

    fun resolveSafeCastPositionMs(
        isCastMediaLoaded: Boolean,
        playbackState: Int,
        livePositionMs: Long,
        preTeardownPositionMs: Long,
        controllerFallbackPositionMs: Long,
    ): Long {
        val trustLive =
            isCastMediaLoaded &&
                playbackState != Player.STATE_IDLE &&
                livePositionMs > 0L &&
                livePositionMs != C.TIME_UNSET
        return when {
            trustLive -> livePositionMs
            preTeardownPositionMs > 0L -> preTeardownPositionMs
            else -> controllerFallbackPositionMs.coerceAtLeast(0L)
        }
    }

    fun shouldHandoffToCast(activeItem: MediaItem?): Boolean =
        activeItem == null || CastAudioSourceResolver.resolveMediaItemCastUrl(activeItem) != null

    /**
     * Returns `true` ONLY when active remote Chromecast media matches the given local episode by
     * `mediaId` or public audio stream URL (`contentId`). External non-Roche media (`mediaId ==
     * null` and non-matching URL) always returns `false`.
     */
    fun matchesLocalAudio(
        localMediaId: String?,
        localRemoteAudioUrl: String?,
        remoteMediaId: String?,
        remoteContentId: String?,
        remoteHasActiveMedia: Boolean,
    ): Boolean {
        if (!remoteHasActiveMedia) return false
        val cleanLocalId = localMediaId?.trim()?.takeIf { it.isNotEmpty() }
        val cleanRemoteId = remoteMediaId?.trim()?.takeIf { it.isNotEmpty() }
        val idMatched =
            cleanLocalId != null && cleanRemoteId != null && cleanLocalId == cleanRemoteId
        val cleanLocalUrl = localRemoteAudioUrl?.trim()?.takeIf { it.isNotEmpty() }
        val cleanRemoteUrl = remoteContentId?.trim()?.takeIf { it.isNotEmpty() }
        val urlMatched =
            cleanLocalUrl != null && cleanRemoteUrl != null && cleanLocalUrl == cleanRemoteUrl
        return idMatched || urlMatched
    }

    /**
     * Returns `true` when the Chromecast already has active media playing/paused that is NOT the
     * same episode as the local [MediaItem], so callers avoid silently overwriting playback started
     * by another device or app.
     */
    fun hasConflictingRemoteMedia(
        localMediaId: String?,
        localRemoteAudioUrl: String?,
        remoteMediaId: String?,
        remoteContentId: String?,
        remoteHasActiveMedia: Boolean,
    ): Boolean =
        remoteHasActiveMedia &&
            !matchesLocalAudio(
                localMediaId = localMediaId,
                localRemoteAudioUrl = localRemoteAudioUrl,
                remoteMediaId = remoteMediaId,
                remoteContentId = remoteContentId,
                remoteHasActiveMedia = true,
            )
}

/**
 * Coordinates seamless `ExoPlayer` ↔ `RemoteCastPlayer` handoff inside [PodcastPlaybackService].
 *
 * Never hijacks active external Chromecast playback, never falls back to untrusted remote
 * `MediaItem` URIs on local speaker restore, and supports explicit synchronous bridge commands for
 * "Replace & cast now", "Play on phone (keep device playing)", "Disconnect (keep playing)", and
 * "Stop".
 */
@OptIn(UnstableApi::class)
internal class CastPlaybackBridge(
    context: Context,
    private val exoPlayer: ExoPlayer,
    private val exoForwardingPlayer: RocheSessionForwardingPlayer,
    private val createCastForwardingPlayer: (Player) -> RocheSessionForwardingPlayer,
    private val onActiveForwardingPlayerChanged: (RocheSessionForwardingPlayer) -> Unit,
    private val controllerPositionProvider: () -> Long,
    private val onFlushProgressBeforeHandoff: () -> Unit,
    private val onCastError: (String) -> Unit,
    private val onCastConnectConflict:
        (deviceName: String, remoteMedia: CastRemoteMediaState) -> Unit =
        { _, _ ->
        },
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val remoteCastPlayer: RemoteCastPlayer? = buildRemoteCastPlayerOrNull(appContext)
    private val castForwardingPlayer: RocheSessionForwardingPlayer? =
        remoteCastPlayer?.let(createCastForwardingPlayer)

    private var castContext: CastContext? = null
    private var mediaSession: MediaSession? = null
    private var isReleased: Boolean = false
    private var lastRequestedMediaItem: MediaItem? = null
    private var lastRequestedSpeed: Float = 1.0f
    private var lastKnownCastPositionMs: Long = 0L
    private var preTeardownCastPositionMs: Long = 0L
    private var lastKnownCastPlayWhenReady: Boolean = false
    private var nextTeardownRestorePaused: Boolean = false
    private var suppressTeardownRestore: Boolean = false
    private var pendingHandoffAfterCastContextInit: Boolean = false
    private var pendingStatusSettleCallback: RemoteMediaClient.Callback? = null
    private var pendingStatusSettleClient: RemoteMediaClient? = null
    private var pendingStatusSettleRunnable: Runnable? = null

    var isCastingActive: Boolean = false
        private set

    private val castPositionTracker =
        object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (!isCastingActive) return
                val pos = player.currentPosition
                if (
                    CastHandoffLogic.shouldAcceptCastPositionTick(
                        mediaItemCount = player.mediaItemCount,
                        playbackState = player.playbackState,
                        positionMs = pos,
                    )
                ) {
                    lastKnownCastPositionMs = pos
                    lastKnownCastPlayWhenReady = player.playWhenReady
                }
            }
        }

    private val sessionAvailabilityListener =
        object : SessionAvailabilityListener {
            override fun onCastSessionAvailable() {
                handoffExoToCast()
            }

            override fun onCastSessionUnavailable() {
                handoffCastToExo()
            }
        }

    private val sessionTeardownListener =
        object : SessionManagerListener<CastSession> {
            override fun onSessionStarting(session: CastSession) = Unit

            override fun onSessionStarted(session: CastSession, sessionId: String) = Unit

            override fun onSessionStartFailed(session: CastSession, error: Int) = Unit

            override fun onSessionEnding(session: CastSession) {
                capturePreTeardownState()
            }

            override fun onSessionEnded(session: CastSession, error: Int) = Unit

            override fun onSessionResuming(session: CastSession, sessionId: String) = Unit

            override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) = Unit

            override fun onSessionResumeFailed(session: CastSession, error: Int) = Unit

            override fun onSessionSuspended(session: CastSession, reason: Int) {
                capturePreTeardownState()
            }
        }

    init {
        remoteCastPlayer?.addListener(castPositionTracker)
        remoteCastPlayer?.setSessionAvailabilityListener(sessionAvailabilityListener)
        registerCastTeardownObserver()
    }

    fun initialForwardingPlayer(): RocheSessionForwardingPlayer {
        // Always start safely on ExoPlayer; CastContext initializes asynchronously, so any
        // active Cast session is inspected and handed off via `handoffExoToCast()` once
        // `castContext` is available (preventing cold-start hijack of active external media).
        isCastingActive = false
        return exoForwardingPlayer
    }

    fun attachMediaSession(session: MediaSession) {
        mediaSession = session
        if (remoteCastPlayer?.isCastSessionAvailable == true && !isCastingActive) {
            handoffExoToCast()
        }
    }

    fun handleBridgeCommand(command: CastBridgeCommand) {
        when (command) {
            CastBridgeCommand.FORCE_CAST_HANDOFF -> forceSwitchToCast()
            CastBridgeCommand.DETACH_TO_LOCAL -> detachToLocal()
            CastBridgeCommand.PREPARE_DETACH_KEEP_PLAYING -> nextTeardownRestorePaused = true
            CastBridgeCommand.PREPARE_CAST_STOP -> prepareForCastStop()
        }
    }

    private fun prepareForCastStop() {
        suppressTeardownRestore = true
        lastRequestedMediaItem = null
    }

    internal fun forceSwitchToCast() {
        pendingHandoffAfterCastContextInit = false
        cancelPendingStatusSettle()
        val castForwarding = castForwardingPlayer ?: return
        if (remoteCastPlayer?.isCastSessionAvailable != true) return
        if (!isCastingActive) {
            switchSessionToCast(castForwarding)
        }
    }

    internal fun detachToLocal() {
        pendingHandoffAfterCastContextInit = false
        cancelPendingStatusSettle()
        if (isCastingActive) {
            isCastingActive = false
            preTeardownCastPositionMs = 0L
            mediaSession?.setPlayer(exoForwardingPlayer)
            onActiveForwardingPlayerChanged(exoForwardingPlayer)
        }
        nextTeardownRestorePaused = false
        suppressTeardownRestore = false
    }

    fun recordRequestedMediaItem(item: MediaItem) {
        lastRequestedMediaItem = item
        preTeardownCastPositionMs = 0L
        lastKnownCastPositionMs = 0L
        suppressTeardownRestore = false
        nextTeardownRestorePaused = false
    }

    fun recordRequestedSpeed(speed: Float) {
        if (speed > 0f) {
            lastRequestedSpeed = speed
        }
    }

    fun activePlayer(): Player =
        if (isCastingActive && remoteCastPlayer != null) {
            remoteCastPlayer
        } else {
            exoPlayer
        }

    fun stopAllPlayers() {
        cancelPendingStatusSettle()
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
        // Only stop RemoteCastPlayer when Roche actually owns active Cast playback; dismissing
        // local audio must NEVER kill unrelated external Chromecast media.
        if (isCastingActive && lastRequestedMediaItem != null) {
            remoteCastPlayer?.let { cast ->
                runCatchingIgnoring {
                    cast.stop()
                    cast.clearMediaItems()
                }
            }
        }
        lastRequestedMediaItem = null
        lastKnownCastPositionMs = 0L
        preTeardownCastPositionMs = 0L
        lastKnownCastPlayWhenReady = false
    }

    fun release() {
        isReleased = true
        pendingHandoffAfterCastContextInit = false
        cancelPendingStatusSettle()
        mediaSession = null
        lastRequestedMediaItem = null
        runCatchingIgnoring {
            castContext
                ?.sessionManager
                ?.removeSessionManagerListener(sessionTeardownListener, CastSession::class.java)
        }
        castContext = null
        remoteCastPlayer?.let { cast ->
            runCatchingIgnoring {
                cast.setSessionAvailabilityListener(null)
                cast.removeListener(castPositionTracker)
                cast.release()
            }
        }
    }

    internal fun capturePreTeardownState() {
        if (!isCastingActive || lastRequestedMediaItem == null) return
        val cast = remoteCastPlayer
        val castMediaCount = cast?.mediaItemCount ?: 0
        val captured =
            CastHandoffLogic.resolveSafeCastPositionMs(
                isCastMediaLoaded = castMediaCount > 0,
                playbackState = cast?.playbackState ?: Player.STATE_IDLE,
                livePositionMs = cast?.currentPosition ?: C.TIME_UNSET,
                preTeardownPositionMs = lastKnownCastPositionMs,
                controllerFallbackPositionMs = controllerPositionProvider(),
            )
        if (captured > 0L) {
            preTeardownCastPositionMs = captured
        }
        if (cast != null && cast.mediaItemCount > 0 && cast.playbackState != Player.STATE_IDLE) {
            lastKnownCastPlayWhenReady = cast.playWhenReady
        }
        onFlushProgressBeforeHandoff()
    }

    internal fun handoffExoToCast() {
        val cast = remoteCastPlayer ?: return
        val castForwarding = castForwardingPlayer ?: return
        if (isCastingActive) return
        val ctx = castContext
        if (ctx == null) {
            // Defer handoff until async CastContext init finishes so we can inspect
            // RemoteMediaClient.
            pendingHandoffAfterCastContextInit = true
            return
        }
        pendingHandoffAfterCastContextInit = false
        val activeItem = exoPlayer.currentMediaItem ?: lastRequestedMediaItem
        val remoteClient = ctx.sessionManager.currentCastSession?.remoteMediaClient
        val remoteMedia = readRemoteMediaState(remoteClient)
        val castHasMedia = cast.mediaItemCount > 0 && cast.playbackState != Player.STATE_IDLE

        // Wait briefly for initial MEDIA_STATUS from a newly joined Cast session (both when idle
        // and when local audio is loaded) so we never race ahead and hijack active remote audio.
        val statusPending =
            remoteClient != null &&
                runCatching { remoteClient.mediaStatus }.getOrNull() == null &&
                !castHasMedia
        if (statusPending) {
            scheduleStatusSettleThenHandoff(remoteClient)
            return
        }
        completeHandoffWithKnownRemoteState(
            cast = cast,
            castForwarding = castForwarding,
            activeItem = activeItem,
            remoteMedia = remoteMedia,
            castHasMedia = castHasMedia,
        )
    }

    private fun scheduleStatusSettleThenHandoff(remoteClient: RemoteMediaClient) {
        cancelPendingStatusSettle()
        val finishSettle = Runnable {
            cancelPendingStatusSettle()
            completeSettledHandoffIfReady(remoteClient)
        }
        val callback =
            object : RemoteMediaClient.Callback() {
                override fun onStatusUpdated() {
                    mainHandler.post(finishSettle)
                }
            }
        pendingStatusSettleClient = remoteClient
        pendingStatusSettleCallback = callback
        pendingStatusSettleRunnable = finishSettle
        runCatchingIgnoring {
            remoteClient.registerCallback(callback)
            remoteClient.requestStatus()
        }
        mainHandler.postDelayed(finishSettle, CAST_STATUS_SETTLE_TIMEOUT_MS)
    }

    private fun completeSettledHandoffIfReady(remoteClient: RemoteMediaClient) {
        if (isReleased || isCastingActive) return
        val cast = remoteCastPlayer?.takeIf { it.isCastSessionAvailable } ?: return
        val castForwarding = castForwardingPlayer ?: return
        val activeItem = exoPlayer.currentMediaItem ?: lastRequestedMediaItem
        val settledMedia = readRemoteMediaState(remoteClient)
        val castHasMedia = cast.mediaItemCount > 0 && cast.playbackState != Player.STATE_IDLE
        completeHandoffWithKnownRemoteState(
            cast = cast,
            castForwarding = castForwarding,
            activeItem = activeItem,
            remoteMedia = settledMedia,
            castHasMedia = castHasMedia,
        )
    }

    internal fun cancelPendingStatusSettle() {
        pendingStatusSettleRunnable?.let(mainHandler::removeCallbacks)
        pendingStatusSettleRunnable = null
        val client = pendingStatusSettleClient
        val cb = pendingStatusSettleCallback
        pendingStatusSettleClient = null
        pendingStatusSettleCallback = null
        if (client != null && cb != null) {
            runCatchingIgnoring { client.unregisterCallback(cb) }
        }
    }

    private fun completeHandoffWithKnownRemoteState(
        cast: RemoteCastPlayer,
        castForwarding: RocheSessionForwardingPlayer,
        activeItem: MediaItem?,
        remoteMedia: CastRemoteMediaState?,
        castHasMedia: Boolean,
    ) {
        if (activeItem == null) {
            // If local player is idle and Chromecast already has external media, stay on ExoPlayer
            // so DockedChromecastMiniBar owns remote controls without polluting local player state.
            if (remoteMedia?.isActive != true && !castHasMedia) {
                switchSessionToCast(castForwarding)
            }
            return
        }
        if (remoteMedia?.isActive == true || castHasMedia) {
            handleActiveRemoteMediaOnHandoff(cast, castForwarding, activeItem, remoteMedia)
            return
        }
        if (!CastHandoffLogic.shouldHandoffToCast(activeItem)) {
            onCastError(NO_PUBLIC_CAST_URL_MESSAGE)
            return
        }
        val positionMs = exoPlayer.currentPosition.coerceAtLeast(0L)
        val playWhenReady = exoPlayer.playWhenReady
        val speed = exoPlayer.playbackParameters.speed
        lastRequestedSpeed = speed
        switchSessionToCast(castForwarding)
        loadItemOntoCast(
            cast = cast,
            item = activeItem,
            positionMs = positionMs,
            speed = speed,
            playWhenReady = playWhenReady,
        )
    }

    private fun handleActiveRemoteMediaOnHandoff(
        cast: RemoteCastPlayer,
        castForwarding: RocheSessionForwardingPlayer,
        activeItem: MediaItem,
        remoteMedia: CastRemoteMediaState?,
    ) {
        val isConflicting =
            CastHandoffLogic.hasConflictingRemoteMedia(
                localMediaId = activeItem.mediaId,
                localRemoteAudioUrl = CastAudioSourceResolver.resolveMediaItemCastUrl(activeItem),
                remoteMediaId =
                    remoteMedia?.mediaId
                        ?: cast.currentMediaItem?.mediaId?.takeIf { it.isNotBlank() },
                remoteContentId =
                    remoteMedia?.contentId
                        ?: cast.currentMediaItem?.localConfiguration?.uri?.toString(),
                remoteHasActiveMedia = true,
            )
        if (isConflicting) {
            val deviceName =
                castContext?.sessionManager?.currentCastSession?.castDevice?.friendlyName
                    ?: "Chromecast"
            if (remoteMedia != null) {
                onCastConnectConflict(deviceName, remoteMedia)
            } else {
                onCastError("$deviceName is already playing other audio")
            }
        } else {
            // Same episode is already playing on Chromecast: join without restarting from scratch.
            switchSessionToCast(castForwarding)
        }
    }

    private fun switchSessionToCast(castForwarding: RocheSessionForwardingPlayer) {
        onFlushProgressBeforeHandoff()
        exoPlayer.pause()
        exoPlayer.clearMediaItems()
        isCastingActive = true
        mediaSession?.setPlayer(castForwarding)
        onActiveForwardingPlayerChanged(castForwarding)
    }

    private fun loadItemOntoCast(
        cast: RemoteCastPlayer,
        item: MediaItem,
        positionMs: Long,
        speed: Float,
        playWhenReady: Boolean,
    ) {
        val clampedSpeed = clampCastPlaybackSpeed(speed)
        lastKnownCastPositionMs = positionMs
        preTeardownCastPositionMs = positionMs
        lastKnownCastPlayWhenReady = playWhenReady
        cast.playbackParameters = PlaybackParameters(clampedSpeed)
        cast.setMediaItem(item, positionMs)
        cast.playWhenReady = playWhenReady
        cast.prepare()
    }

    internal fun handoffCastToExo() {
        pendingHandoffAfterCastContextInit = false
        cancelPendingStatusSettle()
        val cast = remoteCastPlayer ?: return
        val restorePaused = nextTeardownRestorePaused
        val skipRestore = suppressTeardownRestore
        nextTeardownRestorePaused = false
        suppressTeardownRestore = false
        if (!isCastingActive) return
        onFlushProgressBeforeHandoff()
        val restorePosMs =
            CastHandoffLogic.resolveSafeCastPositionMs(
                isCastMediaLoaded = cast.mediaItemCount > 0,
                playbackState = cast.playbackState,
                livePositionMs = cast.currentPosition,
                preTeardownPositionMs =
                    preTeardownCastPositionMs.takeIf { it > 0L } ?: lastKnownCastPositionMs,
                controllerFallbackPositionMs = controllerPositionProvider(),
            )
        val castWasPlaying =
            if (cast.mediaItemCount > 0 && cast.playbackState != Player.STATE_IDLE) {
                cast.playWhenReady
            } else {
                lastKnownCastPlayWhenReady
            }
        val playWhenReady = if (restorePaused) false else castWasPlaying
        val restoreSpeed = lastRequestedSpeed.takeIf { it > 0f } ?: cast.playbackParameters.speed
        // Security & UX invariant: NEVER fall back to untrusted `cast.currentMediaItem` when
        // `lastRequestedMediaItem` is null — only restore Roche-validated local items.
        val itemToRestore = if (skipRestore) null else lastRequestedMediaItem
        isCastingActive = false
        preTeardownCastPositionMs = 0L
        mediaSession?.setPlayer(exoForwardingPlayer)
        onActiveForwardingPlayerChanged(exoForwardingPlayer)
        if (itemToRestore != null) {
            exoPlayer.playbackParameters = PlaybackParameters(restoreSpeed)
            exoPlayer.setMediaItem(itemToRestore, restorePosMs)
            exoPlayer.playWhenReady = playWhenReady
            exoPlayer.prepare()
        }
    }

    private fun registerCastTeardownObserver() {
        val task = runCatching {
            CastContext.getSharedInstance(appContext, appContext.mainExecutor)
        }
            .getOrNull()
        if (task == null) return
        task.addOnSuccessListener { ctx ->
            if (!isReleased) {
                castContext = ctx
                ctx.sessionManager.addSessionManagerListener(
                    sessionTeardownListener,
                    CastSession::class.java,
                )
                if (
                    pendingHandoffAfterCastContextInit &&
                        remoteCastPlayer?.isCastSessionAvailable == true &&
                        !isCastingActive
                ) {
                    handoffExoToCast()
                }
            }
        }
    }

    private fun buildRemoteCastPlayerOrNull(context: Context): RemoteCastPlayer? = runCatching {
        RemoteCastPlayer.Builder(context.applicationContext)
            .setMediaItemConverter(RocheCastMediaItemConverter())
            .setSeekBackIncrementMs(PodcastPlaybackService.SEEK_BACK_INCREMENT_MS)
            .setSeekForwardIncrementMs(PodcastPlaybackService.SEEK_FORWARD_INCREMENT_MS)
            .build()
    }
        .getOrNull()

    companion object {
        internal const val NO_PUBLIC_CAST_URL_MESSAGE =
            "Cannot cast this episode — no public audio URL available"

        internal fun clampCastPlaybackSpeed(speed: Float): Float =
            speed.coerceIn(
                RemoteCastPlayer.MIN_SPEED_SUPPORTED,
                RemoteCastPlayer.MAX_SPEED_SUPPORTED,
            )
    }
}
