package com.grayvines.roche.data

import androidx.lifecycle.viewModelScope
import com.grayvines.roche.data.boards.HackerNewsSection
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.remote.ApiProtocolException
import com.grayvines.roche.data.remote.HttpRequest
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpStatusException
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.PeerNodeDto
import com.grayvines.roche.data.remote.ProblemDetailsException
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.ResponseTooLargeException
import com.grayvines.roche.data.remote.RocheProblemTypes
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.remote.VpnTransportCheck
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.data.sync.NetworkTierProvider
import com.grayvines.roche.data.sync.ServerSyncBackoff
import com.grayvines.roche.data.sync.filterFreshActivePeers
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

internal const val SERVER_URL = "https://100.64.0.12:8080"
private const val PEER_SYNC_PATH = "/api/v1/sync/peer"
private const val PAIR_PATH = "/auth/pair"
internal const val BEARER_TOKEN = "paired-device-token"
internal const val REPAIRED_TOKEN = "repaired-device-token"
internal const val LOCAL_PEER_ID = "android-peer-1"
internal const val SERVER_PEER_ID = "server"
private const val DESKTOP_PEER_ID = "desktop-peer-1"
internal const val FEED_ONE_ID = "feed-local-one"
internal const val FEED_TWO_ID = "feed-local-two"
internal const val FEED_ONE_URL = "https://blog.example.com/rss.xml"
internal const val FEED_TWO_URL = "https://notes.example.com/rss.xml"
internal const val ARTICLE_ONE_URL = "https://blog.example.com/posts/offline-first"
internal const val ARTICLE_TWO_URL = "https://notes.example.com/posts/local-second"
private const val HN_BOARD_URL = "https://news.ycombinator.com/"
private const val HN_ITEM_ONE_URL = "https://hacker-news.firebaseio.com/v0/item/8001.json"
private const val HN_ITEM_TWO_URL = "https://hacker-news.firebaseio.com/v0/item/8002.json"
private const val HN_ITEM_THREE_URL = "https://hacker-news.firebaseio.com/v0/item/8003.json"
private const val HN_STORY_ONE_EXT_ID = "8001"
private const val HN_STORY_TWO_EXT_ID = "8002"
private const val HN_STORY_THREE_EXT_ID = "8003"
private const val HTTP_OK = 200
internal const val HTTP_UNAUTHORIZED = 401
private const val HTTP_FORBIDDEN = 403
private const val HTTP_NOT_FOUND = 404
private const val HTTP_TOO_MANY_REQUESTS = 429
private const val HTTP_BAD_GATEWAY = 502
internal const val HTTP_SERVICE_UNAVAILABLE = 503
internal const val INITIAL_CLOCK_MS = 1_780_000_000_000L
private const val BACKOFF_STEP_1_MS = 30_000L
private const val BACKOFF_STEP_2_MS = 60_000L
private const val BACKOFF_STEP_3_MS = 120_000L
private const val BACKOFF_STEP_4_MS = 240_000L
private const val BACKOFF_CAP_MS = 300_000L
private const val TEN_SECONDS_MS = 10_000L
private const val STALE_PEER_ADVANCE_MS = 121L * 60_000L
private const val HIGH_SERVER_WEIGHT = 10.0
private const val DESKTOP_PEER_WEIGHT = 5.0
private const val SAMPLE_MAX_BYTES = 1_024L
private const val EXPECTED_THREE_ATTEMPTS = 3
private const val PROBLEM_TITLE_ERROR = "Error"
private const val PROBLEM_DETAIL_ERROR = "Server error"
internal const val UNAVAILABLE_BODY = "unavailable"
private const val HN_STORIES_ONE_JSON = "[8001]"
internal const val TOKEN_INVALID_BODY =
    """{"type":"${RocheProblemTypes.TOKEN_INVALID}","title":"Unauthorized","detail":"Revoked"}"""
private const val FORBIDDEN_BODY =
    """{"type":"about:blank","title":"Forbidden","detail":"Access denied"}"""
private const val FEED_ONE_RSS_XML =
    """<?xml version="1.0" encoding="UTF-8"?><rss version="2.0"><channel><title>Example Blog</title><link>https://blog.example.com/</link><item><title>Offline First Post</title><link>$ARTICLE_ONE_URL</link><description>Local RSS summary</description></item></channel></rss>"""
private const val FEED_TWO_RSS_XML =
    """<?xml version="1.0" encoding="UTF-8"?><rss version="2.0"><channel><title>Notes Blog</title><link>https://notes.example.com/</link><item><title>Local Second Post</title><link>$ARTICLE_TWO_URL</link><description>Second RSS summary</description></item></channel></rss>"""
private const val HN_ITEM_ONE_JSON =
    """{"id":8001,"title":"Local HN Story One","url":"https://hn.example.com/1","by":"alice","score":120,"descendants":15,"time":1730000000}"""
private const val HN_ITEM_TWO_JSON =
    """{"id":8002,"title":"Local HN Story Two","url":"https://hn.example.com/2","by":"bob","score":210,"descendants":42,"time":1730000100}"""
private const val HN_ITEM_THREE_JSON =
    """{"id":8003,"title":"Local HN Story Three","url":"https://hn.example.com/3","by":"carol","score":305,"descendants":88,"time":1730000200}"""

@OptIn(ExperimentalCoroutinesApi::class)
class PeerIndependenceSyncFallbackTest {
    @TempDir lateinit var tempDir: File

    @Test
    internal fun `ServerSyncBackoff follows exponential schedule with 300s cap and resets cleanly`() {
        var nowMs = INITIAL_CLOCK_MS
        val backoff = ServerSyncBackoff { nowMs }

        assertFalse(backoff.isInBackoff())
        assertEquals(0, backoff.failureCount())

        val expectedSchedule =
            listOf(
                BACKOFF_STEP_1_MS,
                BACKOFF_STEP_2_MS,
                BACKOFF_STEP_3_MS,
                BACKOFF_STEP_4_MS,
                BACKOFF_CAP_MS,
                BACKOFF_CAP_MS,
            )
        expectedSchedule.forEachIndexed { index, expectedDelayMs ->
            assertEquals(expectedDelayMs, backoff.recordFailure())
            assertEquals(index + 1, backoff.failureCount())
            assertTrue(backoff.isInBackoff())

            nowMs += expectedDelayMs - 1L
            assertTrue(backoff.isInBackoff())

            nowMs += 1L
            assertFalse(backoff.isInBackoff())

            nowMs += 1L
            assertFalse(backoff.isInBackoff())
        }

        assertEquals(BACKOFF_CAP_MS, backoff.recordFailure())
        assertTrue(backoff.isInBackoff())

        backoff.reset()
        assertFalse(backoff.isInBackoff())
        assertEquals(0, backoff.failureCount())
        assertEquals(BACKOFF_STEP_1_MS, backoff.recordFailure())
    }

    @Test
    internal fun `filterFreshActivePeers drops offline stale and unparseable peers while keeping fresh ones`() {
        val nowInstant = Instant.parse("2026-06-01T12:00:00Z")
        val peers =
            listOf(
                PeerNodeDto(
                    peerId = "fresh-wifi",
                    networkTier = NetworkTier.WIFI.wireValue,
                    lastSeenAt = "2026-06-01T11:30:00Z",
                ),
                PeerNodeDto(
                    peerId = "boundary-wired",
                    networkTier = NetworkTier.WIRED.wireValue,
                    lastSeenAt = "2026-06-01T10:00:00Z",
                ),
                PeerNodeDto(
                    peerId = "stale-peer",
                    networkTier = NetworkTier.WIFI.wireValue,
                    lastSeenAt = "2026-06-01T09:59:59Z",
                ),
                PeerNodeDto(
                    peerId = "offline-lower",
                    networkTier = NetworkTier.OFFLINE.wireValue,
                    lastSeenAt = "2026-06-01T11:59:00Z",
                ),
                PeerNodeDto(
                    peerId = "offline-upper",
                    networkTier = "OFFLINE",
                    lastSeenAt = "2026-06-01T11:59:00Z",
                ),
                PeerNodeDto(
                    peerId = "bad-timestamp",
                    networkTier = NetworkTier.WIFI.wireValue,
                    lastSeenAt = "not-an-iso-timestamp",
                ),
                PeerNodeDto(
                    peerId = "blank-timestamp",
                    networkTier = NetworkTier.WIFI.wireValue,
                    lastSeenAt = "",
                ),
            )

        val keptIds =
            filterFreshActivePeers(peers = peers, nowEpochSeconds = nowInstant.epochSecond).map {
                it.peerId
            }

        assertEquals(listOf("fresh-wifi", "boundary-wired"), keptIds)
    }

    @Test
    internal fun `isServerUnreachableFailure distinguishes transport and server errors from auth and protocol errors`() {
        val unreachableErrors =
            listOf(
                IOException("Connection refused"),
                HttpStatusException(HTTP_SERVICE_UNAVAILABLE),
                HttpStatusException(HTTP_BAD_GATEWAY),
                HttpStatusException(HTTP_TOO_MANY_REQUESTS),
                problemError(HTTP_SERVICE_UNAVAILABLE),
                problemError(HTTP_BAD_GATEWAY),
                problemError(HTTP_TOO_MANY_REQUESTS),
            )
        val nonUnreachableErrors =
            listOf(
                ApiProtocolException("Malformed JSON"),
                ResponseTooLargeException(SAMPLE_MAX_BYTES),
                HttpStatusException(HTTP_UNAUTHORIZED),
                HttpStatusException(HTTP_FORBIDDEN),
                HttpStatusException(HTTP_NOT_FOUND),
                problemError(HTTP_UNAUTHORIZED),
                problemError(HTTP_FORBIDDEN),
                problemError(HTTP_NOT_FOUND),
            )

        unreachableErrors.forEach { err ->
            assertTrue(isServerUnreachableFailure(err), "Expected unreachable for $err")
        }
        nonUnreachableErrors.forEach { err ->
            assertFalse(isServerUnreachableFailure(err), "Expected non-unreachable for $err")
        }
    }

    @Test
    internal fun `syncWithLocalFallback clears stale server peers and polls locally on 503 and IOException`() =
        runTest {
            val env = TestRocheEnv(tempDir, "fallback_503_io.preferences_pb")
            val serverMode = AtomicReference<ServerBehavior>(ServerBehavior.HealthyWithRemotePeers)
            val repo = createPeerTestRepository(env = env, serverBehavior = serverMode::get)
            try {
                seedPairedSettings(env.settings)

                assertTrue(repo.sync.syncWithServer().isSuccess)
                assertTrue(repo.sync.activePeers.value.any { it.peerId == SERVER_PEER_ID })

                seedDueFeed(env.database.dao(), FEED_ONE_ID, FEED_ONE_URL)
                serverMode.set(ServerBehavior.HttpError(HTTP_SERVICE_UNAVAILABLE, UNAVAILABLE_BODY))

                val outcome503 = repo.sync.syncWithLocalFallback().getOrThrow()
                assertTrue(outcome503 is SyncFallbackOutcome.ServerUnreachablePolledLocally)
                val local503 = outcome503 as SyncFallbackOutcome.ServerUnreachablePolledLocally
                assertEquals(1, local503.polledSourceCount)
                assertNotNull(repo.sync.syncStatus.value.lastError)
                assertFalse(repo.sync.syncStatus.value.isAuthError)
                assertTrue(repo.sync.activePeers.value.isEmpty())
                assertTrue(
                    env.database.dao().loadAllPreviewItemsForTest().any {
                        it.url == ARTICLE_ONE_URL
                    }
                )

                seedDueFeed(env.database.dao(), FEED_TWO_ID, FEED_TWO_URL)
                serverMode.set(ServerBehavior.ThrowIo("Connection timed out"))

                val outcomeIo =
                    repo.sync.syncWithLocalFallback(forceServerAttempt = true).getOrThrow()
                assertTrue(outcomeIo is SyncFallbackOutcome.ServerUnreachablePolledLocally)
                val localIo = outcomeIo as SyncFallbackOutcome.ServerUnreachablePolledLocally
                assertEquals(1, localIo.polledSourceCount)
                assertNotNull(repo.sync.syncStatus.value.lastError)
                assertFalse(repo.sync.syncStatus.value.isAuthError)
                assertTrue(
                    env.database.dao().loadAllPreviewItemsForTest().any {
                        it.url == ARTICLE_TWO_URL
                    }
                )
            } finally {
                env.close()
            }
        }

    @Test
    internal fun `syncWithLocalFallback skips Tailnet HTTP requests when VPN is off and recovers immediately when VPN returns`() =
        runTest {
            val env = TestRocheEnv(tempDir, "fallback_vpn_off.preferences_pb")
            val bgJob = SupervisorJob()
            val bgScope = CoroutineScope(bgJob + Dispatchers.Default)
            val vpnActive = AtomicBoolean(false)
            val serverCalls = AtomicInteger(0)
            val repo =
                createPeerTestRepository(
                    env = env,
                    vpnActive = vpnActive::get,
                    backgroundScope = bgScope,
                    serverCallCount = serverCalls,
                    serverBehavior = { ServerBehavior.HealthyWithRemotePeers },
                )
            try {
                seedPairedSettings(env.settings)
                seedDueFeed(env.database.dao(), FEED_ONE_ID, FEED_ONE_URL)

                val outcome = repo.sync.syncWithLocalFallback().getOrThrow()
                assertEquals(0, serverCalls.get())
                assertTrue(outcome is SyncFallbackOutcome.ServerUnreachablePolledLocally)
                val fallback = outcome as SyncFallbackOutcome.ServerUnreachablePolledLocally
                assertEquals(1, fallback.polledSourceCount)
                assertFalse(repo.sync.isServerInBackoff())
                assertFalse(repo.sync.syncStatus.value.isAuthError)
                assertNotNull(repo.sync.syncStatus.value.lastError)
                assertTrue(repo.sync.activePeers.value.isEmpty())
                assertTrue(
                    env.database.dao().loadAllPreviewItemsForTest().any {
                        it.url == ARTICLE_ONE_URL
                    }
                )

                vpnActive.set(true)
                assertTrue(repo.sync.canAttemptServerAutoRequest(env.settings.settings.first()))
                repo.sync.notifyLocalMutation()
                awaitBackgroundScopeIdle(bgJob)

                assertEquals(1, serverCalls.get())
                assertNull(repo.sync.syncStatus.value.lastError)
                assertTrue(repo.sync.activePeers.value.any { it.peerId == SERVER_PEER_ID })
            } finally {
                bgJob.cancelAndJoin()
                env.close()
            }
        }

    @Test
    internal fun `syncWithLocalFallback fails on 401 and 403 without local fallback and suppresses background sync until repaired`() =
        runTest {
            val env = TestRocheEnv(tempDir, "fallback_auth_err.preferences_pb")
            val bgJob = SupervisorJob()
            val bgScope = CoroutineScope(bgJob + Dispatchers.Default)
            val serverCalls = AtomicInteger(0)
            val rssCalls = AtomicInteger(0)
            val serverMode =
                AtomicReference<ServerBehavior>(
                    ServerBehavior.HttpError(HTTP_UNAUTHORIZED, TOKEN_INVALID_BODY)
                )
            val repo =
                createPeerTestRepository(
                    env = env,
                    backgroundScope = bgScope,
                    serverCallCount = serverCalls,
                    rssCallCount = rssCalls,
                    serverBehavior = serverMode::get,
                )
            try {
                seedPairedSettings(env.settings)
                seedDueFeed(env.database.dao(), FEED_ONE_ID, FEED_ONE_URL)

                val auth401 = repo.sync.syncWithLocalFallback()
                assertTrue(auth401.isFailure)
                assertEquals(0, rssCalls.get())
                assertTrue(repo.sync.syncStatus.value.isAuthError)
                assertTrue(repo.sync.isServerInBackoff())
                assertEquals(1, serverCalls.get())

                repo.sync.notifyLocalMutation()
                awaitBackgroundScopeIdle(bgJob)
                assertEquals(1, serverCalls.get())

                val pairResult = repo.sync.pairWithCode(SERVER_URL, "123456", "Pixel Test")
                assertTrue(pairResult.isSuccess)
                assertFalse(repo.sync.syncStatus.value.isAuthError)
                assertFalse(repo.sync.isServerInBackoff())

                serverMode.set(ServerBehavior.HttpError(HTTP_FORBIDDEN, FORBIDDEN_BODY))
                val auth403 = repo.sync.syncWithLocalFallback()
                assertTrue(auth403.isFailure)
                assertEquals(0, rssCalls.get())
                assertTrue(repo.sync.syncStatus.value.isAuthError)
                assertTrue(repo.sync.isServerInBackoff())
            } finally {
                bgJob.cancelAndJoin()
                env.close()
            }
        }

    @Test
    internal fun `notifyLocalMutation respects fake clock backoff window and resets on forced recovery`() =
        runTest {
            val env = TestRocheEnv(tempDir, "mutation_backoff_clock.preferences_pb")
            val bgJob = SupervisorJob()
            val bgScope = CoroutineScope(bgJob + Dispatchers.Default)
            val serverCalls = AtomicInteger(0)
            var nowMs = INITIAL_CLOCK_MS
            val serverMode =
                AtomicReference<ServerBehavior>(ServerBehavior.ThrowIo("Server unavailable"))
            val repo =
                createPeerTestRepository(
                    env = env,
                    backgroundScope = bgScope,
                    clockMs = { nowMs },
                    serverCallCount = serverCalls,
                    serverBehavior = serverMode::get,
                )
            try {
                seedPairedSettings(env.settings)

                repo.sync.notifyLocalMutation()
                awaitBackgroundScopeIdle(bgJob)
                assertEquals(1, serverCalls.get())
                assertTrue(repo.sync.isServerInBackoff())
                assertNotNull(repo.sync.syncStatus.value.lastError)

                nowMs += BACKOFF_STEP_1_MS - 1L
                repo.sync.notifyLocalMutation()
                awaitBackgroundScopeIdle(bgJob)
                repo.sync.notifyLocalMutation()
                awaitBackgroundScopeIdle(bgJob)
                assertEquals(1, serverCalls.get())

                nowMs += 1L
                assertFalse(repo.sync.isServerInBackoff())
                repo.sync.notifyLocalMutation()
                awaitBackgroundScopeIdle(bgJob)
                assertEquals(2, serverCalls.get())
                assertTrue(repo.sync.isServerInBackoff())

                nowMs += TEN_SECONDS_MS
                assertTrue(repo.sync.isServerInBackoff())
                serverMode.set(ServerBehavior.HealthyEmptyPeers)

                val recovered =
                    repo.sync.syncWithLocalFallback(forceServerAttempt = true).getOrThrow()
                assertTrue(recovered is SyncFallbackOutcome.SyncedWithServer)
                assertEquals(EXPECTED_THREE_ATTEMPTS, serverCalls.get())
                assertNull(repo.sync.syncStatus.value.lastError)
                assertFalse(repo.sync.isServerInBackoff())
            } finally {
                bgJob.cancelAndJoin()
                env.close()
            }
        }

    @Test
    internal fun `refreshFeed refreshBoard and refreshAllBoards succeed locally despite failing or backed off server`() =
        runTest {
            val env = TestRocheEnv(tempDir, "nonblocking_refresh.preferences_pb")
            val bgJob = SupervisorJob()
            val bgScope = CoroutineScope(bgJob + Dispatchers.Default)
            val serverCalls = AtomicInteger(0)
            val hnStoriesJson = AtomicReference(HN_STORIES_ONE_JSON)
            val repo =
                createPeerTestRepository(
                    env = env,
                    backgroundScope = bgScope,
                    serverCallCount = serverCalls,
                    hnStoriesJson = hnStoriesJson::get,
                    serverBehavior = { ServerBehavior.ThrowIo("Tailnet host unreachable") },
                )
            try {
                seedDueFeed(env.database.dao(), FEED_ONE_ID, FEED_ONE_URL)
                val board =
                    repo.boards.createBoard(BoardAdapterType.HACKER_NEWS, HN_BOARD_URL).getOrThrow()
                awaitBackgroundScopeIdle(bgJob)
                assertEquals(0, serverCalls.get())

                seedPairedSettings(env.settings)

                assertTrue(repo.feeds.refreshFeed(FEED_ONE_ID).isSuccess)
                assertTrue(
                    env.database.dao().loadAllPreviewItemsForTest().any {
                        it.url == ARTICLE_ONE_URL
                    }
                )
                awaitBackgroundScopeIdle(bgJob)
                assertEquals(1, serverCalls.get())
                assertTrue(repo.sync.isServerInBackoff())

                hnStoriesJson.set("[8001, 8002]")
                assertTrue(repo.boards.refreshBoard(board.id).isSuccess)
                awaitBackgroundScopeIdle(bgJob)
                assertEquals(1, serverCalls.get())
                val singleIds =
                    env.database.dao().getBoardItemsForBoard(board.id).map { it.externalId }
                assertTrue(HN_STORY_ONE_EXT_ID in singleIds && HN_STORY_TWO_EXT_ID in singleIds)

                repo.sync.resetServerBackoff()
                hnStoriesJson.set("[8001, 8002, 8003]")
                assertEquals(1, repo.boards.refreshAllBoards().getOrThrow())
                val allIds =
                    env.database.dao().getBoardItemsForBoard(board.id).map { it.externalId }
                assertTrue(HN_STORY_THREE_EXT_ID in allIds)
                awaitBackgroundScopeIdle(bgJob)
                assertEquals(2, serverCalls.get())
            } finally {
                bgJob.cancelAndJoin()
                env.close()
            }
        }

    @Test
    internal fun `runBackgroundPeerSyncAndPoll clears stale high weight server peer and polls due feeds locally`() =
        runTest {
            val env = TestRocheEnv(tempDir, "bg_peer_sync_fallback.preferences_pb")
            val serverMode = AtomicReference<ServerBehavior>(ServerBehavior.HealthyWithRemotePeers)
            val repo = createPeerTestRepository(env = env, serverBehavior = serverMode::get)
            try {
                seedPairedSettings(env.settings)
                assertTrue(repo.sync.syncWithServer().isSuccess)
                assertTrue(repo.sync.activePeers.value.any { it.peerId == SERVER_PEER_ID })

                seedDueFeed(env.database.dao(), FEED_ONE_ID, FEED_ONE_URL)
                serverMode.set(ServerBehavior.ThrowIo("Server unreachable"))

                val polled = repo.sync.runBackgroundPeerSyncAndPoll().getOrThrow()
                assertEquals(1, polled)
                assertTrue(repo.sync.activePeers.value.isEmpty())
                assertTrue(repo.sync.isServerInBackoff())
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
    internal fun `pollDueFeedsOnDeviceNow ignores stale and errored server peers to poll locally`() =
        runTest {
            val env = TestRocheEnv(tempDir, "poll_on_device_stale_errored.preferences_pb")
            var nowMs = System.currentTimeMillis()
            val peerSeenIso = Instant.ofEpochMilli(nowMs).truncatedTo(ChronoUnit.SECONDS).toString()
            val serverMode =
                AtomicReference<ServerBehavior>(
                    ServerBehavior.HealthyWithRemotePeersAt(peerSeenIso)
                )
            val repo =
                createPeerTestRepository(
                    env = env,
                    clockMs = { nowMs },
                    serverBehavior = serverMode::get,
                )
            try {
                seedPairedSettings(env.settings)
                assertTrue(repo.sync.syncWithServer().isSuccess)
                assertTrue(repo.sync.activePeers.value.any { it.peerId == SERVER_PEER_ID })

                seedDueFeed(env.database.dao(), FEED_ONE_ID, FEED_ONE_URL)
                assertEquals(0, repo.sync.pollDueFeedsOnDeviceNow().getOrThrow())

                nowMs += STALE_PEER_ADVANCE_MS
                serverMode.set(ServerBehavior.HttpError(HTTP_SERVICE_UNAVAILABLE, UNAVAILABLE_BODY))
                assertEquals(1, repo.sync.pollDueFeedsOnDeviceNow().getOrThrow())
                assertTrue(
                    env.database.dao().loadAllPreviewItemsForTest().any {
                        it.url == ARTICLE_ONE_URL
                    }
                )
                assertTrue(repo.sync.isServerInBackoff())

                seedDueFeed(env.database.dao(), FEED_TWO_ID, FEED_TWO_URL)
                assertEquals(1, repo.sync.pollDueFeedsOnDeviceNow().getOrThrow())
                assertTrue(
                    env.database.dao().loadAllPreviewItemsForTest().any {
                        it.url == ARTICLE_TWO_URL
                    }
                )
            } finally {
                env.close()
            }
        }

    @Test
    internal fun `MainViewModel ManualRefresh polls local feeds and shows server unreachable banner`() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher())
            val env = TestRocheEnv(tempDir, "vm_manual_refresh_fallback.preferences_pb")
            val repo =
                createPeerTestRepository(
                    env = env,
                    serverBehavior = {
                        ServerBehavior.HttpError(HTTP_SERVICE_UNAVAILABLE, UNAVAILABLE_BODY)
                    },
                )
            var viewModel: MainViewModel? = null
            try {
                seedPairedSettings(env.settings)
                seedDueFeed(env.database.dao(), FEED_ONE_ID, FEED_ONE_URL)
                val vm = MainViewModel(repository = repo, settingsRepository = env.settings)
                viewModel = vm
                val feedsJob = collectInBackground(vm.feedsState)
                val shellJob = collectInBackground(vm.shellState)
                val inboxJob = collectInBackground(vm.inboxState)

                vm.feedsState.first { state -> state.feeds.any { it.id == FEED_ONE_ID } }
                vm.dispatch(MainAction.ManualRefresh)

                val settled =
                    vm.shellState.first { state ->
                        !state.isSyncing && state.statusBanner != null
                    }
                assertEquals("Server unreachable · Refreshed 1 feed", settled.statusBanner)
                assertFalse(settled.statusBanner.orEmpty().startsWith("Sync offline"))
                val withEntries =
                    vm.inboxState.first { state ->
                        !state.isManualRefreshing &&
                            state.allEntries.any { it.url == ARTICLE_ONE_URL }
                    }
                assertTrue(withEntries.allEntries.any { it.url == ARTICLE_ONE_URL })
                assertNotNull(repo.sync.syncStatus.value.lastError)
                assertFalse(repo.sync.syncStatus.value.isAuthError)

                feedsJob.cancel()
                shellJob.cancel()
                inboxJob.cancel()
            } finally {
                viewModel?.let { vm ->
                    vm.playerController.releaseController()
                    runBlocking { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
                }
                env.close()
                Dispatchers.resetMain()
            }
        }
}

internal sealed interface ServerBehavior {
    data object HealthyEmptyPeers : ServerBehavior

    data object HealthyWithRemotePeers : ServerBehavior

    data class HealthyWithRemotePeersAt(val lastSeenAtIso: String) : ServerBehavior

    data class SuspendThenHealthy(val onStart: suspend () -> Unit) : ServerBehavior

    data class HttpError(val statusCode: Int, val body: String) : ServerBehavior

    data class ThrowIo(val message: String) : ServerBehavior
}

internal fun createPeerTestRepository(
    env: TestRocheEnv,
    vpnActive: () -> Boolean = { true },
    networkTier: () -> NetworkTier = { NetworkTier.WIFI },
    backgroundScope: CoroutineScope? = null,
    clockMs: () -> Long = System::currentTimeMillis,
    serverCallCount: AtomicInteger = AtomicInteger(0),
    rssCallCount: AtomicInteger = AtomicInteger(0),
    hnStoriesJson: () -> String = { HN_STORIES_ONE_JSON },
    mutationDebounceMs: Long = 0L,
    serverBehavior: () -> ServerBehavior,
): RocheRepository {
    val transport =
        buildPeerTestTransport(
            serverCallCount = serverCallCount,
            rssCallCount = rssCallCount,
            hnStoriesJson = hnStoriesJson,
            serverBehavior = serverBehavior,
        )
    val networkTierProvider =
        object : NetworkTierProvider {
            override fun currentNetworkTier(): NetworkTier = networkTier()

            override fun isVpnTransportActive(): Boolean = vpnActive()
        }
    return RocheRepository.create(
        database = env.database,
        serverApi = RocheServerApi(vpnCheck = VpnTransportCheck(vpnActive), transport = transport),
        settings = env.settings,
        networkTierProvider = networkTierProvider,
        backgroundScope = backgroundScope,
        publicWebFetcher = PublicWebFetcher(transport),
        clockMs = clockMs,
        mutationDebounceMs = mutationDebounceMs,
    )
}

internal fun buildPeerTestTransport(
    serverCallCount: AtomicInteger,
    rssCallCount: AtomicInteger,
    hnStoriesJson: () -> String,
    serverBehavior: () -> ServerBehavior,
): HttpTransport = HttpTransport { request ->
    when (request.url) {
        "$SERVER_URL$PAIR_PATH" -> HttpResponse(HTTP_OK, """{"token":"$REPAIRED_TOKEN"}""")
        "$SERVER_URL$PEER_SYNC_PATH" ->
            handlePeerSyncRequest(request, serverCallCount, serverBehavior())
        FEED_ONE_URL -> serveRssResponse(rssCallCount, FEED_ONE_RSS_XML)
        FEED_TWO_URL -> serveRssResponse(rssCallCount, FEED_TWO_RSS_XML)
        HackerNewsSection.TOP.apiStoriesUrl -> HttpResponse(HTTP_OK, hnStoriesJson())
        HN_ITEM_ONE_URL -> HttpResponse(HTTP_OK, HN_ITEM_ONE_JSON)
        HN_ITEM_TWO_URL -> HttpResponse(HTTP_OK, HN_ITEM_TWO_JSON)
        HN_ITEM_THREE_URL -> HttpResponse(HTTP_OK, HN_ITEM_THREE_JSON)
        else -> HttpResponse(HTTP_NOT_FOUND, "not found")
    }
}

private fun serveRssResponse(rssCallCount: AtomicInteger, body: String): HttpResponse {
    rssCallCount.incrementAndGet()
    return HttpResponse(HTTP_OK, body)
}

internal suspend fun handlePeerSyncRequest(
    request: HttpRequest,
    serverCallCount: AtomicInteger,
    behavior: ServerBehavior,
): HttpResponse {
    check(request.method == "POST") { "Unexpected method: ${request.method}" }
    serverCallCount.incrementAndGet()
    return when (behavior) {
        ServerBehavior.HealthyEmptyPeers -> HttpResponse(HTTP_OK, buildPeerSyncResponseJson())
        ServerBehavior.HealthyWithRemotePeers -> buildHealthyRemotePeersResponse()
        is ServerBehavior.HealthyWithRemotePeersAt ->
            HttpResponse(
                HTTP_OK,
                buildPeerSyncResponseJson(remotePeersSeenAtIso = behavior.lastSeenAtIso),
            )
        is ServerBehavior.SuspendThenHealthy -> suspendThenHealthyResponse(behavior)
        is ServerBehavior.HttpError -> HttpResponse(behavior.statusCode, behavior.body)
        is ServerBehavior.ThrowIo -> throw IOException(behavior.message)
    }
}

private suspend fun suspendThenHealthyResponse(
    behavior: ServerBehavior.SuspendThenHealthy
): HttpResponse {
    behavior.onStart()
    return HttpResponse(HTTP_OK, buildPeerSyncResponseJson())
}

private fun buildHealthyRemotePeersResponse(): HttpResponse {
    val nowIso = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString()
    return HttpResponse(HTTP_OK, buildPeerSyncResponseJson(remotePeersSeenAtIso = nowIso))
}

internal fun buildPeerSyncResponseJson(remotePeersSeenAtIso: String? = null): String {
    val peersJson =
        if (remotePeersSeenAtIso == null) {
            "[]"
        } else {
            """[{"peer_id":"$SERVER_PEER_ID","device_name":"Home Server","network_tier":"wired","weight":$HIGH_SERVER_WEIGHT,"last_seen_at":"$remotePeersSeenAtIso"},""" +
                """{"peer_id":"$DESKTOP_PEER_ID","device_name":"Desktop","network_tier":"wired","weight":$DESKTOP_PEER_WEIGHT,"last_seen_at":"$remotePeersSeenAtIso"}]"""
        }
    return """{"server_peer_id":"$SERVER_PEER_ID","sync_seq":1,"server_hlc":"001780000001000-0000-server","sync_timestamp":"2026-06-01T12:00:00Z","active_peers":$peersJson,"entries":[],"collection_entries":[],"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":[]}"""
}

internal suspend fun seedPairedSettings(settings: SettingsRepository) {
    settings.update {
        it.copy(
            peerId = LOCAL_PEER_ID,
            serverUrl = SERVER_URL,
            bearerToken = BEARER_TOKEN,
        )
    }
}

internal suspend fun seedDueFeed(dao: RocheDao, feedId: String, feedUrl: String) {
    dao.upsertFeed(
        FeedRow(
            id = feedId,
            title = "Blog $feedId",
            url = feedUrl,
            lastPolled = null,
            lastPolledBy = SERVER_PEER_ID,
        ),
        markDirty = false,
    )
}

internal fun problemError(statusCode: Int): ProblemDetailsException =
    ProblemDetailsException(statusCode, PROBLEM_TITLE_ERROR, PROBLEM_DETAIL_ERROR)

internal suspend fun awaitBackgroundScopeIdle(parentJob: Job) {
    var children = parentJob.children.toList()
    while (children.isNotEmpty()) {
        children.forEach { it.join() }
        children = parentJob.children.toList()
    }
}
