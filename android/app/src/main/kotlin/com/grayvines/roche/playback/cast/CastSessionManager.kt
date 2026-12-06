package com.grayvines.roche.playback.cast

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.Cast
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

private const val DEFAULT_CAST_VOLUME = 0.5f
private const val DEFAULT_CAST_DEVICE_NAME = "Chromecast"
private const val CONNECT_TIMEOUT_MS = 15_000L

data class CastRouteInfo(
    val id: String,
    val name: String,
    val description: String? = null,
    val isSelected: Boolean = false,
)

data class ChromecastUiState(
    val availableRoutes: List<CastRouteInfo> = emptyList(),
    val connectedDeviceName: String? = null,
    val isConnecting: Boolean = false,
    val isConnected: Boolean = false,
    val volume: Float = DEFAULT_CAST_VOLUME,
    val isAvailable: Boolean = false,
)

/**
 * Manages Google Cast session lifecycle, reference-counted MediaRouter discovery for the Default
 * Media Receiver (`CC1AD845`), connect timeout recovery, and Cast volume control without
 * `AppCompat` or XML dialogs.
 *
 * Gracefully degrades to `isAvailable = false` on devices without Google Play Services.
 */
@Suppress("TooManyFunctions")
class CastSessionManager(context: Context) : AutoCloseable {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val _state = MutableStateFlow(ChromecastUiState())
    val state: StateFlow<ChromecastUiState> = _state.asStateFlow()

    private var castContext: CastContext? = null
    private var mediaRouter: MediaRouter? = null
    private var activeSession: CastSession? = null
    private var discoveryRefCount: Int = 0
    private var isRouterCallbackRegistered: Boolean = false
    private var isClosed: Boolean = false

    private val connectTimeoutRunnable = Runnable {
        if (_state.value.isConnecting && !_state.value.isConnected) {
            _state.update { it.copy(isConnecting = false, connectedDeviceName = null) }
        }
    }

    private val routeSelector: MediaRouteSelector =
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
                attachSessionOnMain(session)
            }

            override fun onSessionStartFailed(session: CastSession, error: Int) {
                detachSessionOnMain(session)
            }

            override fun onSessionEnding(session: CastSession) = Unit

            override fun onSessionEnded(session: CastSession, error: Int) {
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
                attachSessionOnMain(session)
            }

            override fun onSessionResumeFailed(session: CastSession, error: Int) {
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
                syncRouterDiscoveryOnMain()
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

    fun selectRoute(routeId: String) {
        postOnMain(mainHandler) {
            if (castContext == null || !_state.value.isAvailable) {
                _state.update { it.copy(isConnecting = false, connectedDeviceName = null) }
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

    fun disconnect() {
        postOnMain(mainHandler) {
            cancelConnectTimeoutOnMain()
            runCatching { castContext?.sessionManager?.endCurrentSession(true) }
            val router = mediaRouter
            if (router != null && !router.selectedRoute.isDefault) {
                runCatching { router.unselect(MediaRouter.UNSELECT_REASON_DISCONNECTED) }
            }
            detachSessionOnMain(activeSession)
        }
    }

    fun setVolume(volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        postOnMain(mainHandler) {
            val session = activeSession
            if (session != null) {
                runCatching {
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
                discoveryRefCount = 0
                if (isRouterCallbackRegistered) {
                    isRouterCallbackRegistered = false
                    runCatching { mediaRouter?.removeCallback(mediaRouterCallback) }
                }
                activeSession?.let { runCatching { it.removeCastListener(castVolumeListener) } }
                activeSession = null
                runCatching {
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

    private fun syncRouterDiscoveryOnMain() {
        val shouldScan = !isClosed && discoveryRefCount > 0 && _state.value.isAvailable
        if (shouldScan) {
            val router = ensureMediaRouterOnMain()
            if (router != null) {
                if (!isRouterCallbackRegistered) {
                    isRouterCallbackRegistered = true
                    router.addCallback(
                        routeSelector,
                        mediaRouterCallback,
                        MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN,
                    )
                }
                refreshRoutesOnMain(router)
            }
        } else if (isRouterCallbackRegistered) {
            isRouterCallbackRegistered = false
            runCatching { mediaRouter?.removeCallback(mediaRouterCallback) }
        }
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
                    attachSessionOnMain(existing)
                }
                syncRouterDiscoveryOnMain()
            }
        }
        task.addOnFailureListener {
            cancelConnectTimeoutOnMain()
            _state.update { it.copy(isAvailable = false, isConnecting = false) }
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
            activeSession?.let { runCatching { it.removeCastListener(castVolumeListener) } }
            activeSession = session
            runCatching { session.addCastListener(castVolumeListener) }
        }
        val vol = runCatching { session.volume.toFloat().coerceIn(0f, 1f) }.getOrNull()
        _state.update { current ->
            current.copy(
                isAvailable = true,
                isConnecting = false,
                isConnected = true,
                connectedDeviceName = session.castDevice?.friendlyName ?: DEFAULT_CAST_DEVICE_NAME,
                volume = vol ?: current.volume,
            )
        }
        mediaRouter?.let(::refreshRoutesOnMain)
    }

    internal fun detachSessionOnMain(session: CastSession?) {
        cancelConnectTimeoutOnMain()
        if (session == null || activeSession === session) {
            activeSession?.let { runCatching { it.removeCastListener(castVolumeListener) } }
            activeSession = null
        }
        _state.update {
            it.copy(
                isConnecting = false,
                isConnected = false,
                connectedDeviceName = null,
            )
        }
        mediaRouter?.let(::refreshRoutesOnMain)
    }

    internal fun refreshRoutesOnMain(router: MediaRouter) {
        val routes = buildCastRouteInfoList(router, routeSelector)
        _state.update { it.copy(availableRoutes = routes) }
    }
}

internal fun postOnMain(handler: Handler, block: () -> Unit) {
    if (Looper.myLooper() == Looper.getMainLooper()) {
        block()
    } else {
        handler.post(block)
    }
}

internal fun buildCastRouteInfoList(
    router: MediaRouter,
    selector: MediaRouteSelector,
): List<CastRouteInfo> =
    router.routes
        .filter { route -> !route.isDefault && route.matchesSelector(selector) }
        .map { route ->
            CastRouteInfo(
                id = route.id,
                name = route.name.ifBlank { DEFAULT_CAST_DEVICE_NAME },
                description = route.description?.takeIf { it.isNotBlank() },
                isSelected = route.isSelected,
            )
        }
        .sortedBy { it.name.lowercase() }
