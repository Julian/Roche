package com.grayvines.roche.data.sync

import com.grayvines.roche.core.parseIsoEpochSecs
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.PeerNodeDto
import com.grayvines.roche.data.remote.PublicUrlValidator
import java.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal const val PEER_LEASE_TTL_MINUTES = 120L
private const val SECONDS_PER_MINUTE = 60L
internal const val PEER_LEASE_TTL_SECONDS = PEER_LEASE_TTL_MINUTES * SECONDS_PER_MINUTE

private const val BACKOFF_STEP_1_MS = 30_000L
private const val BACKOFF_STEP_2_MS = 60_000L
private const val BACKOFF_STEP_3_MS = 120_000L
private const val BACKOFF_STEP_4_MS = 240_000L
private const val MAX_BACKOFF_DELAY_MS = 300_000L

private val BACKOFF_DELAYS_MS =
    longArrayOf(
        BACKOFF_STEP_1_MS,
        BACKOFF_STEP_2_MS,
        BACKOFF_STEP_3_MS,
        BACKOFF_STEP_4_MS,
        MAX_BACKOFF_DELAY_MS,
    )

internal class ServerSyncBackoff(private val clockMs: () -> Long = System::currentTimeMillis) {
    private val lock = Any()
    private var consecutiveFailures: Int = 0
    private var nextAllowedAtMs: Long = 0L

    fun isInBackoff(): Boolean = synchronized(lock) { clockMs() < nextAllowedAtMs }

    fun recordFailure(): Long =
        synchronized(lock) {
            consecutiveFailures += 1
            val delayIndex = (consecutiveFailures - 1).coerceAtMost(BACKOFF_DELAYS_MS.lastIndex)
            val delayMs = BACKOFF_DELAYS_MS[delayIndex]
            nextAllowedAtMs = clockMs() + delayMs
            delayMs
        }

    fun reset() {
        synchronized(lock) {
            consecutiveFailures = 0
            nextAllowedAtMs = 0L
        }
    }

    fun failureCount(): Int = synchronized(lock) { consecutiveFailures }
}

/**
 * Leaf connectivity state shared across [com.grayvines.roche.data.SyncManager],
 * [com.grayvines.roche.media.OfflineCacheManager], and [com.grayvines.roche.media.RocheImageEngine]
 * without circular references.
 */
internal class ServerConnectivityState(
    private val isVpnActive: () -> Boolean = { false },
    clockMs: () -> Long = System::currentTimeMillis,
) {
    private val backoff = ServerSyncBackoff(clockMs)
    private val _activePeers = MutableStateFlow<List<PeerNodeDto>>(emptyList())
    val activePeers: StateFlow<List<PeerNodeDto>> = _activePeers.asStateFlow()
    @Volatile private var authBlocked: Boolean = false

    fun isServerInBackoff(): Boolean = backoff.isInBackoff() || authBlocked

    fun isServerEndpointReachable(serverUrl: String): Boolean =
        PublicUrlValidator.isServerEndpointAllowed(
            rawServerUrl = serverUrl,
            isVpnActive = isVpnActive,
        ) && !isServerInBackoff()

    fun recordTransportFailure() {
        _activePeers.value = emptyList()
        backoff.recordFailure()
    }

    fun resetBackoff() {
        backoff.reset()
    }

    fun setAuthBlocked(blocked: Boolean) {
        authBlocked = blocked
        if (blocked) {
            _activePeers.value = emptyList()
        }
    }

    fun clearServerState() {
        backoff.reset()
        authBlocked = false
        _activePeers.value = emptyList()
    }

    fun setActivePeers(peers: List<PeerNodeDto>) {
        _activePeers.value = peers
    }

    fun clearActivePeers() {
        _activePeers.value = emptyList()
    }
}

internal fun filterFreshActivePeers(
    peers: List<PeerNodeDto>,
    nowEpochSeconds: Long = Instant.now().epochSecond,
): List<PeerNodeDto> = peers.filter { peer ->
    val isOnline = !peer.networkTier.equals(NetworkTier.OFFLINE.wireValue, ignoreCase = true)
    val seenEpoch = parseIsoEpochSecs(peer.lastSeenAt)
    isOnline && seenEpoch != null && nowEpochSeconds - seenEpoch <= PEER_LEASE_TTL_SECONDS
}
