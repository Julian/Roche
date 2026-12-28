package com.grayvines.roche.data

import com.grayvines.roche.core.LocalMutationNotifier
import com.grayvines.roche.core.RocheDispatchers
import com.grayvines.roche.core.RocheLog
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.boards.BoardAdapterRegistry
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
import com.grayvines.roche.data.sync.BoardPruneThrottle
import com.grayvines.roche.data.sync.FLAG_LAST_PEER_SYNC_CURSOR
import com.grayvines.roche.data.sync.IncompleteSyncException
import com.grayvines.roche.data.sync.MembershipDigestCache
import com.grayvines.roche.data.sync.MultiPageThrottleGuard
import com.grayvines.roche.data.sync.NetworkTierProvider
import com.grayvines.roche.data.sync.PeerSyncCoordinator
import com.grayvines.roche.data.sync.SYNC_DETAIL_CANCELLING
import com.grayvines.roche.data.sync.SYNC_HEADLINE_CANCELLING
import com.grayvines.roche.data.sync.ServerConnectivityState
import com.grayvines.roche.data.sync.SyncDelta
import com.grayvines.roche.data.sync.SyncPhase
import com.grayvines.roche.data.sync.SyncProgressState
import com.grayvines.roche.data.sync.SyncProgressTracker
import com.grayvines.roche.data.sync.filterFreshActivePeers
import com.grayvines.roche.data.sync.normalizeSyncCursorOrigin
import com.grayvines.roche.data.sync.pollCooperativeFeedsAndBoardsConcurrently
import com.grayvines.roche.media.OfflineCacheManager
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class AuthorizedServerEndpoint(
    val serverUrl: String,
    val bearerToken: String,
)

sealed interface SyncFallbackOutcome {
    data class SyncedWithServer(val delta: SyncDelta) : SyncFallbackOutcome

    data class PolledLocally(val polledSourceCount: Int) : SyncFallbackOutcome

    data class UnpairedPolledLocally(val polledSourceCount: Int) : SyncFallbackOutcome

    data class ServerUnreachablePolledLocally(val polledSourceCount: Int) : SyncFallbackOutcome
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
    private val mutationDebounceMs: Long = DEFAULT_MUTATION_DEBOUNCE_MS,
    private val dispatchers: RocheDispatchers = RocheDispatchers.Default,
) : LocalMutationNotifier {
    private val dao = database.dao()
    private val syncMutex = Mutex()
    private val indicator = SyncIndicatorController()
    private val statusStore = SyncStatusStore(database, serverConnectivity)
    private val boardPruneThrottle = BoardPruneThrottle(clockMs = clockMs)
    private val membershipDigestCache = MembershipDigestCache()
    private val hasPendingAutoDownloads = AtomicBoolean(false)
    private val fallbackRunner =
        SyncFallbackRunner(
            settings = settings,
            networkTierProvider = networkTierProvider,
            serverConnectivity = serverConnectivity,
            statusStore = statusStore,
            catalogSync = catalogSync,
            includeCooperativePoll = backgroundScope == null,
            pollOfflineSources = { peerId, token -> pollOfflineLocalSources(peerId, token) },
            createCoordinator = { tier, token, serverUrl ->
                peerSyncCoordinator(tier, runToken = token, expectedServerUrl = serverUrl)
            },
            onPostSyncSuccess = { hasAutoDownloadChanges ->
                onFallbackServerSyncSucceeded(hasAutoDownloadChanges)
            },
        )

    private val backgroundSyncJob =
        CoalescedBackgroundJob(
            debounceMs = mutationDebounceMs,
            shouldRunBeforeDebounce = ::canRunBackgroundSync,
        ) {
            if (canRunBackgroundSync()) {
                syncWithServerInternal(
                    includeCooperativePoll = false,
                    allowActiveFeedSweepOnWifi = false,
                    trackDelta = false,
                )
                true
            } else {
                false
            }
        }
    private val autoDownloadJob =
        CoalescedBackgroundJob(dispatchers.default) {
            autoDownloadEpisodesBestEffort()
            true
        }
    private val cooperativePollJob =
        CoalescedBackgroundJob(dispatchers.default) {
            runBackgroundCooperativePollPass()
            true
        }

    private val _localMutationRevision = MutableStateFlow(0L)
    internal val localMutationRevision: StateFlow<Long> = _localMutationRevision.asStateFlow()

    val isSyncActive: StateFlow<Boolean> = indicator.isSyncActive
    internal val isMultiPagePullActive: StateFlow<Boolean> = indicator.isMultiPagePullActive
    val syncProgress: StateFlow<SyncProgressState> = indicator.syncProgress
    val syncStatus: StateFlow<SyncStatusState> = statusStore.syncStatus
    internal val activePeers: StateFlow<List<PeerNodeDto>> = serverConnectivity.activePeers

    fun cancelActiveSync(): Boolean {
        val cancelledDebounced = backgroundSyncJob.cancelPendingDebounce()
        val cancelledActive =
            indicator.cancelActiveSync(onBeforeJobCancel = backgroundSyncJob::clearPending)
        return cancelledActive || cancelledDebounced
    }

    internal fun isServerInBackoff(): Boolean = serverConnectivity.isServerInBackoff()

    internal fun resetServerBackoff() = serverConnectivity.resetBackoff()

    internal fun recordServerTransportFailure() = serverConnectivity.recordTransportFailure()

    internal suspend fun recordServerAuthFailure(error: Throwable) =
        statusStore.recordAuthFailure(error)

    internal suspend fun clearServerConfigState(
        clearLastSyncedAt: Boolean = false,
        clearSyncCursor: Boolean = true,
    ) = statusStore.clearConfigState(clearLastSyncedAt, clearSyncCursor)

    internal fun canAttemptServerAutoRequest(currentSettings: Settings): Boolean =
        resolveAuthorizedServer(currentSettings) != null && !isServerInBackoff()

    internal fun currentNetworkTier(): NetworkTier = networkTierProvider.currentNetworkTier()

    internal suspend fun currentLocalPeerId(): String = settings.currentLocalPeerId()

    internal suspend fun <T> withSyncIndicator(block: suspend () -> T): T =
        indicator.withSyncIndicator(block)

    internal suspend fun ensureSyncStatusLoaded(): SyncStatusState = statusStore.ensureLoaded()

    internal suspend fun discoverServer(
        tailnetDomains: List<String> = emptyList()
    ): Result<String> = runSuspendCatching {
        val (preferredUrl, configChanged) =
            discoverAndSaveServerUrl(
                settings = settings,
                serverApi = serverApi,
                networkTierProvider = networkTierProvider,
                tailnetDomains = tailnetDomains,
            )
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
        val token =
            pairAndSaveDeviceToken(
                serverUrl = serverUrl,
                pairingCode = pairingCode,
                deviceName = deviceName,
                settings = settings,
                serverApi = serverApi,
                networkTierProvider = networkTierProvider,
            )
        clearServerConfigState(clearLastSyncedAt = false)
        token
    }

    private suspend fun <T> runCancellableLocked(block: suspend (runToken: Long) -> T): T =
        withSyncIndicator {
            withContext(dispatchers.default) {
                syncMutex.withLock { runTrackedCancellableScope(block) }
            }
        }

    private suspend fun <T> runTrackedCancellableScope(block: suspend (runToken: Long) -> T): T =
        coroutineScope {
            val runToken = indicator.beginTrackedRun(coroutineContext.job)
            try {
                block(runToken)
            } finally {
                indicator.endTrackedRun(runToken)
            }
        }

    private sealed interface SyncRunResult {
        data class Server(val delta: SyncDelta, val hasAutoDownloadChanges: Boolean) : SyncRunResult

        data class Local(val polledSourceCount: Int) : SyncRunResult
    }

    suspend fun syncWithServer(): Result<Int> =
        syncWithServerInternal(
            includeCooperativePoll = true,
            allowActiveFeedSweepOnWifi = true,
            trackDelta = true,
        )

    internal suspend fun syncWithServerDelta(): Result<SyncDelta> =
        runCancellableLocked { runToken ->
            executeSyncRunLocked(
                includeCooperativePoll = true,
                allowActiveFeedSweepOnWifi = true,
                trackDelta = true,
                runToken = runToken,
            )
        }
        .map { run ->
            when (run) {
                is SyncRunResult.Server -> run.delta
                is SyncRunResult.Local -> SyncDelta.Empty
            }
        }

    /**
     * Fast peer-state-only sync that exchanges local/server delta rows without triggering
     * cooperative RSS/Podcast/YouTube feed polling sweeps.
     */
    internal suspend fun syncPeerStateOnly(): Result<Int> =
        syncWithServerInternal(
            includeCooperativePoll = false,
            allowActiveFeedSweepOnWifi = false,
            trackDelta = false,
        )

    private suspend fun syncWithServerInternal(
        includeCooperativePoll: Boolean,
        allowActiveFeedSweepOnWifi: Boolean,
        trackDelta: Boolean,
    ): Result<Int> = runCancellableLocked { runToken ->
        executeSyncRunLocked(
            includeCooperativePoll = includeCooperativePoll,
            allowActiveFeedSweepOnWifi = allowActiveFeedSweepOnWifi,
            trackDelta = trackDelta,
            runToken = runToken,
        )
    }
        .map { run ->
            when (run) {
                is SyncRunResult.Server -> run.delta.reportedCount
                is SyncRunResult.Local -> run.polledSourceCount
            }
        }

    private suspend fun executeSyncRunLocked(
        includeCooperativePoll: Boolean,
        allowActiveFeedSweepOnWifi: Boolean,
        trackDelta: Boolean,
        runToken: Long,
    ): Result<SyncRunResult> {
        ensureSyncStatusLoaded()
        val result = runSuspendCatching {
            catalogSync.ensureSystemSeeded()
            val currentSettings = settings.settings.first()
            val currentTier = networkTierProvider.currentNetworkTier()
            if (currentSettings.serverUrl.isBlank()) {
                check(currentTier != NetworkTier.OFFLINE) { OFFLINE_ERROR }
                SyncRunResult.Local(pollOfflineLocalSources(currentSettings.peerId, runToken))
            } else {
                check(currentSettings.bearerToken.isNotBlank()) { PAIR_BEFORE_SYNC_ERROR }
                val syncResult =
                    peerSyncCoordinator(currentTier, runToken, currentSettings.serverUrl)
                        .syncAndCooperativePoll(
                            currentSettings = currentSettings,
                            includeCooperativePoll = includeCooperativePoll,
                            trackDelta = trackDelta,
                        )
                checkNotNull(syncResult) { PEER_SYNC_UNAVAILABLE_ERROR }
                SyncRunResult.Server(
                    delta = syncResult.delta,
                    hasAutoDownloadChanges = syncResult.hasAutoDownloadChanges,
                )
            }
        }
        result
            .onSuccess { run ->
                onSyncWithServerSucceeded(
                    ranServerSync = run is SyncRunResult.Server,
                    hasAutoDownloadChanges =
                        (run as? SyncRunResult.Server)?.hasAutoDownloadChanges == true,
                    allowActiveFeedSweepOnWifi = allowActiveFeedSweepOnWifi,
                )
            }
            .onFailure { err -> onSyncWithServerFailed(err) }
        return result
    }

    private suspend fun onSyncWithServerSucceeded(
        ranServerSync: Boolean,
        hasAutoDownloadChanges: Boolean,
        allowActiveFeedSweepOnWifi: Boolean,
    ) {
        serverConnectivity.resetBackoff()
        recordSyncStatus(
            lastSyncedAtIso = nowUtcIso(),
            lastError = null,
            isAuthError = false,
        )
        if (ranServerSync) {
            maybeTriggerAutoDownloadEpisodes(
                hasAutoDownloadChanges = hasAutoDownloadChanges,
                allowActiveFeedSweepOnWifi = allowActiveFeedSweepOnWifi,
            )
        }
    }

    private suspend fun onSyncWithServerFailed(err: Throwable) {
        RocheLog.warn(SYNC_LOG_TAG, DEFAULT_SYNC_FAILED_ERROR, err)
        if (err !is IncompleteSyncException) {
            serverConnectivity.clearActivePeers()
        }
        val authErr = isAuthFailure(err)
        if (isServerUnreachableFailure(err)) {
            serverConnectivity.recordTransportFailure()
        }
        recordSyncStatus(
            lastSyncedAtIso = syncStatus.value.lastSyncedAtIso,
            lastError = err.message ?: DEFAULT_SYNC_FAILED_ERROR,
            isAuthError = authErr,
        )
    }

    suspend fun syncWithLocalFallback(
        requirePairedWhenServerConfigured: Boolean = false,
        forceServerAttempt: Boolean = true,
    ): Result<SyncFallbackOutcome> = runCancellableLocked { runToken ->
        runSuspendCatching {
            fallbackRunner.run(
                requirePairedWhenServerConfigured = requirePairedWhenServerConfigured,
                forceServerAttempt = forceServerAttempt,
                runToken = runToken,
            )
        }
    }

    suspend fun pollDueFeedsOnDeviceNow(): Result<Int> = runCancellableLocked { runToken ->
        runSuspendCatching {
            ensureSyncStatusLoaded()
            catalogSync.ensureSystemSeeded()
            val currentTier = networkTierProvider.currentNetworkTier()
            check(currentTier != NetworkTier.OFFLINE) { OFFLINE_ERROR }
            val currentSettings = settings.settings.first()
            val outcome =
                pollTrackedSourcesOnDevice(
                    database = database,
                    publicWebFetcher = publicWebFetcher,
                    boardAdapterRegistry = boardAdapterRegistry,
                    peerId = currentSettings.peerId,
                    activePeers = activePeersForLocalPoll(currentSettings),
                    boardPruneThrottle = boardPruneThrottle,
                    onProgressUpdated = indicator.progressUpdater(runToken),
                    onMultiPagePullActiveChanged = indicator::onMultiPagePullChanged,
                )
            val postPollAutoDownload =
                if (outcome.polledCount > 0 && canAttemptServerAutoRequest(currentSettings)) {
                    syncAfterLocalPoll(
                        currentSettings = currentSettings,
                        currentTier = currentTier,
                        measuredWeight = outcome.measuredWeight,
                        runToken = runToken,
                    )
                } else {
                    false
                }
            maybeTriggerAutoDownloadEpisodes(
                hasAutoDownloadChanges = outcome.hasAutoDownloadCandidates || postPollAutoDownload,
                allowActiveFeedSweepOnWifi = true,
            )
            outcome.polledCount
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
        _localMutationRevision.update { it + 1L }
        scheduleBackgroundSyncPush()
    }

    internal fun scheduleBackgroundSyncPush() {
        backgroundScope?.let(backgroundSyncJob::schedule)
    }

    internal fun scheduleAutoDownloadEpisodes() {
        backgroundScope?.let(autoDownloadJob::schedule)
    }

    internal fun resolveAuthorizedServer(currentSettings: Settings): AuthorizedServerEndpoint? =
        resolveAuthorizedEndpoint(
            currentSettings = currentSettings,
            isVpnActive = networkTierProvider::isVpnTransportActive,
        )

    private suspend fun pollBackgroundFallback(peerId: String): Result<Int> =
        runCancellableLocked { runToken ->
            runSuspendCatching {
                catalogSync.ensureSystemSeeded()
                pollOfflineLocalSources(peerId, runToken)
            }
        }

    private suspend fun pollOfflineLocalSources(peerId: String, runToken: Long): Int {
        val outcome =
            pollTrackedSourcesOnDevice(
                database = database,
                publicWebFetcher = publicWebFetcher,
                boardAdapterRegistry = boardAdapterRegistry,
                peerId = peerId,
                activePeers = emptyList(),
                boardPruneThrottle = boardPruneThrottle,
                onProgressUpdated = indicator.progressUpdater(runToken),
                onMultiPagePullActiveChanged = indicator::onMultiPagePullChanged,
            )
        maybeTriggerAutoDownloadEpisodes(
            hasAutoDownloadChanges = outcome.hasAutoDownloadCandidates,
            allowActiveFeedSweepOnWifi = true,
        )
        return outcome.polledCount
    }

    private suspend fun maybeTriggerAutoDownloadEpisodes(
        hasAutoDownloadChanges: Boolean,
        allowActiveFeedSweepOnWifi: Boolean,
    ) {
        val currentTier = networkTierProvider.currentNetworkTier()
        if (currentTier != NetworkTier.WIFI) {
            if (hasAutoDownloadChanges) {
                hasPendingAutoDownloads.set(true)
            }
            return
        }
        val shouldRun =
            hasAutoDownloadChanges ||
                hasPendingAutoDownloads.get() ||
                allowActiveFeedSweepOnWifi && dao.hasActiveAutoDownloadFeed()
        if (shouldRun) {
            triggerAutoDownloadEpisodes()
        }
    }

    private suspend fun triggerAutoDownloadEpisodes() {
        val scope = backgroundScope
        if (scope == null) {
            autoDownloadEpisodesBestEffort()
        } else {
            autoDownloadJob.schedule(scope)
        }
    }

    private suspend fun autoDownloadEpisodesBestEffort() {
        val startedOnWifi = networkTierProvider.currentNetworkTier() == NetworkTier.WIFI
        runSuspendCatching { offlineCacheManager.autoDownloadNewEpisodes() }
            .onSuccess {
                if (startedOnWifi && networkTierProvider.currentNetworkTier() == NetworkTier.WIFI) {
                    hasPendingAutoDownloads.set(false)
                }
            }
            .onFailure { err ->
                RocheLog.warn(SYNC_LOG_TAG, "Auto-download episodes failed", err)
            }
    }

    private fun scheduleBackgroundCooperativePoll() {
        backgroundScope?.let(cooperativePollJob::schedule)
    }

    private suspend fun runBackgroundCooperativePollPass() {
        runSuspendCatching {
            ensureSyncStatusLoaded()
            val currentTier = networkTierProvider.currentNetworkTier()
            val currentSettings = settings.settings.first()
            val canPoll =
                currentTier != NetworkTier.OFFLINE &&
                    resolveAuthorizedServer(currentSettings) != null
            if (canPoll) {
                val outcome =
                    pollTrackedSourcesOnDevice(
                        database = database,
                        publicWebFetcher = publicWebFetcher,
                        boardAdapterRegistry = boardAdapterRegistry,
                        peerId = currentSettings.peerId,
                        activePeers = activePeersForLocalPoll(currentSettings),
                        boardPruneThrottle = boardPruneThrottle,
                        onMultiPagePullActiveChanged = indicator::onMultiPagePullChanged,
                    )
                if (outcome.attemptedCount > 0) {
                    pushBackgroundCooperativePollIfEligible(
                        measuredWeight = outcome.measuredWeight,
                        pollHasAutoDownload = outcome.hasAutoDownloadCandidates,
                    )
                }
            }
        }
            .onFailure { err ->
                RocheLog.warn(SYNC_LOG_TAG, "Background cooperative poll failed", err)
            }
    }

    private suspend fun pushBackgroundCooperativePollIfEligible(
        measuredWeight: Double?,
        pollHasAutoDownload: Boolean,
    ) {
        val postPollAutoDownload = syncMutex.withLock {
            val freshTier = networkTierProvider.currentNetworkTier()
            val freshSettings = settings.settings.first()
            if (freshTier != NetworkTier.OFFLINE && canAttemptServerAutoRequest(freshSettings)) {
                runPostPollServerPush(
                    currentSettings = freshSettings,
                    currentTier = freshTier,
                    measuredWeight = measuredWeight,
                    runToken = null,
                )
            } else {
                false
            }
        }
        maybeTriggerAutoDownloadEpisodes(
            hasAutoDownloadChanges = pollHasAutoDownload || postPollAutoDownload,
            allowActiveFeedSweepOnWifi = true,
        )
    }

    private suspend fun onFallbackServerSyncSucceeded(hasAutoDownloadChanges: Boolean) {
        maybeTriggerAutoDownloadEpisodes(
            hasAutoDownloadChanges = hasAutoDownloadChanges,
            allowActiveFeedSweepOnWifi = true,
        )
        if (backgroundScope != null) {
            scheduleBackgroundCooperativePoll()
        }
    }

    private suspend fun recordSyncStatus(
        lastSyncedAtIso: String?,
        lastError: String?,
        isAuthError: Boolean,
    ) = statusStore.record(lastSyncedAtIso, lastError, isAuthError)

    private fun activePeersForLocalPoll(currentSettings: Settings): List<PeerNodeDto> {
        val serverUnavailable =
            resolveAuthorizedServer(currentSettings) == null ||
                isServerInBackoff() ||
                syncStatus.value.lastError != null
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
        runToken: Long,
    ): Boolean =
        if (backgroundScope != null) {
            scheduleBackgroundSyncPush()
            false
        } else {
            runPostPollServerPush(
                currentSettings = currentSettings,
                currentTier = currentTier,
                measuredWeight = measuredWeight,
                runToken = runToken,
            )
        }

    private suspend fun runPostPollServerPush(
        currentSettings: Settings,
        currentTier: NetworkTier,
        measuredWeight: Double?,
        runToken: Long?,
    ): Boolean = runSuspendCatching {
        peerSyncCoordinator(currentTier, runToken, currentSettings.serverUrl)
            .syncAndCooperativePoll(
                currentSettings = currentSettings,
                initialWeightOverride = measuredWeight,
                includeCooperativePoll = false,
                allowReconcile = false,
                trackDelta = false,
            )
            ?.hasAutoDownloadChanges == true
    }
        .onFailure { err ->
            RocheLog.warn(SYNC_LOG_TAG, "Post-poll sync failed", err)
            if (isAuthFailure(err)) {
                recordServerAuthFailure(err)
            } else if (isServerUnreachableFailure(err)) {
                recordServerTransportFailure()
            }
        }
        .getOrDefault(false)

    private suspend fun canRunBackgroundSync(): Boolean {
        ensureSyncStatusLoaded()
        return currentNetworkTier() != NetworkTier.OFFLINE &&
            canAttemptServerAutoRequest(settings.settings.first())
    }

    private fun peerSyncCoordinator(
        networkTier: NetworkTier,
        runToken: Long? = null,
        expectedServerUrl: String? = null,
    ): PeerSyncCoordinator =
        PeerSyncCoordinator(
            dao = dao,
            serverApi = serverApi,
            publicWebFetcher = publicWebFetcher,
            networkTier = networkTier,
            catalogStore = catalogSync,
            writeLock = database.writeLock,
            onPeersUpdated = serverConnectivity::setActivePeers,
            onSyncCursorUpdated = { cursor ->
                updateSyncCursorIfOriginMatches(settings, expectedServerUrl, cursor)
            },
            onMultiPagePullActiveChanged = indicator::onMultiPagePullChanged,
            onProgressUpdated =
                if (runToken != null) indicator.progressUpdater(runToken) else NOOP_SYNC_PROGRESS,
            clockMs = clockMs,
            boardPruneThrottle = boardPruneThrottle,
            membershipDigestCache = membershipDigestCache,
        )
}

internal suspend fun updateSyncCursorIfOriginMatches(
    settings: SettingsRepository,
    expectedServerUrl: String?,
    cursor: String,
) {
    val expectedOrigin = expectedServerUrl?.let(::normalizeSyncCursorOrigin).orEmpty()
    settings.update { current ->
        val originMatches =
            expectedOrigin.isEmpty() ||
                normalizeSyncCursorOrigin(current.serverUrl) == expectedOrigin
        if (originMatches && current.bearerToken.isNotBlank()) {
            current.copy(lastPeerSyncCursor = cursor)
        } else {
            current
        }
    }
}

private class SyncFallbackRunner(
    private val settings: SettingsRepository,
    private val networkTierProvider: NetworkTierProvider,
    private val serverConnectivity: ServerConnectivityState,
    private val statusStore: SyncStatusStore,
    private val catalogSync: CatalogSyncPort,
    private val includeCooperativePoll: Boolean,
    private val pollOfflineSources: suspend (peerId: String, runToken: Long) -> Int,
    private val createCoordinator: (NetworkTier, Long, String) -> PeerSyncCoordinator,
    private val onPostSyncSuccess: suspend (hasAutoDownloadChanges: Boolean) -> Unit,
) {
    suspend fun run(
        requirePairedWhenServerConfigured: Boolean,
        forceServerAttempt: Boolean,
        runToken: Long,
    ): SyncFallbackOutcome {
        statusStore.ensureLoaded()
        catalogSync.ensureSystemSeeded()
        val currentSettings = settings.settings.first()
        val currentTier = networkTierProvider.currentNetworkTier()
        if (
            currentSettings.serverUrl.isNotBlank() &&
                currentSettings.bearerToken.isBlank() &&
                requirePairedWhenServerConfigured
        ) {
            statusStore.record(
                lastSyncedAtIso = statusStore.syncStatus.value.lastSyncedAtIso,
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
            currentSettings.serverUrl.isBlank() ->
                syncStandaloneSources(currentSettings.peerId, runToken)
            currentSettings.bearerToken.isBlank() ->
                syncUnpairedServerSources(currentSettings.peerId, runToken)
            else ->
                syncPairedServerWithFallback(
                    currentSettings = currentSettings,
                    currentTier = currentTier,
                    forceServerAttempt = forceServerAttempt,
                    runToken = runToken,
                )
        }
    }

    private suspend fun syncStandaloneSources(peerId: String, runToken: Long): SyncFallbackOutcome {
        val polled = pollOfflineSources(peerId, runToken)
        statusStore.record(
            lastSyncedAtIso = nowUtcIso(),
            lastError = null,
            isAuthError = false,
        )
        return SyncFallbackOutcome.PolledLocally(polled)
    }

    private suspend fun syncUnpairedServerSources(
        peerId: String,
        runToken: Long,
    ): SyncFallbackOutcome {
        serverConnectivity.clearActivePeers()
        val polled = pollOfflineSources(peerId, runToken)
        statusStore.record(
            lastSyncedAtIso = statusStore.syncStatus.value.lastSyncedAtIso,
            lastError = PAIR_TO_SYNC_ERROR,
            isAuthError = false,
        )
        return SyncFallbackOutcome.UnpairedPolledLocally(polled)
    }

    private suspend fun syncPairedServerWithFallback(
        currentSettings: Settings,
        currentTier: NetworkTier,
        forceServerAttempt: Boolean,
        runToken: Long,
    ): SyncFallbackOutcome {
        val authorized =
            resolveAuthorizedEndpoint(
                currentSettings = currentSettings,
                isVpnActive = networkTierProvider::isVpnTransportActive,
            )
        return when {
            authorized == null -> pollAfterUnauthorizedEndpoint(currentSettings, runToken)
            !forceServerAttempt && serverConnectivity.isServerInBackoff() ->
                pollWhileServerInBackoff(currentSettings.peerId, runToken)
            else -> attemptPairedServerSync(currentSettings, currentTier, runToken)
        }
    }

    private suspend fun pollAfterUnauthorizedEndpoint(
        currentSettings: Settings,
        runToken: Long,
    ): SyncFallbackOutcome {
        val reason =
            resolveServerEndpointError(
                serverUrl = currentSettings.serverUrl,
                isVpnActive = networkTierProvider::isVpnTransportActive,
            )
        serverConnectivity.clearActivePeers()
        statusStore.record(
            lastSyncedAtIso = statusStore.syncStatus.value.lastSyncedAtIso,
            lastError = reason,
            isAuthError = false,
        )
        val polled = pollOfflineSources(currentSettings.peerId, runToken)
        return SyncFallbackOutcome.ServerUnreachablePolledLocally(polledSourceCount = polled)
    }

    private suspend fun pollWhileServerInBackoff(
        peerId: String,
        runToken: Long,
    ): SyncFallbackOutcome {
        val polled = pollOfflineSources(peerId, runToken)
        return SyncFallbackOutcome.ServerUnreachablePolledLocally(polledSourceCount = polled)
    }

    private suspend fun attemptPairedServerSync(
        currentSettings: Settings,
        currentTier: NetworkTier,
        runToken: Long,
    ): SyncFallbackOutcome {
        val serverResult = runSuspendCatching {
            val outcome =
                createCoordinator(currentTier, runToken, currentSettings.serverUrl)
                    .syncAndCooperativePoll(
                        currentSettings = currentSettings,
                        includeCooperativePoll = includeCooperativePoll,
                    )
            checkNotNull(outcome) { PEER_SYNC_UNAVAILABLE_ERROR }
        }
        return serverResult.fold(
            onSuccess = { syncOutcome ->
                serverConnectivity.resetBackoff()
                statusStore.record(
                    lastSyncedAtIso = nowUtcIso(),
                    lastError = null,
                    isAuthError = false,
                )
                onPostSyncSuccess(syncOutcome.hasAutoDownloadChanges)
                SyncFallbackOutcome.SyncedWithServer(syncOutcome.delta)
            },
            onFailure = { err ->
                handlePairedServerSyncFailure(currentSettings.peerId, err, runToken)
            },
        )
    }

    private suspend fun handlePairedServerSyncFailure(
        peerId: String,
        err: Throwable,
        runToken: Long,
    ): SyncFallbackOutcome {
        RocheLog.warn(SYNC_LOG_TAG, DEFAULT_SYNC_FAILED_ERROR, err)
        if (err !is IncompleteSyncException) {
            serverConnectivity.clearActivePeers()
        }
        val authErr = isAuthFailure(err)
        statusStore.record(
            lastSyncedAtIso = statusStore.syncStatus.value.lastSyncedAtIso,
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
        val polled = pollOfflineSources(peerId, runToken)
        return SyncFallbackOutcome.ServerUnreachablePolledLocally(polledSourceCount = polled)
    }
}

private class SyncIndicatorController {
    private val lock = Any()
    private var activeSyncCount: Int = 0
    private var nextRunToken: Long = 0L
    private var currentRunningToken: Long = NO_RUN_TOKEN
    private var cancelledRunToken: Long = NO_RUN_TOKEN
    private var activeRunningJob: Job? = null
    private var activeMultiPagePullCount: Int = 0

    private val _isSyncActive = MutableStateFlow(false)
    val isSyncActive: StateFlow<Boolean> = _isSyncActive.asStateFlow()

    private val _isMultiPagePullActive = MutableStateFlow(false)
    val isMultiPagePullActive: StateFlow<Boolean> = _isMultiPagePullActive.asStateFlow()

    private val _syncProgress = MutableStateFlow(SyncProgressState.Idle)
    val syncProgress: StateFlow<SyncProgressState> = _syncProgress.asStateFlow()

    suspend fun <T> withSyncIndicator(block: suspend () -> T): T {
        enter()
        return try {
            block()
        } finally {
            exit()
        }
    }

    fun enter(): Long =
        synchronized(lock) {
            activeSyncCount += 1
            val token = ++nextRunToken
            _isSyncActive.value = true
            token
        }

    fun exit() {
        synchronized(lock) {
            activeSyncCount = (activeSyncCount - 1).coerceAtLeast(0)
            if (activeSyncCount == 0) {
                cancelledRunToken = NO_RUN_TOKEN
                _isSyncActive.value = false
                _syncProgress.value = SyncProgressState.Idle
            }
        }
    }

    fun beginTrackedRun(job: Job): Long =
        synchronized(lock) {
            val token = ++nextRunToken
            activeRunningJob = job
            currentRunningToken = token
            cancelledRunToken = NO_RUN_TOKEN
            if (_syncProgress.value.phase == SyncPhase.CANCELLING) {
                _syncProgress.value = SyncProgressState.Idle
            }
            token
        }

    fun endTrackedRun(token: Long) {
        synchronized(lock) {
            if (currentRunningToken == token) {
                activeRunningJob = null
                currentRunningToken = NO_RUN_TOKEN
                if (cancelledRunToken == token) {
                    cancelledRunToken = NO_RUN_TOKEN
                }
                if (_syncProgress.value.phase == SyncPhase.CANCELLING) {
                    _syncProgress.value = SyncProgressState.Idle
                }
            }
        }
    }

    fun updateProgress(token: Long, state: SyncProgressState) {
        synchronized(lock) {
            val blocked =
                activeSyncCount == 0 || currentRunningToken != token || cancelledRunToken == token
            if (!blocked) {
                _syncProgress.value = state
            }
        }
    }

    fun progressUpdater(token: Long): (SyncProgressState) -> Unit = { state ->
        updateProgress(token, state)
    }

    fun cancelActiveSync(onBeforeJobCancel: () -> Unit = {}): Boolean {
        var jobToCancel: Job? = null
        val cancelled =
            synchronized(lock) {
                if (activeSyncCount == 0 && activeRunningJob == null) {
                    false
                } else {
                    jobToCancel = activeRunningJob
                    if (currentRunningToken != NO_RUN_TOKEN) {
                        cancelledRunToken = currentRunningToken
                    }
                    if (activeSyncCount > 0) {
                        transitionToCancellingLocked()
                    }
                    true
                }
            }
        if (cancelled) {
            onBeforeJobCancel()
            jobToCancel?.cancel()
        }
        return cancelled
    }

    fun onMultiPagePullChanged(active: Boolean) {
        synchronized(lock) {
            activeMultiPagePullCount =
                if (active) {
                    activeMultiPagePullCount + 1
                } else {
                    (activeMultiPagePullCount - 1).coerceAtLeast(0)
                }
            _isMultiPagePullActive.value = activeMultiPagePullCount > 0
        }
    }

    private fun transitionToCancellingLocked() {
        _syncProgress.value =
            _syncProgress.value.copy(
                isActive = true,
                phase = SyncPhase.CANCELLING,
                headline = SYNC_HEADLINE_CANCELLING,
                detail = SYNC_DETAIL_CANCELLING,
                overallFraction = null,
                canCancel = false,
            )
    }
}

private class SyncStatusStore(
    private val database: RocheDatabase,
    private val serverConnectivity: ServerConnectivityState,
) {
    private val statusLoadMutex = Mutex()
    @Volatile private var persistedStatusLoaded = false

    private val _syncStatus = MutableStateFlow(SyncStatusState())
    val syncStatus: StateFlow<SyncStatusState> = _syncStatus.asStateFlow()

    suspend fun ensureLoaded(): SyncStatusState {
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

    suspend fun record(
        lastSyncedAtIso: String?,
        lastError: String?,
        isAuthError: Boolean,
        clearSyncCursor: Boolean = false,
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
            persistSyncStatusFlags(database, next, clearSyncCursor = clearSyncCursor)
        }
    }

    suspend fun recordAuthFailure(error: Throwable) {
        val current = ensureLoaded()
        serverConnectivity.clearActivePeers()
        record(
            lastSyncedAtIso = current.lastSyncedAtIso,
            lastError = error.message ?: DEFAULT_SYNC_FAILED_ERROR,
            isAuthError = true,
        )
    }

    suspend fun clearConfigState(
        clearLastSyncedAt: Boolean,
        clearSyncCursor: Boolean = true,
    ) {
        val current = ensureLoaded()
        serverConnectivity.clearServerState()
        record(
            lastSyncedAtIso = if (clearLastSyncedAt) null else current.lastSyncedAtIso,
            lastError = null,
            isAuthError = false,
            clearSyncCursor = clearSyncCursor,
        )
    }
}

private class CoalescedBackgroundJob(
    private val dispatcher: CoroutineDispatcher? = null,
    private val debounceMs: Long = 0L,
    private val shouldRunBeforeDebounce: (suspend () -> Boolean)? = null,
    private val work: suspend () -> Boolean,
) {
    private val running = AtomicBoolean(false)
    private val pending = AtomicBoolean(false)
    private val waitingInDebounce = AtomicBoolean(false)
    private val cancelledDuringDebounce = AtomicBoolean(false)
    private val debounceSignal = Channel<Unit>(Channel.CONFLATED)

    fun clearPending() {
        pending.set(false)
        cancelledDuringDebounce.set(true)
        if (debounceMs > 0L) {
            debounceSignal.trySend(Unit)
        }
    }

    fun cancelPendingDebounce(): Boolean {
        val hadWork = pending.getAndSet(false) || waitingInDebounce.get()
        if (hadWork) {
            cancelledDuringDebounce.set(true)
            if (debounceMs > 0L) {
                debounceSignal.trySend(Unit)
            }
        }
        return hadWork
    }

    fun schedule(scope: CoroutineScope) {
        if (!scope.isActive) return
        cancelledDuringDebounce.set(false)
        pending.set(true)
        if (!running.compareAndSet(false, true)) {
            if (debounceMs > 0L) {
                debounceSignal.trySend(Unit)
            }
            return
        }
        scope.launch(dispatcher ?: EmptyCoroutineContext) {
            try {
                runPendingLoop()
            } finally {
                running.set(false)
                if (pending.get() && scope.isActive) {
                    schedule(scope)
                }
            }
        }
    }

    private suspend fun runPendingLoop() {
        while (pending.compareAndSet(true, false)) {
            if (debounceMs > 0L && !awaitDebounceOrAbort()) {
                break
            }
            if (!work()) {
                pending.set(false)
            }
        }
    }

    private suspend fun awaitDebounceOrAbort(): Boolean {
        waitingInDebounce.set(true)
        return try {
            if (cancelledDuringDebounce.get() || shouldRunBeforeDebounce?.invoke() == false) {
                pending.set(false)
                false
            } else {
                debounceSignal.tryReceive()
                awaitDebounceWindow()
                !cancelledDuringDebounce.get()
            }
        } finally {
            waitingInDebounce.set(false)
        }
    }

    private suspend fun awaitDebounceWindow() {
        val maxWaitMs = (debounceMs * MAX_DEBOUNCE_WAIT_MULTIPLIER).coerceAtLeast(debounceMs)
        withTimeoutOrNull(maxWaitMs) {
            while (!cancelledDuringDebounce.get()) {
                val gotSignal = withTimeoutOrNull(debounceMs) { debounceSignal.receive() } != null
                if (!gotSignal) break
            }
        }
        pending.set(false)
        debounceSignal.tryReceive()
    }
}

internal suspend fun discoverAndSaveServerUrl(
    settings: SettingsRepository,
    serverApi: RocheServerApi,
    networkTierProvider: NetworkTierProvider,
    tailnetDomains: List<String>,
): Pair<String, Boolean> {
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
        configChanged = preferredUrl != current.serverUrl || preservedToken != current.bearerToken
        current.copy(serverUrl = preferredUrl, bearerToken = preservedToken)
    }
    return preferredUrl to configChanged
}

internal suspend fun pairAndSaveDeviceToken(
    serverUrl: String,
    pairingCode: String,
    deviceName: String,
    settings: SettingsRepository,
    serverApi: RocheServerApi,
    networkTierProvider: NetworkTierProvider,
): String {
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
    return token
}

internal val NOOP_SYNC_PROGRESS: (SyncProgressState) -> Unit = {}
internal const val DEFAULT_MUTATION_DEBOUNCE_MS = 1_500L

private const val MAX_DEBOUNCE_WAIT_MULTIPLIER = 4L
private const val NO_RUN_TOKEN = 0L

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

internal data class LocalSourcesPollResult(
    val polledCount: Int,
    val attemptedCount: Int,
    val measuredWeight: Double?,
    val hasAutoDownloadCandidates: Boolean = false,
)

internal suspend fun pollTrackedSourcesOnDevice(
    database: RocheDatabase,
    publicWebFetcher: PublicWebFetcher,
    boardAdapterRegistry: BoardAdapterRegistry,
    peerId: String,
    activePeers: List<PeerNodeDto>,
    boardPruneThrottle: BoardPruneThrottle = BoardPruneThrottle(),
    onProgressUpdated: ((SyncProgressState) -> Unit)? = null,
    onMultiPagePullActiveChanged: ((Boolean) -> Unit)? = null,
): LocalSourcesPollResult {
    val dao = database.dao()
    boardPruneThrottle.pruneIfDue(dao, database.writeLock)
    val tracker = onProgressUpdated?.let { SyncProgressTracker(onUpdate = it) }
    val throttleGuard = onMultiPagePullActiveChanged?.let(::MultiPageThrottleGuard)
    return try {
        val combined =
            pollCooperativeFeedsAndBoardsConcurrently(
                dao = dao,
                publicWebFetcher = publicWebFetcher,
                localPeerId = peerId,
                activePeers = activePeers,
                writeLock = database.writeLock,
                adapterRegistry = boardAdapterRegistry,
                tracker = tracker,
                throttleGuard = throttleGuard,
            )
        LocalSourcesPollResult(
            polledCount = combined.polledCount,
            attemptedCount = combined.attemptedCount,
            measuredWeight = combined.measuredWeight,
            hasAutoDownloadCandidates = combined.hasAutoDownloadCandidates,
        )
    } finally {
        tracker?.finish()
    }
}

internal suspend fun persistSyncStatusFlags(
    database: RocheDatabase,
    status: SyncStatusState,
    clearSyncCursor: Boolean = false,
) {
    val dao = database.syncDao()
    runSuspendCatching {
        database.inBackgroundWriteTx {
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
            if (clearSyncCursor) {
                dao.deleteLocalSyncFlag(FLAG_LAST_PEER_SYNC_CURSOR)
            }
        }
    }
        .onFailure { err -> RocheLog.warn(SYNC_LOG_TAG, "Failed persisting sync status", err) }
}
