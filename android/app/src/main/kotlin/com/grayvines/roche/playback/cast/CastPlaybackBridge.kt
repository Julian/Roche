package com.grayvines.roche.playback.cast

import android.content.Context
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
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.playback.PodcastPlaybackService
import com.grayvines.roche.playback.RocheSessionForwardingPlayer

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
}

/**
 * Coordinates seamless `ExoPlayer` ↔ `RemoteCastPlayer` handoff inside [PodcastPlaybackService].
 *
 * Captures live Cast position before teardown (`onSessionEnding`), preserves local playback if an
 * episode has no public URL for Cast, and tracks requested playback speed across handoffs without
 * overwriting the user's saved speed when Cast clamps speeds above `2.0x`.
 */
@OptIn(UnstableApi::class)
@Suppress("LongParameterList", "TooManyFunctions")
internal class CastPlaybackBridge(
    context: Context,
    private val exoPlayer: ExoPlayer,
    private val exoForwardingPlayer: RocheSessionForwardingPlayer,
    private val createCastForwardingPlayer: (Player) -> RocheSessionForwardingPlayer,
    private val onActiveForwardingPlayerChanged: (RocheSessionForwardingPlayer) -> Unit,
    private val controllerPositionProvider: () -> Long,
    private val onFlushProgressBeforeHandoff: () -> Unit,
    private val onCastError: (String) -> Unit,
) {
    private val appContext = context.applicationContext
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

    var isCastingActive: Boolean = false
        private set

    private val castPositionTracker =
        object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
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
        val castAvailable = remoteCastPlayer?.isCastSessionAvailable == true
        return if (castAvailable && castForwardingPlayer != null) {
            isCastingActive = true
            castForwardingPlayer
        } else {
            isCastingActive = false
            exoForwardingPlayer
        }
    }

    fun attachMediaSession(session: MediaSession) {
        mediaSession = session
        if (remoteCastPlayer?.isCastSessionAvailable == true && !isCastingActive) {
            handoffExoToCast()
        }
    }

    fun recordRequestedMediaItem(item: MediaItem) {
        lastRequestedMediaItem = item
        preTeardownCastPositionMs = 0L
        lastKnownCastPositionMs = 0L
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
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
        remoteCastPlayer?.let { cast ->
            runCatchingIgnoring {
                cast.stop()
                cast.clearMediaItems()
            }
        }
        lastRequestedMediaItem = null
        lastKnownCastPositionMs = 0L
        preTeardownCastPositionMs = 0L
        lastKnownCastPlayWhenReady = false
    }

    fun release() {
        isReleased = true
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
        if (!isCastingActive) return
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
        val activeItem = exoPlayer.currentMediaItem ?: lastRequestedMediaItem
        if (!CastHandoffLogic.shouldHandoffToCast(activeItem)) {
            // Keep ExoPlayer playing locally instead of pausing/clearing or swapping sessions.
            onCastError(NO_PUBLIC_CAST_URL_MESSAGE)
            return
        }
        val positionMs = exoPlayer.currentPosition.coerceAtLeast(0L)
        val playWhenReady = exoPlayer.playWhenReady
        val speed = exoPlayer.playbackParameters.speed
        lastRequestedSpeed = speed
        onFlushProgressBeforeHandoff()
        exoPlayer.pause()
        exoPlayer.clearMediaItems()
        isCastingActive = true
        mediaSession?.setPlayer(castForwarding)
        onActiveForwardingPlayerChanged(castForwarding)
        if (activeItem != null) {
            loadItemOntoCast(
                cast = cast,
                item = activeItem,
                positionMs = positionMs,
                speed = speed,
                playWhenReady = playWhenReady,
            )
        }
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
        val cast = remoteCastPlayer ?: return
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
        val playWhenReady =
            if (cast.mediaItemCount > 0 && cast.playbackState != Player.STATE_IDLE) {
                cast.playWhenReady
            } else {
                lastKnownCastPlayWhenReady
            }
        val restoreSpeed = lastRequestedSpeed.takeIf { it > 0f } ?: cast.playbackParameters.speed
        val itemToRestore = lastRequestedMediaItem ?: cast.currentMediaItem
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
