package com.grayvines.roche.data

import androidx.lifecycle.viewModelScope
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import com.grayvines.roche.ui.shell.SyncErrorPolicy
import com.grayvines.roche.ui.shell.formatSyncFallbackBanner
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

private const val ASYNC_WAIT_TIMEOUT_MS = 5_000L
private const val DISCONNECTED_BANNER = "Disconnected from server"
private const val SAVED_SETTINGS_BANNER = "Saved server settings"

@OptIn(ExperimentalCoroutinesApi::class)
class PeerIndependenceEdgeCasesTest {
    @TempDir lateinit var tempDir: File

    @Test
    internal fun `persisted auth error blocks cold-restart background sync without prewarm and clears on UpdateServerConfig`() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher())
            val env = TestRocheEnv(tempDir, "cold_auth_update_config.preferences_pb")
            val serverCalls = AtomicInteger(0)
            val serverMode =
                AtomicReference<ServerBehavior>(
                    ServerBehavior.HttpError(HTTP_UNAUTHORIZED, TOKEN_INVALID_BODY)
                )
            var viewModel: MainViewModel? = null
            try {
                seedPairedSettings(env.settings)
                seedDueFeed(env.database.dao(), FEED_ONE_ID, FEED_ONE_URL)
                val initialRepo =
                    createPeerTestRepository(
                        env,
                        serverCallCount = serverCalls,
                        serverBehavior = serverMode::get,
                    )
                assertTrue(initialRepo.sync.syncWithLocalFallback().isFailure)
                assertTrue(initialRepo.sync.syncStatus.value.isAuthError)
                assertEquals(1, serverCalls.get())

                val coldRepo =
                    createPeerTestRepository(
                        env,
                        serverCallCount = serverCalls,
                        serverBehavior = serverMode::get,
                    )
                assertEquals(1, coldRepo.sync.runBackgroundPeerSyncAndPoll().getOrThrow())
                assertEquals(1, serverCalls.get())
                assertTrue(coldRepo.sync.syncStatus.value.isAuthError)
                assertTrue(
                    env.database.dao().loadAllPreviewItemsForTest().any {
                        it.url == ARTICLE_ONE_URL
                    }
                )

                serverMode.set(ServerBehavior.HealthyWithRemotePeers)
                val vm = MainViewModel(repository = coldRepo, settingsRepository = env.settings)
                viewModel = vm
                val collectJob = collectInBackground(vm.shellState)
                vm.dispatch(MainAction.UpdateServerConfig(SERVER_URL, REPAIRED_TOKEN))
                vm.shellState.first { it.statusBanner == SAVED_SETTINGS_BANNER }
                assertFalse(coldRepo.sync.syncStatus.value.isAuthError)
                assertNull(coldRepo.sync.syncStatus.value.lastError)
                assertFalse(coldRepo.sync.isServerInBackoff())

                assertTrue(coldRepo.sync.syncWithServer().isSuccess)
                assertEquals(2, serverCalls.get())
                assertTrue(coldRepo.sync.activePeers.value.any { it.peerId == SERVER_PEER_ID })
                collectJob.cancel()
            } finally {
                releaseEdgeCaseViewModel(viewModel)
                env.close()
                Dispatchers.resetMain()
            }
        }

    @Test
    internal fun `DisconnectServer clears auth error lastError activePeers and persisted lastSyncedAt`() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher())
            val env = TestRocheEnv(tempDir, "disconnect_clears_state.preferences_pb")
            val serverMode = AtomicReference<ServerBehavior>(ServerBehavior.HealthyWithRemotePeers)
            val repo = createPeerTestRepository(env = env, serverBehavior = serverMode::get)
            var viewModel: MainViewModel? = null
            try {
                seedPairedSettings(env.settings)
                assertTrue(repo.sync.syncWithServer().isSuccess)
                assertTrue(repo.sync.activePeers.value.any { it.peerId == SERVER_PEER_ID })
                assertNotNull(repo.sync.syncStatus.value.lastSyncedAtIso)

                val vm = MainViewModel(repository = repo, settingsRepository = env.settings)
                viewModel = vm
                val collectJob = collectInBackground(vm.shellState)

                vm.dispatch(MainAction.DisconnectServer)
                vm.shellState.first { it.statusBanner == DISCONNECTED_BANNER }
                assertTrue(repo.sync.activePeers.value.isEmpty())
                assertNull(repo.sync.syncStatus.value.lastSyncedAtIso)
                assertNull(repo.sync.syncStatus.value.lastError)
                assertFalse(repo.sync.syncStatus.value.isAuthError)

                val reloaded =
                    createPeerTestRepository(env = env, serverBehavior = serverMode::get)
                        .sync
                        .loadPersistedSyncStatus()
                assertNull(reloaded.lastSyncedAtIso)
                assertNull(reloaded.lastError)
                assertFalse(reloaded.isAuthError)

                seedPairedSettings(env.settings)
                serverMode.set(ServerBehavior.HttpError(HTTP_UNAUTHORIZED, TOKEN_INVALID_BODY))
                assertTrue(repo.sync.syncWithLocalFallback().isFailure)
                assertTrue(repo.sync.syncStatus.value.isAuthError)
                assertNotNull(repo.sync.syncStatus.value.lastError)

                vm.dispatch(MainAction.DismissMessages)
                vm.shellState.first { it.statusBanner == null }
                vm.dispatch(MainAction.DisconnectServer)
                vm.shellState.first { it.statusBanner == DISCONNECTED_BANNER }
                assertFalse(repo.sync.syncStatus.value.isAuthError)
                assertNull(repo.sync.syncStatus.value.lastError)
                assertFalse(repo.sync.isServerInBackoff())
                assertTrue(repo.sync.activePeers.value.isEmpty())
                collectJob.cancel()
            } finally {
                releaseEdgeCaseViewModel(viewModel)
                env.close()
                Dispatchers.resetMain()
            }
        }

    @Test
    internal fun `syncWithLocalFallback fails fast when offline without resetting backoff or overwriting lastError`() =
        runTest {
            val env = TestRocheEnv(tempDir, "fallback_offline_preserves_state.preferences_pb")
            val tier = AtomicReference(NetworkTier.WIFI)
            val serverCalls = AtomicInteger(0)
            val rssCalls = AtomicInteger(0)
            val repo =
                createPeerTestRepository(
                    env = env,
                    networkTier = tier::get,
                    serverCallCount = serverCalls,
                    rssCallCount = rssCalls,
                    serverBehavior = {
                        ServerBehavior.HttpError(HTTP_SERVICE_UNAVAILABLE, UNAVAILABLE_BODY)
                    },
                )
            try {
                seedPairedSettings(env.settings)
                seedDueFeed(env.database.dao(), FEED_ONE_ID, FEED_ONE_URL)

                assertTrue(repo.sync.syncWithServer().isFailure)
                assertEquals(1, serverCalls.get())
                assertTrue(repo.sync.isServerInBackoff())
                val priorError = repo.sync.syncStatus.value.lastError
                assertNotNull(priorError)

                tier.set(NetworkTier.OFFLINE)
                val offlineResult = repo.sync.syncWithLocalFallback(forceServerAttempt = true)
                assertTrue(offlineResult.isFailure)
                assertEquals(
                    "Device is currently offline",
                    offlineResult.exceptionOrNull()?.message,
                )
                assertEquals(1, serverCalls.get())
                assertEquals(0, rssCalls.get())
                assertTrue(repo.sync.isServerInBackoff())
                assertEquals(priorError, repo.sync.syncStatus.value.lastError)
            } finally {
                env.close()
            }
        }

    @Test
    internal fun `syncWithLocalFallback with forceServerAttempt false skips server during backoff and polls locally`() =
        runTest {
            val env = TestRocheEnv(tempDir, "fallback_backoff_skip_server.preferences_pb")
            val serverCalls = AtomicInteger(0)
            val nowMs = INITIAL_CLOCK_MS
            val repo =
                createPeerTestRepository(
                    env = env,
                    clockMs = { nowMs },
                    serverCallCount = serverCalls,
                    serverBehavior = {
                        ServerBehavior.HttpError(HTTP_SERVICE_UNAVAILABLE, UNAVAILABLE_BODY)
                    },
                )
            try {
                seedPairedSettings(env.settings)
                assertTrue(repo.sync.syncWithServer().isFailure)
                assertEquals(1, serverCalls.get())
                assertTrue(repo.sync.isServerInBackoff())

                seedDueFeed(env.database.dao(), FEED_ONE_ID, FEED_ONE_URL)
                val outcome =
                    repo.sync.syncWithLocalFallback(forceServerAttempt = false).getOrThrow()
                assertEquals(1, serverCalls.get())
                assertTrue(outcome is SyncFallbackOutcome.ServerUnreachablePolledLocally)
                val local = outcome as SyncFallbackOutcome.ServerUnreachablePolledLocally
                assertEquals(1, local.polledSourceCount)
                assertTrue(
                    env.database.dao().loadAllPreviewItemsForTest().any {
                        it.url == ARTICLE_ONE_URL
                    }
                )
            } finally {
                env.close()
            }
        }

    @Test
    internal fun `unpaired server returns UnpairedPolledLocally banner or fails when pairing is required`() =
        runTest {
            val env = TestRocheEnv(tempDir, "fallback_unpaired_server.preferences_pb")
            val serverCalls = AtomicInteger(0)
            val repo =
                createPeerTestRepository(
                    env = env,
                    serverCallCount = serverCalls,
                    serverBehavior = { ServerBehavior.HealthyEmptyPeers },
                )
            try {
                env.settings.update {
                    it.copy(peerId = LOCAL_PEER_ID, serverUrl = SERVER_URL, bearerToken = "")
                }
                seedDueFeed(env.database.dao(), FEED_ONE_ID, FEED_ONE_URL)

                val outcome =
                    repo.sync
                        .syncWithLocalFallback(requirePairedWhenServerConfigured = false)
                        .getOrThrow()
                assertEquals(0, serverCalls.get())
                assertTrue(outcome is SyncFallbackOutcome.UnpairedPolledLocally)
                val unpaired = outcome as SyncFallbackOutcome.UnpairedPolledLocally
                assertEquals(1, unpaired.polledSourceCount)
                assertTrue(
                    env.database.dao().loadAllPreviewItemsForTest().any {
                        it.url == ARTICLE_ONE_URL
                    }
                )
                assertEquals(
                    "Not paired · Refreshed 1 feed",
                    formatSyncFallbackBanner(
                        outcome = unpaired,
                        hasActiveBoards = false,
                        errorPolicy = SyncErrorPolicy.SHOW_BANNER,
                    ),
                )
                assertNull(
                    formatSyncFallbackBanner(
                        outcome = unpaired,
                        hasActiveBoards = false,
                        errorPolicy = SyncErrorPolicy.SILENT,
                    )
                )

                val required =
                    repo.sync.syncWithLocalFallback(requirePairedWhenServerConfigured = true)
                assertTrue(required.isFailure)
                assertEquals(
                    "Pair device in Settings before syncing",
                    required.exceptionOrNull()?.message,
                )
                assertEquals(0, serverCalls.get())
            } finally {
                env.close()
            }
        }

    @Test
    internal fun `pollDueFeedsOnDeviceNow triggers async notifyLocalMutation without blocking when backgroundScope is provided`() =
        runTest {
            val env = TestRocheEnv(tempDir, "poll_on_device_async_notify.preferences_pb")
            val bgJob = SupervisorJob()
            val bgScope = CoroutineScope(bgJob + Dispatchers.Default)
            val serverCalls = AtomicInteger(0)
            val syncStarted = CompletableDeferred<Unit>()
            val allowSyncFinish = CompletableDeferred<Unit>()
            val repo =
                createPeerTestRepository(
                    env = env,
                    backgroundScope = bgScope,
                    serverCallCount = serverCalls,
                    serverBehavior = {
                        ServerBehavior.SuspendThenHealthy {
                            syncStarted.complete(Unit)
                            allowSyncFinish.await()
                        }
                    },
                )
            try {
                seedPairedSettings(env.settings)
                seedDueFeed(env.database.dao(), FEED_ONE_ID, FEED_ONE_URL)

                val polled = repo.sync.pollDueFeedsOnDeviceNow().getOrThrow()
                assertEquals(1, polled)
                assertTrue(
                    env.database.dao().loadAllPreviewItemsForTest().any {
                        it.url == ARTICLE_ONE_URL
                    }
                )
                assertFalse(allowSyncFinish.isCompleted)

                kotlinx.coroutines.withContext(Dispatchers.Default) {
                    withTimeout(ASYNC_WAIT_TIMEOUT_MS) { syncStarted.await() }
                }
                allowSyncFinish.complete(Unit)
                awaitBackgroundScopeIdle(bgJob)

                assertEquals(1, serverCalls.get())
                assertNull(repo.sync.syncStatus.value.lastError)
            } finally {
                allowSyncFinish.complete(Unit)
                bgJob.cancelAndJoin()
                env.close()
            }
        }
}

internal fun releaseEdgeCaseViewModel(viewModel: MainViewModel?) {
    viewModel?.let { vm ->
        vm.playerController.releaseController()
        runBlocking { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
    }
}
