package com.grayvines.roche.playback.cast

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.grayvines.roche.core.runCatchingIgnoring
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

private const val CAST_MDNS_SERVICE_TYPE = "_googlecast._tcp."
private const val CASTING_PREFIX = "casting "
private const val MAX_MDNS_STATUS_LEN = 80

private val IDLE_CAST_STATUS_VALUES: Set<String> =
    setOf(
        "backdrop",
        "ambient mode",
        "home screen",
        "ready to cast",
        "idle",
        "standby",
    )

private val GENERIC_ROUTE_DESCRIPTIONS: Set<String> =
    IDLE_CAST_STATUS_VALUES +
        setOf(
            "google cast",
            "chromecast",
            "chromecast audio",
            "chromecast ultra",
            "chromecast with google tv",
            "google nest",
            "nest audio",
            "nest mini",
            "nest hub",
            "google home",
            "google home mini",
            "google tv",
            "android tv",
            "smart tv",
            "tv",
            "speaker",
            "speaker group",
            "home group",
            "cast audio",
            "google cast audio",
        )

internal fun normalizeCastDeviceId(raw: String?): String? {
    val cleaned = raw?.trim()?.replace("-", "")?.lowercase(Locale.US)
    return cleaned?.takeIf { it.isNotEmpty() }
}

internal fun sanitizeMdnsStatusLabel(raw: String): String {
    val out = StringBuilder(minOf(raw.length, MAX_MDNS_STATUS_LEN))
    var prevWasSpace = true
    for (ch in raw) {
        if (ch.isISOControl() || ch.category == CharCategory.FORMAT) {
            continue
        }
        val mapped = if (ch.isWhitespace()) ' ' else ch
        if (mapped == ' ') {
            if (!prevWasSpace && out.length < MAX_MDNS_STATUS_LEN) {
                out.append(' ')
                prevWasSpace = true
            }
        } else if (out.length < MAX_MDNS_STATUS_LEN) {
            out.append(mapped)
            prevWasSpace = false
        }
    }
    return out.toString().trim()
}

internal fun isIdleCastStatus(raw: String?): Boolean {
    val trimmed = raw?.let(::sanitizeMdnsStatusLabel)?.lowercase(Locale.US) ?: return true
    return trimmed.isEmpty() || trimmed in IDLE_CAST_STATUS_VALUES
}

internal fun isGenericCastRouteDescription(raw: String?): Boolean {
    val trimmed = raw?.let(::sanitizeMdnsStatusLabel)?.lowercase(Locale.US) ?: return true
    return trimmed.isEmpty() || trimmed in GENERIC_ROUTE_DESCRIPTIONS
}

internal fun isDefaultMediaReceiverStatus(status: String?): Boolean =
    status?.trim()?.equals("Default Media Receiver", ignoreCase = true) == true

internal fun cleanBusyAppStatusLabel(raw: String): String {
    val cleaned = sanitizeMdnsStatusLabel(raw)
    return if (cleaned.lowercase(Locale.US).startsWith(CASTING_PREFIX)) {
        cleaned.substring(CASTING_PREFIX.length).trim().ifEmpty { cleaned }
    } else {
        cleaned
    }
}

/**
 * Resolves the active app running on a Chromecast before connecting, preferring authoritative
 * `_googlecast._tcp` mDNS TXT `rs` (Receiver Status) and falling back conservatively to
 * `MediaRouter.RouteInfo.description` while filtering out generic idle/device-type labels.
 */
internal fun resolveBusyAppStatus(
    mdnsReceiverStatus: String?,
    routeDescription: String?,
): String? {
    if (mdnsReceiverStatus != null) {
        val cleanedMdns = sanitizeMdnsStatusLabel(mdnsReceiverStatus)
        return if (cleanedMdns.isEmpty() || isIdleCastStatus(cleanedMdns)) {
            null
        } else {
            cleanBusyAppStatusLabel(cleanedMdns)
        }
    }
    val cleanedDesc = routeDescription?.let(::sanitizeMdnsStatusLabel) ?: return null
    if (cleanedDesc.isEmpty() || isGenericCastRouteDescription(cleanedDesc)) return null
    return cleanBusyAppStatusLabel(cleanedDesc)
}

/**
 * Passively listens to `_googlecast._tcp` mDNS TXT records (`id`, `rs`) via Android's built-in
 * [NsdManager] while Cast discovery is open so Roche can warn when a Chromecast is already running
 * another app (YouTube, Spotify, Netflix, etc.) before calling `MediaRouter.selectRoute`.
 *
 * Uses a fresh [NsdManager.DiscoveryListener] per session with a monotonic session token and the
 * API 33+ executor-backed `discoverServices` overload so rapid `stop()`/`start()` rescans never
 * collide on listener reuse and all callbacks run on [callbackExecutor].
 */
internal class CastMdnsStatusMonitor(
    context: Context,
    private val callbackExecutor: Executor,
    private val onStatusesChanged: () -> Unit,
) {
    private val nsdManager: NsdManager? = runCatching {
        context.applicationContext.getSystemService(NsdManager::class.java)
    }
        .getOrNull()
    private val lifecycleLock = Any()
    private val statusByDeviceId = ConcurrentHashMap<String, String>()
    private val serviceIdByName = ConcurrentHashMap<String, String>()
    private val activeInfoCallbacks = ConcurrentHashMap<String, NsdManager.ServiceInfoCallback>()

    private var activeSessionToken: Long = 0L
    private var activeDiscoveryListener: NsdManager.DiscoveryListener? = null

    fun start() {
        val manager = nsdManager ?: return
        val listener: NsdManager.DiscoveryListener
        val token: Long
        synchronized(lifecycleLock) {
            if (activeDiscoveryListener != null) return
            token = ++activeSessionToken
            listener = createDiscoveryListener(token)
            activeDiscoveryListener = listener
        }
        runCatching {
            manager.discoverServices(
                CAST_MDNS_SERVICE_TYPE,
                NsdManager.PROTOCOL_DNS_SD,
                null,
                callbackExecutor,
                listener,
            )
        }
            .onFailure { clearDiscoveryListenerIfMatches(token, listener) }
    }

    fun stop() {
        val manager = nsdManager
        val listenerToStop: NsdManager.DiscoveryListener?
        val callbacksToUnregister: List<NsdManager.ServiceInfoCallback>
        synchronized(lifecycleLock) {
            activeSessionToken++
            listenerToStop = activeDiscoveryListener
            activeDiscoveryListener = null
            callbacksToUnregister = activeInfoCallbacks.values.toList()
            activeInfoCallbacks.clear()
            serviceIdByName.clear()
            statusByDeviceId.clear()
        }
        if (manager != null) {
            if (listenerToStop != null) {
                runCatchingIgnoring { manager.stopServiceDiscovery(listenerToStop) }
            }
            callbacksToUnregister.forEach { cb ->
                runCatchingIgnoring { manager.unregisterServiceInfoCallback(cb) }
            }
        }
    }

    fun statusForDeviceId(rawDeviceId: String?): String? {
        val key = normalizeCastDeviceId(rawDeviceId) ?: return null
        return statusByDeviceId[key]
    }

    internal fun isSessionActive(token: Long): Boolean =
        synchronized(lifecycleLock) {
            activeSessionToken == token && activeDiscoveryListener != null
        }

    internal fun clearDiscoveryListenerIfMatches(
        token: Long,
        listener: NsdManager.DiscoveryListener,
    ) {
        synchronized(lifecycleLock) {
            if (activeSessionToken == token && activeDiscoveryListener === listener) {
                activeDiscoveryListener = null
            }
        }
    }

    private fun createDiscoveryListener(token: Long): NsdManager.DiscoveryListener =
        object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                clearDiscoveryListenerIfMatches(token, this)
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                clearDiscoveryListenerIfMatches(token, this)
            }

            override fun onDiscoveryStopped(serviceType: String) {
                clearDiscoveryListenerIfMatches(token, this)
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                handleServiceFound(token, serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                if (!isSessionActive(token)) return
                val serviceName = serviceInfo.serviceName ?: return
                removeServiceTracking(token, serviceName)
            }
        }

    internal fun handleServiceFound(token: Long, serviceInfo: NsdServiceInfo) {
        val manager = nsdManager ?: return
        val serviceName = serviceInfo.serviceName ?: return
        val infoCallback = createServiceInfoCallback(token, serviceName)
        val registered =
            synchronized(lifecycleLock) {
                if (activeSessionToken != token || activeDiscoveryListener == null) {
                    false
                } else {
                    activeInfoCallbacks.putIfAbsent(serviceName, infoCallback) == null
                }
            }
        if (!registered) return
        runCatching {
            manager.registerServiceInfoCallback(serviceInfo, callbackExecutor, infoCallback)
        }
            .onFailure { activeInfoCallbacks.remove(serviceName, infoCallback) }
    }

    private fun createServiceInfoCallback(
        token: Long,
        serviceName: String,
    ): NsdManager.ServiceInfoCallback =
        object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                activeInfoCallbacks.remove(serviceName, this)
            }

            override fun onServiceUpdated(updated: NsdServiceInfo) {
                if (!isSessionActive(token)) {
                    runCatchingIgnoring { nsdManager?.unregisterServiceInfoCallback(this) }
                    return
                }
                applyServiceTxtUpdate(token, serviceName, updated)
            }

            override fun onServiceLost() {
                removeServiceTracking(token, serviceName, this)
            }

            override fun onServiceInfoCallbackUnregistered() {
                activeInfoCallbacks.remove(serviceName, this)
            }
        }

    internal fun applyServiceTxtUpdate(token: Long, serviceName: String, info: NsdServiceInfo) {
        if (!isSessionActive(token)) return
        val attrs = info.attributes ?: return
        val idBytes = attrs["id"] ?: return
        val normalizedId = normalizeCastDeviceId(String(idBytes, StandardCharsets.UTF_8)) ?: return
        val rsBytes = attrs["rs"]
        val rsValue =
            rsBytes?.let { sanitizeMdnsStatusLabel(String(it, StandardCharsets.UTF_8)) } ?: ""
        val changed =
            synchronized(lifecycleLock) {
                if (activeSessionToken != token || activeDiscoveryListener == null) {
                    false
                } else {
                    serviceIdByName[serviceName] = normalizedId
                    statusByDeviceId.put(normalizedId, rsValue) != rsValue
                }
            }
        if (changed) {
            onStatusesChanged()
        }
    }

    internal fun removeServiceTracking(
        token: Long,
        serviceName: String,
        expectedCallback: NsdManager.ServiceInfoCallback? = null,
    ) {
        val callbackToUnregister: NsdManager.ServiceInfoCallback?
        val removedStatus: Boolean
        synchronized(lifecycleLock) {
            callbackToUnregister =
                if (expectedCallback != null) {
                    if (activeInfoCallbacks.remove(serviceName, expectedCallback)) {
                        expectedCallback
                    } else {
                        null
                    }
                } else if (activeSessionToken == token) {
                    activeInfoCallbacks.remove(serviceName)
                } else {
                    null
                }
            removedStatus =
                if (activeSessionToken == token) {
                    val removedId = serviceIdByName.remove(serviceName)
                    removedId != null && statusByDeviceId.remove(removedId) != null
                } else {
                    false
                }
        }
        if (callbackToUnregister != null) {
            runCatchingIgnoring { nsdManager?.unregisterServiceInfoCallback(callbackToUnregister) }
        }
        if (removedStatus) {
            onStatusesChanged()
        }
    }
}
