package com.grayvines.roche.data

import com.grayvines.roche.core.LocalMutationNotifier
import com.grayvines.roche.core.RocheLog
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.boards.BoardAdapterRegistry
import com.grayvines.roche.data.boards.pruneExpiredBoardStatesInDao
import com.grayvines.roche.data.catalog.CatalogSyncPort
import com.grayvines.roche.data.local.LocalSyncFlagEntity
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.SyncDao
import com.grayvines.roche.data.remote.ApiProtocolException
import com.grayvines.roche.data.remote.HttpStatusException
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.PeerNodeDto
import com.grayvines.roche.data.remote.ProblemDetailsException
import com.grayvines.roche.data.remote.PublicUrlValidator
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.ResponseTooLargeException
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.data.settings.keepTokenOnDiscovery
import com.grayvines.roche.data.settings.normalizeServerUrl
import com.grayvines.roche.data.settings.parsePairingInput
import com.grayvines.roche.data.settings.tailscaleHttpsUpgrades
import com.grayvines.roche.data.sync.IncompleteSyncException
import com.grayvines.roche.data.sync.NetworkTierProvider
import com.grayvines.roche.data.sync.PeerSyncCoordinator
import com.grayvines.roche.data.sync.ServerConnectivityState
import com.grayvines.roche.data.sync.filterFreshActivePeers
import com.grayvines.roche.data.sync.pollCooperativeBoardsOnDevice
import com.grayvines.roche.data.sync.pollCooperativeFeedsOnDevice
import com.grayvines.roche.media.OfflineCacheManager
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class AuthorizedServerEndpoint(
    val serverUrl: String,
    val bearerToken: String,
)

sealed interface SyncFallbackOutcome {
    data class SyncedWithServer(val syncedEntryCount: Int) : SyncFallbackOutcome

    data class PolledLocally(val polledSourceCount: Int) : SyncFallbackOutcome

    data class UnpairedPolledLocally(val polledSourceCount: Int) : SyncFallbackOutcome

    data class ServerUnreachablePolledLocally(
        val polledSourceCount: Int,
        val serverError: String,
    ) : SyncFallbackOutcome
}

class SyncManager
internal constructor(
    private val database: RocheDatabase,
    private val serverApi: RocheServerApi,
    private val settings: SettingsRepository,
    private val networkTierProvider: NetworkTierProvider,
    private val publicWebFetcher: PublicWebFetcher,
    private val boardAdapterRegistry: BoardAdapterRegistry,
    private val offlineCacheManager: OfflineCacheManager,
    private val catalogSync: CatalogSyncPort,
    private val backgroundScope: CoroutineScope? = null,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val serverConnectivity: ServerConnectivityState =
        ServerConnectivityState(
            isVpnActive = networkTierProvider::isVpnTransportActive,
            clockMs = clockMs,
        ),
) : LocalMutationNotifier {
    private val dao = database.dao()
    private val syncMutex = Mutex()
    private val statusLoadMutex = Mutex()
    private val backgroundSyncRunning = AtomicBoolean(false)
    private val backgroundSyncPending = AtomicBoolean(false)
    private val activeSyncCount = AtomicInteger(0)
    private val activeMultiPagePullCount = AtomicInteger(0)
    @Volatile private var persistedStatusLoaded = false

    private val _isSyncActive = MutableStateFlow(false)
    val isSyncActive: StateFlow<Boolean> = _isSyncActive.asStateFlow()

    private val _isMultiPagePullActive = MutableStateFlow(false)
    internal val isMultiPagePullActive: StateFlow<Boolean> = _isMultiPagePullActive.asStateFlow()

    private val _syncStatus = MutableStateFlow(SyncStatusState())
    val syncStatus: StateFlow<SyncStatusState> = _syncStatus.asStateFlow()

    internal val activePeers: StateFlow<List<PeerNodeDto>> = serverConnectivity.activePeers

    internal fun isServerInBackoff(): Boolean = serverConnectivity.isServerInBackoff()

    internal fun resetServerBackoff() {
        serverConnectivity.resetBackoff()
    }

    internal fun recordServerTransportFailure() {
        serverConnectivity.recordTransportFailure()
    }

    internal suspend fun recordServerAuthFailure(error: Throwable) {
        val currentStatus = ensureSyncStatusLoaded()
        serverConnectivity.clearActivePeers()
        recordSyncStatus(
            lastSyncedAtIso = currentStatus.lastSyncedAtIso,
            lastError = error.message ?: DEFAULT_SYNC_FAILED_ERROR,
            isAuthError = true,
        )
    }

    internal suspend fun clearServerConfigState(clearLastSyncedAt: Boolean = false) {
        val currentStatus = ensureSyncStatusLoaded()
        serverConnectivity.clearServerState()
        recordSyncStatus(
            lastSyncedAtIso = if (clearLastSyncedAt) null else currentStatus.lastSyncedAtIso,
            lastError = null,
            isAuthError = false,
        )
    }

    internal fun canAttemptServerAutoRequest(currentSettings: Settings): Boolean =
        resolveAuthorizedServer(currentSettings) != null && !isServerInBackoff()

    internal fun currentNetworkTier(): NetworkTier = networkTierProvider.currentNetworkTier()

    internal suspend fun currentLocalPeerId(): String = settings.currentLocalPeerId()

    internal suspend fun <T> withSyncIndicator(block: suspend () -> T): T {
        if (activeSyncCount.getAndIncrement() == 0) {
            _isSyncActive.value = true
        }
        return try {
            block()
        } finally {
            if (activeSyncCount.decrementAndGet() <= 0) {
                activeSyncCount.set(0)
                _isSyncActive.value = false
            }
        }
    }

    internal suspend fun loadPersistedSyncStatus(): SyncStatusState = ensureSyncStatusLoaded()

    internal suspend fun ensureSyncStatusLoaded(): SyncStatusState {
        if (persistedStatusLoaded) return _syncStatus.value
        return statusLoadMutex.withLock {
            if (persistedStatusLoaded) {
                _syncStatus.value
            } else {
                val loaded = readPersistedSyncStatus(database.syncDao())
                _syncStatus.value = loaded
                serverConnectivity.setAuthBlocked(loaded.isAuthError)
                persistedStatusLoaded = true
                loaded
            }
        }
    }

    internal suspend fun discoverServer(
        tailnetDomains: List<String> = emptyList()
    ): Result<String> = runSuspendCatching {
        val savedUrl = settings.settings.first().serverUrl
        val domains = tailnetDomains.ifEmpty { networkTierProvider.activeTailnetDomains() }
        val discovered =
            serverApi.discoverServer(
                tailnetDomains = domains,
                extraCandidates = tailscaleHttpsUpgrades(savedUrl),
            )
                ?: error(
                    "No Roche server found on Tailnet (ensure Tailscale is active and 'roche serve' is running)"
                )
        val preferredUrl = normalizeServerUrl(discovered.preferredUrl)
        check(preferredUrl.isNotBlank()) { "Discovered server returned an invalid URL" }
        var configChanged = false
        settings.update { current ->
            val preservedToken =
                if (keepTokenOnDiscovery(current.serverUrl, preferredUrl)) {
                    current.bearerToken
                } else {
                    ""
                }
            configChanged =
                preferredUrl != current.serverUrl || preservedToken != current.bearerToken
            current.copy(serverUrl = preferredUrl, bearerToken = preservedToken)
        }
        if (configChanged) {
            clearServerConfigState(clearLastSyncedAt = false)
        } else {
            serverConnectivity.resetBackoff()
        }
        preferredUrl
    }

    suspend fun pairWithCode(
        serverUrl: String,
        pairingCode: String,
        deviceName: String,
    ): Result<String> = runSuspendCatching {
        val (parsedUrl, cleanCode) = parsePairingInput(serverUrl, pairingCode)
        check(cleanCode.isNotBlank()) { "Enter a valid pairing code" }
        val resolvedUrl =
            resolvePairingUrl(
                parsedUrl = parsedUrl,
                savedRawUrl = settings.settings.first().serverUrl,
                serverApi = serverApi,
                networkTierProvider = networkTierProvider,
            )
        check(resolvedUrl.isNotBlank()) {
            "Could not auto-discover Roche server on Tailnet; paste the full https://...#code bundle"
        }
        val token =
            serverApi.pairDevice(
                serverUrl = resolvedUrl,
                code = cleanCode,
                deviceName = deviceName.trim().ifBlank { "Roche Android" },
            )
        settings.update { it.copy(serverUrl = resolvedUrl, bearerToken = token) }
        clearServerConfigState(clearLastSyncedAt = false)
        token
    }

    suspend fun syncWithServer(): Result<Int> = withSyncIndicator {
        withContext(Dispatchers.Default) { syncMutex.withLock { executeSyncWithServerLocked() } }
    }

    private suspend fun executeSyncWithServerLocked(): Result<Int> {
        ensureSyncStatusLoaded()
        var ranServerSync = false
        val result = runSuspendCatching {
            catalogSync.ensureSystemSeeded()
            val currentSettings = settings.settings.first()
            val currentTier = networkTierProvider.currentNetworkTier()
            if (currentSettings.serverUrl.isBlank()) {
                check(currentTier != NetworkTier.OFFLINE) { OFFLINE_ERROR }
                pollOfflineLocalSources(currentSettings.peerId)
            } else {
                check(currentSettings.bearerToken.isNotBlank()) { PAIR_BEFORE_SYNC_ERROR }
                ranServerSync = true
                peerSyncCoordinator(currentTier).syncAndCooperativePoll(currentSettings)
                    ?: error(PEER_SYNC_UNAVAILABLE_ERROR)
            }
        }
        result
            .onSuccess { onSyncWithServerSucceeded(ranServerSync) }
            .onFailure { err -> onSyncWithServerFailed(err) }
        return result
    }

    private suspend fun onSyncWithServerSucceeded(ranServerSync: Boolean) {
        serverConnectivity.resetBackoff()
        recordSyncStatus(
            lastSyncedAtIso = nowUtcIso(),
            lastError = null,
            isAuthError = false,
        )
        if (ranServerSync) {
            autoDownloadEpisodesBestEffort()
        }
    }

    private suspend fun onSyncWithServerFailed(err: Throwable) {
        RocheLog.warn(SYNC_LOG_TAG, DEFAULT_SYNC_FAILED_ERROR, err)
        serverConnectivity.clearActivePeers()
        val authErr = isAuthFailure(err)
        if (isServerUnreachableFailure(err)) {
            serverConnectivity.recordTransportFailure()
        }
        recordSyncStatus(
            lastSyncedAtIso = _syncStatus.value.lastSyncedAtIso,
            lastError = err.message ?: DEFAULT_SYNC_FAILED_ERROR,
            isAuthError = authErr,
        )
    }

    suspend fun syncWithLocalFallback(
        requirePairedWhenServerConfigured: Boolean = false,
        forceServerAttempt: Boolean = true,
    ): Result<SyncFallbackOutcome> = withSyncIndicator {
        withContext(Dispatchers.Default) {
            syncMutex.withLock {
                runSuspendCatching {
                    syncWithFallbackLocked(
                        requirePairedWhenServerConfigured = requirePairedWhenServerConfigured,
                        forceServerAttempt = forceServerAttempt,
                    )
                }
            }
        }
    }

    private suspend fun syncWithFallbackLocked(
        requirePairedWhenServerConfigured: Boolean,
        forceServerAttempt: Boolean,
    ): SyncFallbackOutcome {
        ensureSyncStatusLoaded()
        catalogSync.ensureSystemSeeded()
        val currentSettings = settings.settings.first()
        val currentTier = networkTierProvider.currentNetworkTier()
        if (
            currentSettings.serverUrl.isNotBlank() &&
                currentSettings.bearerToken.isBlank() &&
                requirePairedWhenServerConfigured
        ) {
            recordSyncStatus(
                lastSyncedAtIso = _syncStatus.value.lastSyncedAtIso,
                lastError = PAIR_BEFORE_SYNC_ERROR,
                isAuthError = false,
            )
            error(PAIR_BEFORE_SYNC_ERROR)
        }
        check(currentTier != NetworkTier.OFFLINE) { OFFLINE_ERROR }
        if (forceServerAttempt) {
            serverConnectivity.resetBackoff()
        }
        return when {
            currentSettings.serverUrl.isBlank() -> syncStandaloneSources(currentSettings.peerId)
            currentSettings.bearerToken.isBlank() ->
                syncUnpairedServerSources(currentSettings.peerId)
            else ->
                syncPairedServerWithFallback(
                    currentSettings = currentSettings,
                    currentTier = currentTier,
                    forceServerAttempt = forceServerAttempt,
                )
        }
    }

    suspend fun pollDueFeedsOnDeviceNow(): Result<Int> = withSyncIndicator {
        withContext(Dispatchers.Default) {
            syncMutex.withLock {
                runSuspendCatching {
                    ensureSyncStatusLoaded()
                    catalogSync.ensureSystemSeeded()
                    val currentTier = networkTierProvider.currentNetworkTier()
                    check(currentTier != NetworkTier.OFFLINE) { OFFLINE_ERROR }
                    val currentSettings = settings.settings.first()
                    val effectivePeers = activePeersForLocalPoll(currentSettings)
                    database.inWriteTx { pruneExpiredBoardStatesInDao(dao) }
                    val pollOutcome =
                        pollCooperativeFeedsOnDevice(
                            dao = dao,
                            publicWebFetcher = publicWebFetcher,
                            localPeerId = currentSettings.peerId,
                            activePeers = effectivePeers,
                            writeLock = database.writeLock,
                        )
                    val boardPollOutcome =
                        pollCooperativeBoardsOnDevice(
                            dao = dao,
                            publicWebFetcher = publicWebFetcher,
                            localPeerId = currentSettings.peerId,
                            activePeers = effectivePeers,
                            adapterRegistry = boardAdapterRegistry,
                            writeLock = database.writeLock,
                        )
                    val totalPolled =
                        pollOutcome.polledFeedsCount + boardPollOutcome.polledFeedsCount
                    if (totalPolled > 0 && canAttemptServerAutoRequest(currentSettings)) {
                        syncAfterLocalPoll(
                            currentSettings = currentSettings,
                            currentTier = currentTier,
                            measuredWeight =
                                boardPollOutcome.measuredWeight ?: pollOutcome.measuredWeight,
                        )
                    }
                    autoDownloadEpisodesBestEffort()
                    totalPolled
                }
            }
        }
    }

    suspend fun runBackgroundPeerSyncAndPoll(): Result<Int> {
        ensureSyncStatusLoaded()
        if (networkTierProvider.currentNetworkTier() == NetworkTier.OFFLINE) {
            return Result.success(0)
        }
        val currentSettings = settings.settings.first()
        if (resolveAuthorizedServer(currentSettings) == null) {
            serverConnectivity.clearActivePeers()
        }
        val serverResult =
            if (canAttemptServerAutoRequest(currentSettings)) {
                syncWithServer()
            } else {
                null
            }
        val serverErr = serverResult?.exceptionOrNull()
        val skipFallback =
            serverErr is IncompleteSyncException || serverErr?.let(::isAuthFailure) == true
        return when {
            serverResult != null && (serverResult.isSuccess || skipFallback) -> serverResult
            networkTierProvider.currentNetworkTier() == NetworkTier.OFFLINE -> Result.success(0)
            else -> pollBackgroundFallback(currentSettings.peerId)
        }
    }

    override fun notifyLocalMutation() {
        val scope = backgroundScope ?: return
        backgroundSyncPending.set(true)
        if (!backgroundSyncRunning.compareAndSet(false, true)) return
        scope.launch {
            try {
                while (backgroundSyncPending.compareAndSet(true, false)) {
                    if (canRunBackgroundSync()) {
                        syncWithServer()
                    } else {
                        backgroundSyncPending.set(false)
                    }
                }
            } finally {
                backgroundSyncRunning.set(false)
                if (backgroundSyncPending.get()) {
                    notifyLocalMutation()
                }
            }
        }
    }

    internal fun resolveAuthorizedServer(currentSettings: Settings): AuthorizedServerEndpoint? =
        resolveAuthorizedEndpoint(
            currentSettings = currentSettings,
            isVpnActive = networkTierProvider::isVpnTransportActive,
        )

    private suspend fun pollBackgroundFallback(peerId: String): Result<Int> = withSyncIndicator {
        withContext(Dispatchers.Default) {
            syncMutex.withLock {
                runSuspendCatching {
                    catalogSync.ensureSystemSeeded()
                    pollOfflineLocalSources(peerId)
                }
            }
        }
    }

    private suspend fun pollOfflineLocalSources(peerId: String): Int {
        val polled =
            pollLocalSourcesOnDevice(
                database = database,
                publicWebFetcher = publicWebFetcher,
                boardAdapterRegistry = boardAdapterRegistry,
                peerId = peerId,
            )
        autoDownloadEpisodesBestEffort()
        return polled
    }

    private suspend fun autoDownloadEpisodesBestEffort() {
        runSuspendCatching { offlineCacheManager.autoDownloadNewEpisodes() }
            .onFailure { err ->
                RocheLog.warn(SYNC_LOG_TAG, "Auto-download episodes failed", err)
            }
    }

    private suspend fun recordSyncStatus(
        lastSyncedAtIso: String?,
        lastError: String?,
        isAuthError: Boolean,
    ) {
        val next =
            SyncStatusState(
                lastSyncedAtIso = lastSyncedAtIso,
                lastError = lastError,
                isAuthError = isAuthError,
            )
        statusLoadMutex.withLock {
            persistedStatusLoaded = true
            _syncStatus.value = next
            serverConnectivity.setAuthBlocked(isAuthError)
            persistSyncStatusFlags(database, next)
        }
    }

    private suspend fun syncStandaloneSources(peerId: String): SyncFallbackOutcome {
        val polled = pollOfflineLocalSources(peerId)
        recordSyncStatus(
            lastSyncedAtIso = nowUtcIso(),
            lastError = null,
            isAuthError = false,
        )
        return SyncFallbackOutcome.PolledLocally(polled)
    }

    private suspend fun syncUnpairedServerSources(peerId: String): SyncFallbackOutcome {
        serverConnectivity.clearActivePeers()
        val polled = pollOfflineLocalSources(peerId)
        recordSyncStatus(
            lastSyncedAtIso = _syncStatus.value.lastSyncedAtIso,
            lastError = PAIR_TO_SYNC_ERROR,
            isAuthError = false,
        )
        return SyncFallbackOutcome.UnpairedPolledLocally(polled)
    }

    private suspend fun syncPairedServerWithFallback(
        currentSettings: Settings,
        currentTier: NetworkTier,
        forceServerAttempt: Boolean,
    ): SyncFallbackOutcome =
        when {
            resolveAuthorizedServer(currentSettings) == null ->
                pollAfterUnauthorizedEndpoint(currentSettings)
            !forceServerAttempt && isServerInBackoff() ->
                pollWhileServerInBackoff(currentSettings.peerId)
            else -> attemptPairedServerSync(currentSettings, currentTier)
        }

    private suspend fun pollAfterUnauthorizedEndpoint(
        currentSettings: Settings
    ): SyncFallbackOutcome {
        val reason =
            resolveServerEndpointError(
                serverUrl = currentSettings.serverUrl,
                isVpnActive = networkTierProvider::isVpnTransportActive,
            )
        serverConnectivity.clearActivePeers()
        recordSyncStatus(
            lastSyncedAtIso = _syncStatus.value.lastSyncedAtIso,
            lastError = reason,
            isAuthError = false,
        )
        val polled = pollOfflineLocalSources(currentSettings.peerId)
        return SyncFallbackOutcome.ServerUnreachablePolledLocally(
            polledSourceCount = polled,
            serverError = reason,
        )
    }

    private suspend fun pollWhileServerInBackoff(peerId: String): SyncFallbackOutcome {
        val polled = pollOfflineLocalSources(peerId)
        return SyncFallbackOutcome.ServerUnreachablePolledLocally(
            polledSourceCount = polled,
            serverError = _syncStatus.value.lastError ?: SERVER_UNREACHABLE_ERROR,
        )
    }

    private suspend fun attemptPairedServerSync(
        currentSettings: Settings,
        currentTier: NetworkTier,
    ): SyncFallbackOutcome {
        val serverResult = runSuspendCatching {
            peerSyncCoordinator(currentTier).syncAndCooperativePoll(currentSettings)
                ?: error(PEER_SYNC_UNAVAILABLE_ERROR)
        }
        return serverResult.fold(
            onSuccess = { syncedCount ->
                serverConnectivity.resetBackoff()
                recordSyncStatus(
                    lastSyncedAtIso = nowUtcIso(),
                    lastError = null,
                    isAuthError = false,
                )
                autoDownloadEpisodesBestEffort()
                SyncFallbackOutcome.SyncedWithServer(syncedCount)
            },
            onFailure = { err ->
                handlePairedServerSyncFailure(currentSettings.peerId, err)
            },
        )
    }

    private suspend fun handlePairedServerSyncFailure(
        peerId: String,
        err: Throwable,
    ): SyncFallbackOutcome {
        RocheLog.warn(SYNC_LOG_TAG, DEFAULT_SYNC_FAILED_ERROR, err)
        serverConnectivity.clearActivePeers()
        val authErr = isAuthFailure(err)
        recordSyncStatus(
            lastSyncedAtIso = _syncStatus.value.lastSyncedAtIso,
            lastError = err.message ?: DEFAULT_SYNC_FAILED_ERROR,
            isAuthError = authErr,
        )
        if (
            authErr ||
                err is IncompleteSyncException ||
                networkTierProvider.currentNetworkTier() == NetworkTier.OFFLINE
        ) {
            throw err
        }
        if (isServerUnreachableFailure(err)) {
            serverConnectivity.recordTransportFailure()
        }
        val polled = pollOfflineLocalSources(peerId)
        return SyncFallbackOutcome.ServerUnreachablePolledLocally(
            polledSourceCount = polled,
            serverError = err.message ?: SERVER_UNREACHABLE_ERROR,
        )
    }

    private fun activePeersForLocalPoll(currentSettings: Settings): List<PeerNodeDto> {
        val serverUnavailable =
            resolveAuthorizedServer(currentSettings) == null ||
                isServerInBackoff() ||
                _syncStatus.value.lastError != null
        return if (serverUnavailable) {
            emptyList()
        } else {
            filterFreshActivePeers(
                peers = activePeers.value,
                nowEpochSeconds = clockMs() / MILLIS_PER_SECOND,
            )
        }
    }

    private suspend fun syncAfterLocalPoll(
        currentSettings: Settings,
        currentTier: NetworkTier,
        measuredWeight: Double?,
    ) {
        if (backgroundScope != null) {
            notifyLocalMutation()
        } else {
            runSuspendCatching {
                peerSyncCoordinator(currentTier)
                    .syncAndCooperativePoll(
                        currentSettings = currentSettings,
                        initialWeightOverride = measuredWeight,
                    )
            }
                .onFailure { err ->
                    RocheLog.warn(SYNC_LOG_TAG, "Post-poll sync failed", err)
                    if (isAuthFailure(err)) {
                        recordServerAuthFailure(err)
                    } else if (isServerUnreachableFailure(err)) {
                        recordServerTransportFailure()
                    }
                }
        }
    }

    private suspend fun canRunBackgroundSync(): Boolean {
        ensureSyncStatusLoaded()
        return currentNetworkTier() != NetworkTier.OFFLINE &&
            canAttemptServerAutoRequest(settings.settings.first())
    }

    private fun peerSyncCoordinator(networkTier: NetworkTier): PeerSyncCoordinator =
        PeerSyncCoordinator(
            dao = dao,
            serverApi = serverApi,
            publicWebFetcher = publicWebFetcher,
            networkTier = networkTier,
            catalogStore = catalogSync,
            writeLock = database.writeLock,
            onPeersUpdated = serverConnectivity::setActivePeers,
            onSyncCursorUpdated = { cursor ->
                settings.update { it.copy(lastPeerSyncCursor = cursor) }
            },
            onMultiPagePullActiveChanged = { active ->
                val count =
                    if (active) {
                        activeMultiPagePullCount.incrementAndGet()
                    } else {
                        activeMultiPagePullCount.decrementAndGet().coerceAtLeast(0).also { next ->
                            if (next == 0) activeMultiPagePullCount.set(0)
                        }
                    }
                _isMultiPagePullActive.value = count > 0
            },
        )
}

private const val SYNC_LOG_TAG = "SyncManager"
private const val FLAG_LAST_SYNCED_AT_ISO = "last_synced_at_iso"
private const val FLAG_LAST_SYNC_ERROR = "last_sync_error"
private const val FLAG_LAST_SYNC_AUTH_ERROR = "last_sync_auth_error"
private const val HTTP_UNAUTHORIZED = 401
private const val HTTP_FORBIDDEN = 403
private const val HTTP_TOO_MANY_REQUESTS = 429
private const val HTTP_SERVER_ERROR_MIN = 500
private const val MILLIS_PER_SECOND = 1_000L
private const val OFFLINE_ERROR = "Device is currently offline"
private const val PAIR_BEFORE_SYNC_ERROR = "Pair device in Settings before syncing"
private const val PAIR_TO_SYNC_ERROR = "Pair device in Settings to sync"
private const val PEER_SYNC_UNAVAILABLE_ERROR = "Peer sync endpoint unavailable on server"
private const val DEFAULT_SYNC_FAILED_ERROR = "Sync failed"
private const val SERVER_UNREACHABLE_ERROR = "Server unreachable"
private const val SERVER_ENDPOINT_UNAVAILABLE_ERROR = "Server endpoint unavailable"

internal fun isAuthFailure(error: Throwable): Boolean =
    when (error) {
        is ProblemDetailsException ->
            error.statusCode == HTTP_UNAUTHORIZED || error.statusCode == HTTP_FORBIDDEN
        is HttpStatusException ->
            error.statusCode == HTTP_UNAUTHORIZED || error.statusCode == HTTP_FORBIDDEN
        else -> false
    }

internal fun isServerUnreachableFailure(error: Throwable): Boolean =
    when (error) {
        is ApiProtocolException,
        is ResponseTooLargeException -> false
        is ProblemDetailsException ->
            error.statusCode >= HTTP_SERVER_ERROR_MIN || error.statusCode == HTTP_TOO_MANY_REQUESTS
        is HttpStatusException ->
            error.statusCode >= HTTP_SERVER_ERROR_MIN || error.statusCode == HTTP_TOO_MANY_REQUESTS
        is IOException -> true
        is IllegalStateException -> error.message == PEER_SYNC_UNAVAILABLE_ERROR
        else -> false
    }

internal fun resolveServerEndpointError(
    serverUrl: String,
    isVpnActive: () -> Boolean,
): String {
    val error = runCatching {
        PublicUrlValidator.ensureSafeServerEndpoint(serverUrl, isVpnActive)
    }
        .exceptionOrNull()
    return error?.message ?: SERVER_ENDPOINT_UNAVAILABLE_ERROR
}

internal suspend fun readPersistedSyncStatus(dao: SyncDao): SyncStatusState =
    SyncStatusState(
        lastSyncedAtIso = dao.getLocalSyncFlag(FLAG_LAST_SYNCED_AT_ISO),
        lastError = dao.getLocalSyncFlag(FLAG_LAST_SYNC_ERROR),
        isAuthError = dao.getLocalSyncFlag(FLAG_LAST_SYNC_AUTH_ERROR) == "1",
    )

internal fun resolveAuthorizedEndpoint(
    currentSettings: Settings,
    isVpnActive: () -> Boolean,
): AuthorizedServerEndpoint? {
    val url = currentSettings.serverUrl
    val token = currentSettings.bearerToken
    val transportAllowed =
        PublicUrlValidator.isServerEndpointAllowed(
            rawServerUrl = url,
            isVpnActive = isVpnActive,
        )
    return if (url.isNotBlank() && token.isNotBlank() && transportAllowed) {
        AuthorizedServerEndpoint(serverUrl = url, bearerToken = token)
    } else {
        null
    }
}

internal suspend fun resolvePairingUrl(
    parsedUrl: String,
    savedRawUrl: String,
    serverApi: RocheServerApi,
    networkTierProvider: NetworkTierProvider,
): String {
    if (parsedUrl.isNotBlank()) return parsedUrl
    val savedUrl = normalizeServerUrl(savedRawUrl)
    val hasDirectSavedUrl =
        savedUrl.startsWith("https://", ignoreCase = true) ||
            savedUrl.startsWith("http://localhost", ignoreCase = true) ||
            savedUrl.startsWith("http://127.", ignoreCase = true)
    return if (hasDirectSavedUrl) {
        savedUrl
    } else {
        serverApi
            .discoverServer(
                tailnetDomains = networkTierProvider.activeTailnetDomains(),
                extraCandidates = tailscaleHttpsUpgrades(savedUrl),
            )
            ?.let { normalizeServerUrl(it.preferredUrl) }
            .orEmpty()
    }
}

internal suspend fun pollLocalSourcesOnDevice(
    database: RocheDatabase,
    publicWebFetcher: PublicWebFetcher,
    boardAdapterRegistry: BoardAdapterRegistry,
    peerId: String,
): Int {
    val dao = database.dao()
    database.inWriteTx { pruneExpiredBoardStatesInDao(dao) }
    val pollOutcome =
        pollCooperativeFeedsOnDevice(
            dao = dao,
            publicWebFetcher = publicWebFetcher,
            localPeerId = peerId,
            activePeers = emptyList(),
            writeLock = database.writeLock,
        )
    val boardPollOutcome =
        pollCooperativeBoardsOnDevice(
            dao = dao,
            publicWebFetcher = publicWebFetcher,
            localPeerId = peerId,
            activePeers = emptyList(),
            adapterRegistry = boardAdapterRegistry,
            writeLock = database.writeLock,
        )
    return pollOutcome.polledFeedsCount + boardPollOutcome.polledFeedsCount
}

internal suspend fun persistSyncStatusFlags(
    database: RocheDatabase,
    status: SyncStatusState,
) {
    val dao = database.syncDao()
    runSuspendCatching {
        database.inWriteTx {
            if (status.lastSyncedAtIso != null) {
                dao.upsertLocalSyncFlag(
                    LocalSyncFlagEntity(FLAG_LAST_SYNCED_AT_ISO, status.lastSyncedAtIso)
                )
            } else {
                dao.deleteLocalSyncFlag(FLAG_LAST_SYNCED_AT_ISO)
            }
            if (status.lastError != null) {
                dao.upsertLocalSyncFlag(LocalSyncFlagEntity(FLAG_LAST_SYNC_ERROR, status.lastError))
            } else {
                dao.deleteLocalSyncFlag(FLAG_LAST_SYNC_ERROR)
            }
            if (status.isAuthError) {
                dao.upsertLocalSyncFlag(LocalSyncFlagEntity(FLAG_LAST_SYNC_AUTH_ERROR, "1"))
            } else {
                dao.deleteLocalSyncFlag(FLAG_LAST_SYNC_AUTH_ERROR)
            }
        }
    }
        .onFailure { err -> RocheLog.warn(SYNC_LOG_TAG, "Failed persisting sync status", err) }
}
