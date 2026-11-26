package com.grayvines.roche.data

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.LocalMutationNotifier
import com.grayvines.roche.core.RocheLog
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.boards.BoardAdapterRegistry
import com.grayvines.roche.data.boards.pruneExpiredBoardStatesInDao
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.local.LocalSyncFlagEntity
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.remote.HttpStatusException
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.PeerNodeDto
import com.grayvines.roche.data.remote.ProblemDetailsException
import com.grayvines.roche.data.remote.PublicUrlValidator
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.data.settings.keepTokenOnDiscovery
import com.grayvines.roche.data.settings.normalizeServerUrl
import com.grayvines.roche.data.settings.parsePairingInput
import com.grayvines.roche.data.settings.tailscaleHttpsUpgrades
import com.grayvines.roche.data.sync.NetworkTierProvider
import com.grayvines.roche.data.sync.PeerSyncCoordinator
import com.grayvines.roche.data.sync.pollCooperativeBoardsOnDevice
import com.grayvines.roche.data.sync.pollCooperativeFeedsOnDevice
import com.grayvines.roche.media.OfflineCacheManager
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

@Suppress("LongParameterList")
class SyncManager
internal constructor(
    private val database: RocheDatabase,
    private val serverApi: RocheServerApi,
    private val settings: SettingsRepository,
    private val networkTierProvider: NetworkTierProvider,
    private val publicWebFetcher: PublicWebFetcher,
    private val boardAdapterRegistry: BoardAdapterRegistry,
    private val offlineCacheManager: OfflineCacheManager,
    private val catalogProvider: () -> CatalogStore,
    private val backgroundScope: CoroutineScope? = null,
) : LocalMutationNotifier {
    private val dao = database.dao()
    private val syncMutex = Mutex()
    private val backgroundSyncRunning = AtomicBoolean(false)
    private val backgroundSyncPending = AtomicBoolean(false)
    private val activeSyncCount = AtomicInteger(0)

    private val _isSyncActive = MutableStateFlow(false)
    val isSyncActive: StateFlow<Boolean> = _isSyncActive.asStateFlow()

    private val _syncStatus = MutableStateFlow(SyncStatusState())
    val syncStatus: StateFlow<SyncStatusState> = _syncStatus.asStateFlow()

    private val _activePeers = MutableStateFlow<List<PeerNodeDto>>(emptyList())
    internal val activePeers: StateFlow<List<PeerNodeDto>> = _activePeers.asStateFlow()

    internal fun currentNetworkTier(): NetworkTier = networkTierProvider.currentNetworkTier()

    internal suspend fun currentLocalPeerId(): String =
        settings.settings.first().peerId.ifBlank { DEFAULT_LOCAL_HLC_NODE }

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

    internal suspend fun loadPersistedSyncStatus(): SyncStatusState {
        val loaded =
            SyncStatusState(
                lastSyncedAtIso = dao.getLocalSyncFlag(FLAG_LAST_SYNCED_AT_ISO),
                lastError = dao.getLocalSyncFlag(FLAG_LAST_SYNC_ERROR),
                isAuthError = dao.getLocalSyncFlag(FLAG_LAST_SYNC_AUTH_ERROR) == "1",
            )
        _syncStatus.value = loaded
        return loaded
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
        settings.update { current ->
            val preservedToken =
                if (keepTokenOnDiscovery(current.serverUrl, preferredUrl)) {
                    current.bearerToken
                } else {
                    ""
                }
            current.copy(serverUrl = preferredUrl, bearerToken = preservedToken)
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
        val resolvedUrl = resolvePairingServerUrl(parsedUrl)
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
        recordSyncStatus(
            lastSyncedAtIso = _syncStatus.value.lastSyncedAtIso,
            lastError = null,
            isAuthError = false,
        )
        token
    }

    suspend fun syncWithServer(): Result<Int> = withSyncIndicator {
        withContext(Dispatchers.Default) {
            syncMutex.withLock {
                val result = runSuspendCatching {
                    catalogProvider().ensureSystemSeeded()
                    val currentSettings = settings.settings.first()
                    val currentTier = networkTierProvider.currentNetworkTier()
                    if (currentSettings.serverUrl.isBlank()) {
                        check(currentTier != NetworkTier.OFFLINE) { "Device is currently offline" }
                        pollOfflineLocalSources(currentSettings.peerId)
                    } else {
                        check(currentSettings.bearerToken.isNotBlank()) {
                            "Pair device in Settings before syncing"
                        }
                        val syncedCount =
                            peerSyncCoordinator(currentTier).syncAndCooperativePoll(currentSettings)
                                ?: error("Peer sync endpoint unavailable on server")
                        offlineCacheManager.autoDownloadNewEpisodes()
                        syncedCount
                    }
                }
                result
                    .onSuccess {
                        recordSyncStatus(
                            lastSyncedAtIso = nowUtcIso(),
                            lastError = null,
                            isAuthError = false,
                        )
                    }
                    .onFailure { err ->
                        RocheLog.warn(SYNC_LOG_TAG, "Sync failed", err)
                        recordSyncStatus(
                            lastSyncedAtIso = _syncStatus.value.lastSyncedAtIso,
                            lastError = err.message ?: "Sync failed",
                            isAuthError = isAuthFailure(err),
                        )
                    }
                result
            }
        }
    }

    suspend fun pollDueFeedsOnDeviceNow(): Result<Int> = withSyncIndicator {
        withContext(Dispatchers.Default) {
            syncMutex.withLock {
                runSuspendCatching {
                    catalogProvider().ensureSystemSeeded()
                    val currentTier = networkTierProvider.currentNetworkTier()
                    check(currentTier != NetworkTier.OFFLINE) { "Device is currently offline" }
                    val currentSettings = settings.settings.first()
                    database.inWriteTx { pruneExpiredBoardStatesInDao(dao) }
                    val pollOutcome =
                        pollCooperativeFeedsOnDevice(
                            dao = dao,
                            publicWebFetcher = publicWebFetcher,
                            localPeerId = currentSettings.peerId,
                            activePeers = _activePeers.value,
                            writeLock = database.writeLock,
                        )
                    val boardPollOutcome =
                        pollCooperativeBoardsOnDevice(
                            dao = dao,
                            publicWebFetcher = publicWebFetcher,
                            localPeerId = currentSettings.peerId,
                            activePeers = _activePeers.value,
                            adapterRegistry = boardAdapterRegistry,
                            writeLock = database.writeLock,
                        )
                    val totalPolled =
                        pollOutcome.polledFeedsCount + boardPollOutcome.polledFeedsCount
                    if (totalPolled > 0 && resolveAuthorizedServer(currentSettings) != null) {
                        runSuspendCatching {
                            peerSyncCoordinator(currentTier)
                                .syncAndCooperativePoll(
                                    currentSettings = currentSettings,
                                    initialWeightOverride =
                                        boardPollOutcome.measuredWeight
                                            ?: pollOutcome.measuredWeight,
                                )
                        }
                            .onFailure { err ->
                                RocheLog.warn(SYNC_LOG_TAG, "Post-poll sync failed", err)
                            }
                    }
                    offlineCacheManager.autoDownloadNewEpisodes()
                    totalPolled
                }
            }
        }
    }

    suspend fun runBackgroundPeerSyncAndPoll(): Result<Int> {
        val currentTier = networkTierProvider.currentNetworkTier()
        if (currentTier == NetworkTier.OFFLINE) return Result.success(0)
        val currentSettings = settings.settings.first()
        if (resolveAuthorizedServer(currentSettings) != null) {
            val syncResult = syncWithServer()
            if (syncResult.isSuccess) return syncResult
        }
        return withSyncIndicator {
            syncMutex.withLock {
                runSuspendCatching {
                    catalogProvider().ensureSystemSeeded()
                    database.inWriteTx { pruneExpiredBoardStatesInDao(dao) }
                    val feedsPolled =
                        pollCooperativeFeedsOnDevice(
                                dao = dao,
                                publicWebFetcher = publicWebFetcher,
                                localPeerId = currentSettings.peerId,
                                activePeers = _activePeers.value,
                                writeLock = database.writeLock,
                            )
                            .polledFeedsCount
                    val boardsPolled =
                        pollCooperativeBoardsOnDevice(
                                dao = dao,
                                publicWebFetcher = publicWebFetcher,
                                localPeerId = currentSettings.peerId,
                                activePeers = _activePeers.value,
                                adapterRegistry = boardAdapterRegistry,
                                writeLock = database.writeLock,
                            )
                            .polledFeedsCount
                    feedsPolled + boardsPolled
                }
            }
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

    internal fun resolveAuthorizedServer(currentSettings: Settings): AuthorizedServerEndpoint? {
        val url = currentSettings.serverUrl
        val token = currentSettings.bearerToken
        val transportAllowed =
            PublicUrlValidator.isServerEndpointAllowed(
                rawServerUrl = url,
                isVpnActive = networkTierProvider::isVpnTransportActive,
            )
        return if (url.isNotBlank() && token.isNotBlank() && transportAllowed) {
            AuthorizedServerEndpoint(serverUrl = url, bearerToken = token)
        } else {
            null
        }
    }

    private suspend fun resolvePairingServerUrl(parsedUrl: String): String {
        if (parsedUrl.isNotBlank()) return parsedUrl
        val savedUrl = normalizeServerUrl(settings.settings.first().serverUrl)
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

    private suspend fun pollOfflineLocalSources(peerId: String): Int {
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
        offlineCacheManager.autoDownloadNewEpisodes()
        return pollOutcome.polledFeedsCount + boardPollOutcome.polledFeedsCount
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
        _syncStatus.value = next
        runSuspendCatching {
            database.inWriteTx {
                if (lastSyncedAtIso != null) {
                    dao.upsertLocalSyncFlag(
                        LocalSyncFlagEntity(FLAG_LAST_SYNCED_AT_ISO, lastSyncedAtIso)
                    )
                }
                if (lastError != null) {
                    dao.upsertLocalSyncFlag(LocalSyncFlagEntity(FLAG_LAST_SYNC_ERROR, lastError))
                } else {
                    dao.deleteLocalSyncFlag(FLAG_LAST_SYNC_ERROR)
                }
                if (isAuthError) {
                    dao.upsertLocalSyncFlag(LocalSyncFlagEntity(FLAG_LAST_SYNC_AUTH_ERROR, "1"))
                } else {
                    dao.deleteLocalSyncFlag(FLAG_LAST_SYNC_AUTH_ERROR)
                }
            }
        }
            .onFailure { err -> RocheLog.warn(SYNC_LOG_TAG, "Failed persisting sync status", err) }
    }

    private suspend fun canRunBackgroundSync(): Boolean {
        if (currentNetworkTier() == NetworkTier.OFFLINE) return false
        return resolveAuthorizedServer(settings.settings.first()) != null
    }

    private fun peerSyncCoordinator(networkTier: NetworkTier): PeerSyncCoordinator =
        PeerSyncCoordinator(
            dao = dao,
            serverApi = serverApi,
            publicWebFetcher = publicWebFetcher,
            networkTier = networkTier,
            catalogStore = catalogProvider(),
            writeLock = database.writeLock,
            onPeersUpdated = { _activePeers.value = it },
            onSyncCursorUpdated = { cursor ->
                settings.update { it.copy(lastPeerSyncCursor = cursor) }
            },
        )
}

private const val SYNC_LOG_TAG = "SyncManager"
private const val FLAG_LAST_SYNCED_AT_ISO = "last_synced_at_iso"
private const val FLAG_LAST_SYNC_ERROR = "last_sync_error"
private const val FLAG_LAST_SYNC_AUTH_ERROR = "last_sync_auth_error"
private const val HTTP_UNAUTHORIZED = 401
private const val HTTP_FORBIDDEN = 403

internal fun isAuthFailure(error: Throwable): Boolean =
    when (error) {
        is ProblemDetailsException ->
            error.statusCode == HTTP_UNAUTHORIZED || error.statusCode == HTTP_FORBIDDEN
        is HttpStatusException ->
            error.statusCode == HTTP_UNAUTHORIZED || error.statusCode == HTTP_FORBIDDEN
        else -> false
    }
