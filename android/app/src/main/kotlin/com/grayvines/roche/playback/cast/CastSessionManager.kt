package com.grayvines.roche.playback.cast

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.Cast
import com.google.android.gms.cast.CastDevice
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaMetadata as CastMediaMetadata
import com.google.android.gms.cast.MediaSeekOptions
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.core.sanitizePublicHttpUrl
import com.grayvines.roche.playback.formatPlaybackClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

private const val DEFAULT_CAST_VOLUME = 0.5f
private const val DEFAULT_CAST_DEVICE_NAME = "Chromecast"
private const val DEFAULT_REMOTE_MEDIA_TITLE = "Playing on Chromecast"
private const val CONNECT_TIMEOUT_MS = 15_000L
private const val DISCOVERY_TIMEOUT_MS = 10_000L
private const val DISCONNECT_AWAIT_TIMEOUT_MS = 1_500L
private const val REMOTE_MEDIA_PROGRESS_INTERVAL_MS = 1_000L

enum class CastDiscoveryStatus {
    IDLE,
    NEEDS_LOCAL_NETWORK_PERMISSION,
    SCANNING,
    NO_DEVICES_FOUND,
}

data class CastRouteInfo(
    val id: String,
    val name: String,
    val description: String? = null,
    val isSelected: Boolean = false,
    val activeAppStatus: String? = null,
) {
    val isBusy: Boolean
        get() = !activeAppStatus.isNullOrBlank()

    val isDefaultMediaReceiver: Boolean
        get() = isDefaultMediaReceiverStatus(activeAppStatus)
}

data class CastRemoteMediaState(
    val contentId: String? = null,
    val mediaId: String? = null,
    val title: String = "",
    val subtitle: String = "",
    val artworkUrl: String? = null,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
) {
    val isActive: Boolean
        get() = !contentId.isNullOrBlank() || title.isNotBlank()

    val progressFraction: Float
        get() =
            if (durationMs <= 0L) {
                0f
            } else {
                (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
            }

    val formattedElapsed: String
        get() = formatPlaybackClock(positionMs.coerceAtLeast(0L))

    val formattedDuration: String
        get() = formatPlaybackClock(durationMs.coerceAtLeast(0L))

    val formattedClockSummary: String?
        get() =
            when {
                durationMs > 0L -> "$formattedElapsed / $formattedDuration"
                positionMs > 0L -> formattedElapsed
                else -> null
            }
}

data class ChromecastUiState(
    val availableRoutes: List<CastRouteInfo> = emptyList(),
    val connectedDeviceName: String? = null,
    val isConnecting: Boolean = false,
    val isConnected: Boolean = false,
    val volume: Float = DEFAULT_CAST_VOLUME,
    val isAvailable: Boolean = false,
    val discoveryStatus: CastDiscoveryStatus = CastDiscoveryStatus.IDLE,
    val remoteMedia: CastRemoteMediaState? = null,
) {
    val hasActiveRemoteMedia: Boolean
        get() = isConnected && remoteMedia?.isActive == true
}

/**
 * Manages Google Cast session lifecycle, reference-counted MediaRouter discovery for the Default
 * Media Receiver (`CC1AD845`), `ACCESS_LOCAL_NETWORK` gating, scan/connect timeout recovery, and
 * Cast volume control without `AppCompat` or XML dialogs.
 *
 * Gracefully degrades to `isAvailable = false` on devices without Google Play Services.
 */
class CastSessionManager(context: Context) : AutoCloseable {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val _state = MutableStateFlow(ChromecastUiState())
    val state: StateFlow<ChromecastUiState> = _state.asStateFlow()
    private val gmsSessionActive = MutableStateFlow(false)

    private var castContext: CastContext? = null
    private var mediaRouter: MediaRouter? = null
    private var activeSession: CastSession? = null
    private var observedRemoteClient: RemoteMediaClient? = null
    private var discoveryRefCount: Int = 0
    private var isRouterCallbackRegistered: Boolean = false
    private var isDiscoveryTimeoutScheduled: Boolean = false
    private var hasDiscoveryTimedOut: Boolean = false
    private var isClosed: Boolean = false

    private val mdnsStatusMonitor =
        CastMdnsStatusMonitor(
            context = appContext,
            callbackExecutor = { runnable -> postOnMain(mainHandler, runnable::run) },
            onStatusesChanged = {
                postOnMain(mainHandler) { mediaRouter?.let(::refreshRoutesOnMain) }
            },
        )

    private val remoteMediaCallback =
        object : RemoteMediaClient.Callback() {
            override fun onStatusUpdated() {
                refreshRemoteMediaOnMain(observedRemoteClient)
            }

            override fun onMetadataUpdated() {
                refreshRemoteMediaOnMain(observedRemoteClient)
            }

            override fun onQueueStatusUpdated() {
                refreshRemoteMediaOnMain(observedRemoteClient)
            }
        }

    private val remoteMediaProgressListener =
        RemoteMediaClient.ProgressListener { progressMs, durationMs ->
            val current = _state.value.remoteMedia
            if (current != null) {
                val safePos = progressMs.coerceAtLeast(0L)
                val safeDur = if (durationMs > 0L) durationMs else current.durationMs
                if (safePos != current.positionMs || safeDur != current.durationMs) {
                    _state.update { state ->
                        val live = state.remoteMedia
                        if (live == null) {
                            state
                        } else {
                            state.copy(
                                remoteMedia = live.copy(positionMs = safePos, durationMs = safeDur)
                            )
                        }
                    }
                }
            }
        }

    private val connectTimeoutRunnable = Runnable {
        if (_state.value.isConnecting && !_state.value.isConnected) {
            _state.update { it.copy(isConnecting = false, connectedDeviceName = null) }
            mediaRouter?.let(::refreshRoutesOnMain)
        }
    }

    private val discoveryTimeoutRunnable = Runnable {
        isDiscoveryTimeoutScheduled = false
        if (!isClosed && discoveryRefCount > 0) {
            hasDiscoveryTimedOut = true
            _state.update { current ->
                current.copy(
                    discoveryStatus =
                        resolveNextDiscoveryStatus(
                            isAvailable = current.isAvailable,
                            isScanningRequested = true,
                            hasLocalNetworkPermission = hasLocalNetworkPermission(appContext),
                            hasRoutes = current.availableRoutes.isNotEmpty(),
                            isConnectedOrConnecting = current.isConnected || current.isConnecting,
                            hasTimedOut = true,
                        )
                )
            }
        }
    }

    private val defaultRouteSelector: MediaRouteSelector =
        MediaRouteSelector.Builder()
            .addControlCategory(
                CastMediaControlIntent.categoryForCast(
                    CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID
                )
            )
            .build()

    private val castVolumeListener =
        object : Cast.Listener() {
            override fun onVolumeChanged() {
                val session = activeSession ?: return
                val vol =
                    runCatching { session.volume.toFloat().coerceIn(0f, 1f) }.getOrNull() ?: return
                _state.update { it.copy(volume = vol) }
            }
        }

    private val mediaRouterCallback =
        object : MediaRouter.Callback() {
            override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) {
                refreshRoutesOnMain(router)
            }

            override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) {
                refreshRoutesOnMain(router)
            }

            override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) {
                refreshRoutesOnMain(router)
            }

            override fun onRouteSelected(
                router: MediaRouter,
                selectedRoute: MediaRouter.RouteInfo,
                reason: Int,
            ) {
                refreshRoutesOnMain(router)
            }

            override fun onRouteUnselected(
                router: MediaRouter,
                unselectedRoute: MediaRouter.RouteInfo,
                reason: Int,
            ) {
                refreshRoutesOnMain(router)
            }
        }

    private val sessionManagerListener =
        object : SessionManagerListener<CastSession> {
            override fun onSessionStarting(session: CastSession) {
                scheduleConnectTimeoutOnMain()
                _state.update {
                    it.copy(
                        isConnecting = true,
                        connectedDeviceName = session.castDevice?.friendlyName,
                    )
                }
            }

            override fun onSessionStarted(session: CastSession, sessionId: String) {
                gmsSessionActive.value = true
                attachSessionOnMain(session)
            }

            override fun onSessionStartFailed(session: CastSession, error: Int) {
                gmsSessionActive.value = false
                detachSessionOnMain(session)
            }

            override fun onSessionEnding(session: CastSession) = Unit

            override fun onSessionEnded(session: CastSession, error: Int) {
                gmsSessionActive.value = false
                detachSessionOnMain(session)
            }

            override fun onSessionResuming(session: CastSession, sessionId: String) {
                scheduleConnectTimeoutOnMain()
                _state.update {
                    it.copy(
                        isConnecting = true,
                        connectedDeviceName = session.castDevice?.friendlyName,
                    )
                }
            }

            override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {
                gmsSessionActive.value = true
                attachSessionOnMain(session)
            }

            override fun onSessionResumeFailed(session: CastSession, error: Int) {
                gmsSessionActive.value = false
                detachSessionOnMain(session)
            }

            override fun onSessionSuspended(session: CastSession, reason: Int) {
                _state.update { it.copy(isConnecting = true, isConnected = false) }
            }
        }

    init {
        postOnMain(mainHandler, ::initializeCastOnMain)
    }

    fun startDiscovery() {
        postOnMain(mainHandler) {
            if (!isClosed) {
                discoveryRefCount++
                syncRouterDiscoveryOnMain(forceRescan = discoveryRefCount == 1)
            }
        }
    }

    fun stopDiscovery() {
        postOnMain(mainHandler) {
            if (discoveryRefCount > 0) {
                discoveryRefCount--
                syncRouterDiscoveryOnMain()
            }
        }
    }

    fun restartDiscovery() {
        postOnMain(mainHandler) {
            if (!isClosed) {
                syncRouterDiscoveryOnMain(forceRescan = true)
            }
        }
    }

    fun selectRoute(routeId: String) {
        postOnMain(mainHandler) {
            if (castContext == null || !_state.value.isAvailable) {
                _state.update { it.copy(isConnecting = false, connectedDeviceName = null) }
            } else if (!hasLocalNetworkPermission(appContext)) {
                _state.update {
                    it.copy(
                        isConnecting = false,
                        connectedDeviceName = null,
                        discoveryStatus = CastDiscoveryStatus.NEEDS_LOCAL_NETWORK_PERMISSION,
                    )
                }
            } else {
                val router = ensureMediaRouterOnMain()
                val route = router?.routes?.firstOrNull { it.id == routeId }
                if (router != null && route != null) {
                    scheduleConnectTimeoutOnMain()
                    _state.update { it.copy(isConnecting = true, connectedDeviceName = route.name) }
                    runCatching { router.selectRoute(route) }
                        .onFailure {
                            cancelConnectTimeoutOnMain()
                            _state.update { state ->
                                state.copy(isConnecting = false, connectedDeviceName = null)
                            }
                        }
                }
            }
        }
    }

    fun disconnect(stopCasting: Boolean = true) {
        postOnMain(mainHandler) {
            cancelConnectTimeoutOnMain()
            val mgr = castContext?.sessionManager
            val hasLiveSession = runCatching { mgr?.currentCastSession != null }.getOrDefault(false)
            if (!hasLiveSession) {
                gmsSessionActive.value = false
            }
            runCatchingIgnoring { mgr?.endCurrentSession(stopCasting) }
            if (stopCasting) {
                val router = mediaRouter
                if (router != null && !router.selectedRoute.isDefault) {
                    runCatchingIgnoring {
                        router.unselect(MediaRouter.UNSELECT_REASON_DISCONNECTED)
                    }
                }
            }
            detachSessionOnMain(activeSession)
        }
    }

    suspend fun disconnectAndAwait(stopCasting: Boolean = true) {
        disconnect(stopCasting = stopCasting)
        withTimeoutOrNull(DISCONNECT_AWAIT_TIMEOUT_MS) {
            gmsSessionActive.first { !it }
        }
    }

    fun toggleRemotePlayPause() {
        withRemoteMediaClient { client -> runCatchingIgnoring { client.togglePlayback() } }
    }

    fun seekRemoteBy(deltaMs: Long) {
        withRemoteMediaClient { client ->
            val currentPos = client.approximateStreamPosition.coerceAtLeast(0L)
            val duration = client.streamDuration.takeIf { it > 0L } ?: Long.MAX_VALUE
            val target = (currentPos + deltaMs).coerceIn(0L, duration)
            seekRemoteClientOnMain(client, target)
        }
    }

    fun seekRemoteTo(positionMs: Long) {
        withRemoteMediaClient { client ->
            val duration = client.streamDuration.takeIf { it > 0L } ?: Long.MAX_VALUE
            seekRemoteClientOnMain(client, positionMs.coerceIn(0L, duration))
        }
    }

    fun stopRemoteMedia() {
        withRemoteMediaClient { client -> runCatchingIgnoring { client.stop() } }
    }

    private fun withRemoteMediaClient(block: (RemoteMediaClient) -> Unit) {
        postOnMain(mainHandler) {
            val client = observedRemoteClient ?: activeSession?.remoteMediaClient
            if (client != null) {
                block(client)
            }
        }
    }

    private fun seekRemoteClientOnMain(client: RemoteMediaClient, targetMs: Long) {
        runCatchingIgnoring {
            val options = MediaSeekOptions.Builder().setPosition(targetMs).build()
            client.seek(options)
        }
    }

    fun setVolume(volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        postOnMain(mainHandler) {
            val session = activeSession
            if (session != null) {
                runCatchingIgnoring {
                    session.volume = clamped.toDouble()
                    _state.update { it.copy(volume = clamped) }
                }
            }
        }
    }

    override fun close() {
        postOnMain(mainHandler) {
            if (!isClosed) {
                isClosed = true
                cancelConnectTimeoutOnMain()
                cancelDiscoveryTimeoutOnMain()
                hasDiscoveryTimedOut = false
                discoveryRefCount = 0
                mdnsStatusMonitor.stop()
                unregisterRouterCallbackOnMain()
                detachRemoteMediaObserverOnMain()
                activeSession?.let {
                    runCatchingIgnoring { it.removeCastListener(castVolumeListener) }
                }
                activeSession = null
                runCatchingIgnoring {
                    castContext
                        ?.sessionManager
                        ?.removeSessionManagerListener(
                            sessionManagerListener,
                            CastSession::class.java,
                        )
                }
                castContext = null
                mediaRouter = null
            }
        }
    }

    internal fun scheduleConnectTimeoutOnMain() {
        mainHandler.removeCallbacks(connectTimeoutRunnable)
        mainHandler.postDelayed(connectTimeoutRunnable, CONNECT_TIMEOUT_MS)
    }

    internal fun cancelConnectTimeoutOnMain() {
        mainHandler.removeCallbacks(connectTimeoutRunnable)
    }

    private fun scheduleDiscoveryTimeoutOnMain() {
        mainHandler.removeCallbacks(discoveryTimeoutRunnable)
        isDiscoveryTimeoutScheduled = true
        mainHandler.postDelayed(discoveryTimeoutRunnable, DISCOVERY_TIMEOUT_MS)
    }

    private fun cancelDiscoveryTimeoutOnMain() {
        isDiscoveryTimeoutScheduled = false
        mainHandler.removeCallbacks(discoveryTimeoutRunnable)
    }

    private fun unregisterRouterCallbackOnMain() {
        if (isRouterCallbackRegistered) {
            isRouterCallbackRegistered = false
            runCatchingIgnoring { mediaRouter?.removeCallback(mediaRouterCallback) }
        }
    }

    private fun activeRouteSelector(): MediaRouteSelector =
        runCatching { castContext?.mergedSelector }.getOrNull()?.takeUnless { it.isEmpty }
            ?: defaultRouteSelector

    private fun syncRouterDiscoveryOnMain(forceRescan: Boolean = false) {
        val shouldScan = !isClosed && discoveryRefCount > 0 && _state.value.isAvailable
        if (!shouldScan) {
            cancelDiscoveryTimeoutOnMain()
            hasDiscoveryTimedOut = false
            mdnsStatusMonitor.stop()
            unregisterRouterCallbackOnMain()
            _state.update { it.copy(discoveryStatus = CastDiscoveryStatus.IDLE) }
            return
        }
        if (!hasLocalNetworkPermission(appContext)) {
            cancelDiscoveryTimeoutOnMain()
            hasDiscoveryTimedOut = false
            mdnsStatusMonitor.stop()
            unregisterRouterCallbackOnMain()
            _state.update {
                it.copy(
                    availableRoutes = emptyList(),
                    discoveryStatus = CastDiscoveryStatus.NEEDS_LOCAL_NETWORK_PERMISSION,
                )
            }
            return
        }
        val router = ensureMediaRouterOnMain()
        if (router == null) {
            cancelDiscoveryTimeoutOnMain()
            mdnsStatusMonitor.stop()
            _state.update { it.copy(discoveryStatus = CastDiscoveryStatus.NO_DEVICES_FOUND) }
            return
        }
        if (forceRescan) {
            hasDiscoveryTimedOut = false
            cancelDiscoveryTimeoutOnMain()
            mdnsStatusMonitor.stop()
            unregisterRouterCallbackOnMain()
        }
        mdnsStatusMonitor.start()
        if (!isRouterCallbackRegistered) {
            isRouterCallbackRegistered = true
            hasDiscoveryTimedOut = false
            router.addCallback(
                activeRouteSelector(),
                mediaRouterCallback,
                MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN,
            )
        }
        refreshRoutesOnMain(router)
    }

    private fun initializeCastOnMain() {
        if (isClosed) return
        val task = runCatching {
            CastContext.getSharedInstance(appContext, appContext.mainExecutor)
        }
            .getOrNull()
        if (task == null) return
        task.addOnSuccessListener { context ->
            if (!isClosed) {
                castContext = context
                ensureMediaRouterOnMain()
                context.sessionManager.addSessionManagerListener(
                    sessionManagerListener,
                    CastSession::class.java,
                )
                _state.update { it.copy(isAvailable = true) }
                val existing = context.sessionManager.currentCastSession
                if (existing != null && existing.isConnected) {
                    gmsSessionActive.value = true
                    attachSessionOnMain(existing)
                }
                syncRouterDiscoveryOnMain()
            }
        }
        task.addOnFailureListener {
            cancelConnectTimeoutOnMain()
            cancelDiscoveryTimeoutOnMain()
            _state.update {
                it.copy(
                    isAvailable = false,
                    isConnecting = false,
                    discoveryStatus = CastDiscoveryStatus.IDLE,
                )
            }
        }
    }

    private fun ensureMediaRouterOnMain(): MediaRouter? =
        mediaRouter
            ?: runCatching { MediaRouter.getInstance(appContext) }
                .getOrNull()
                ?.also { mediaRouter = it }

    internal fun attachSessionOnMain(session: CastSession) {
        cancelConnectTimeoutOnMain()
        if (activeSession !== session) {
            activeSession?.let {
                runCatchingIgnoring { it.removeCastListener(castVolumeListener) }
            }
            activeSession = session
            runCatchingIgnoring { session.addCastListener(castVolumeListener) }
        }
        val vol = runCatching { session.volume.toFloat().coerceIn(0f, 1f) }.getOrNull()
        attachRemoteMediaObserverOnMain(session.remoteMediaClient)
        val initialMedia = readRemoteMediaState(session.remoteMediaClient)
        _state.update { current ->
            current.copy(
                isAvailable = true,
                isConnecting = false,
                isConnected = true,
                connectedDeviceName = session.castDevice?.friendlyName ?: DEFAULT_CAST_DEVICE_NAME,
                volume = vol ?: current.volume,
                discoveryStatus = CastDiscoveryStatus.IDLE,
                remoteMedia = initialMedia,
            )
        }
        mediaRouter?.let(::refreshRoutesOnMain)
    }

    internal fun detachSessionOnMain(session: CastSession?) {
        cancelConnectTimeoutOnMain()
        if (session == null || activeSession === session) {
            detachRemoteMediaObserverOnMain()
            activeSession?.let {
                runCatchingIgnoring { it.removeCastListener(castVolumeListener) }
            }
            activeSession = null
        }
        hasDiscoveryTimedOut = false
        _state.update {
            it.copy(
                isConnecting = false,
                isConnected = false,
                connectedDeviceName = null,
                remoteMedia = null,
            )
        }
        mediaRouter?.let(::refreshRoutesOnMain)
    }

    private fun attachRemoteMediaObserverOnMain(client: RemoteMediaClient?) {
        if (observedRemoteClient === client) return
        detachRemoteMediaObserverOnMain()
        if (client == null) return
        observedRemoteClient = client
        runCatchingIgnoring {
            client.registerCallback(remoteMediaCallback)
            client.addProgressListener(
                remoteMediaProgressListener,
                REMOTE_MEDIA_PROGRESS_INTERVAL_MS,
            )
            client.requestStatus()
        }
    }

    private fun detachRemoteMediaObserverOnMain() {
        val prev = observedRemoteClient ?: return
        observedRemoteClient = null
        runCatchingIgnoring {
            prev.unregisterCallback(remoteMediaCallback)
            prev.removeProgressListener(remoteMediaProgressListener)
        }
    }

    internal fun refreshRemoteMediaOnMain(client: RemoteMediaClient?) {
        if (client == null || activeSession == null) return
        val next = readRemoteMediaState(client)
        _state.update { it.copy(remoteMedia = next) }
    }

    internal fun refreshRoutesOnMain(router: MediaRouter) {
        val routes =
            buildCastRouteInfoList(
                router = router,
                selector = activeRouteSelector(),
                mdnsStatusForDeviceId = mdnsStatusMonitor::statusForDeviceId,
            )
        if (routes.isNotEmpty()) {
            hasDiscoveryTimedOut = false
            cancelDiscoveryTimeoutOnMain()
        }
        val current = _state.value
        val nextStatus =
            resolveNextDiscoveryStatus(
                isAvailable = current.isAvailable,
                isScanningRequested = !isClosed && discoveryRefCount > 0,
                hasLocalNetworkPermission = hasLocalNetworkPermission(appContext),
                hasRoutes = routes.isNotEmpty(),
                isConnectedOrConnecting = current.isConnected || current.isConnecting,
                hasTimedOut = hasDiscoveryTimedOut,
            )
        _state.update { it.copy(availableRoutes = routes, discoveryStatus = nextStatus) }
        if (nextStatus == CastDiscoveryStatus.SCANNING) {
            if (!isDiscoveryTimeoutScheduled) {
                scheduleDiscoveryTimeoutOnMain()
            }
        } else {
            cancelDiscoveryTimeoutOnMain()
        }
    }
}

internal fun hasLocalNetworkPermission(context: Context): Boolean =
    context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) ==
        PackageManager.PERMISSION_GRANTED

internal fun resolveNextDiscoveryStatus(
    isAvailable: Boolean,
    isScanningRequested: Boolean,
    hasLocalNetworkPermission: Boolean,
    hasRoutes: Boolean,
    isConnectedOrConnecting: Boolean,
    hasTimedOut: Boolean,
): CastDiscoveryStatus =
    when {
        !isAvailable || !isScanningRequested -> CastDiscoveryStatus.IDLE
        !hasLocalNetworkPermission -> CastDiscoveryStatus.NEEDS_LOCAL_NETWORK_PERMISSION
        hasRoutes || isConnectedOrConnecting -> CastDiscoveryStatus.IDLE
        hasTimedOut -> CastDiscoveryStatus.NO_DEVICES_FOUND
        else -> CastDiscoveryStatus.SCANNING
    }

internal fun postOnMain(handler: Handler, block: () -> Unit) {
    if (Looper.myLooper() == Looper.getMainLooper()) {
        block()
    } else {
        handler.post(block)
    }
}

internal fun readRemoteMediaState(client: RemoteMediaClient?): CastRemoteMediaState? {
    if (client == null) return null
    val status = runCatching { client.mediaStatus }.getOrNull() ?: return null
    val playerState = status.playerState
    val isIdle =
        playerState == MediaStatus.PLAYER_STATE_IDLE ||
            playerState == MediaStatus.PLAYER_STATE_UNKNOWN
    if (isIdle) return null
    val mediaInfo = status.mediaInfo ?: runCatching { client.mediaInfo }.getOrNull() ?: return null
    val metadata = mediaInfo.metadata
    val customPayload = resolveCastCustomPayload(status, mediaInfo)
    val title = metadata.nonBlankString(CastMediaMetadata.KEY_TITLE) ?: DEFAULT_REMOTE_MEDIA_TITLE
    val rawArtwork =
        metadata?.images?.firstOrNull()?.url?.toString() ?: customPayload.publicArtworkUrl
    val contentId = mediaInfo.contentId.takeIf { it.isNotBlank() } ?: customPayload.remoteAudioUrl
    val durationMs = mediaInfo.streamDuration.takeIf { it > 0L } ?: 0L
    val positionMs = runCatching {
        client.approximateStreamPosition
    }
        .getOrDefault(0L)
        .coerceAtLeast(0L)
    return CastRemoteMediaState(
        contentId = contentId,
        mediaId = customPayload.mediaId,
        title = title,
        subtitle = resolveRemoteMediaSubtitle(metadata),
        artworkUrl = sanitizePublicHttpUrl(rawArtwork),
        isPlaying =
            playerState == MediaStatus.PLAYER_STATE_PLAYING ||
                playerState == MediaStatus.PLAYER_STATE_BUFFERING,
        isBuffering = playerState == MediaStatus.PLAYER_STATE_BUFFERING,
        positionMs = positionMs,
        durationMs = durationMs,
    )
}

private fun resolveCastCustomPayload(
    status: MediaStatus,
    mediaInfo: MediaInfo,
): RocheCastCustomPayload {
    val queueItem = runCatching { status.getQueueItemById(status.currentItemId) }.getOrNull()
    val queuePayload = parseCastCustomData(queueItem?.customData)
    val hasQueuePayload = queuePayload.mediaId != null || queuePayload.publicArtworkUrl != null
    return if (hasQueuePayload) queuePayload else parseCastCustomData(mediaInfo.customData)
}

private fun resolveRemoteMediaSubtitle(metadata: CastMediaMetadata?): String =
    metadata.nonBlankString(CastMediaMetadata.KEY_ARTIST)
        ?: metadata.nonBlankString(CastMediaMetadata.KEY_SUBTITLE)
        ?: metadata.nonBlankString(CastMediaMetadata.KEY_ALBUM_TITLE)
        ?: ""

private fun CastMediaMetadata?.nonBlankString(key: String): String? =
    this?.getString(key)?.trim()?.takeIf { it.isNotEmpty() }

internal fun buildCastRouteInfoList(
    router: MediaRouter,
    selector: MediaRouteSelector,
    mdnsStatusForDeviceId: (String?) -> String? = { null },
): List<CastRouteInfo> =
    router.routes
        .filter { route -> !route.isDefault && route.isEnabled && route.matchesSelector(selector) }
        .map { route ->
            val deviceId = runCatching {
                CastDevice.getFromBundle(route.extras)?.deviceId
            }
                .getOrNull()
            val description = route.description?.takeIf { it.isNotBlank() }
            val activeAppStatus =
                resolveBusyAppStatus(
                    mdnsReceiverStatus = mdnsStatusForDeviceId(deviceId),
                    routeDescription = description,
                )
            CastRouteInfo(
                id = route.id,
                name = route.name.ifBlank { DEFAULT_CAST_DEVICE_NAME },
                description = description,
                isSelected = route.isSelected,
                activeAppStatus = activeAppStatus,
            )
        }
        .sortedBy { it.name.lowercase() }
