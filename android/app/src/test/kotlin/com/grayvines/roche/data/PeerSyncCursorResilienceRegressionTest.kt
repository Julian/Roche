package com.grayvines.roche.data

import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.data.local.LocalSyncFlagEntity
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.sync.CooperativePollBatchThrottle
import com.grayvines.roche.data.sync.FLAG_LAST_PEER_SYNC_CURSOR
import com.grayvines.roche.data.sync.FLAG_PENDING_RESET_MODE
import com.grayvines.roche.data.sync.IncompleteSyncException
import com.grayvines.roche.data.sync.MultiPageThrottleGuard
import com.grayvines.roche.data.sync.PeerSyncCoordinator
import com.grayvines.roche.data.sync.PersistedSyncCursorRecord
import com.grayvines.roche.data.sync.SyncEntityKind
import com.grayvines.roche.data.sync.SyncPhase
import com.grayvines.roche.data.sync.SyncProgressState
import com.grayvines.roche.data.sync.normalizeSyncCursorOrigin
import com.grayvines.roche.data.sync.resolveStartingSyncCursor
import com.grayvines.roche.ui.settings.ConfigSaveFeedback
import com.grayvines.roche.ui.settings.SettingsFeatureModel
import com.grayvines.roche.ui.shell.MainAction
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PeerSyncCursorResilienceRegressionTest {
    @TempDir lateinit var tempDir: File

    private lateinit var env: TestRocheEnv

    @BeforeEach
    fun setUp() {
        env = TestRocheEnv(tempDir, "peer_sync_cursor_resilience.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        env.close()
    }

    @Test
    fun `double crash recovery preserves original DataStore baseCursor across recovered pages`() =
        runTest {
            configureServer(cursor = "50")
            val dao = env.database.dao()
            val origin = normalizeSyncCursorOrigin(SERVER_A_URL)
            dao.upsertLocalSyncFlag(
                LocalSyncFlagEntity(
                    FLAG_LAST_PEER_SYNC_CURSOR,
                    PersistedSyncCursorRecord(origin, baseCursor = "50", committedCursor = "300")
                        .encode(),
                )
            )
            val seenSinceSeqs = CopyOnWriteArrayList<Long>()
            val midSyncRecord = AtomicReference<PersistedSyncCursorRecord?>(null)
            val recoveredAfterSecondCrash = AtomicReference<Long?>(null)
            val cursorUpdates = CopyOnWriteArrayList<String>()

            val coordinator =
                PeerSyncCoordinator(
                    dao = dao,
                    writeLock = env.database.writeLock,
                    serverApi =
                        tailnetServerApi { req ->
                            val sinceSeq = extractSinceSeq(req.body)
                            seenSinceSeqs.add(sinceSeq)
                            if (sinceSeq == 400L) {
                                midSyncRecord.set(
                                    PersistedSyncCursorRecord.parse(
                                        dao.getLocalSyncFlag(FLAG_LAST_PEER_SYNC_CURSOR)
                                    )
                                )
                                recoveredAfterSecondCrash.set(
                                    resolveStartingSyncCursor(
                                            dao = dao,
                                            settings = env.settings.settings.first(),
                                            sinceSeqOverride = null,
                                        )
                                        .startingSinceSeq
                                )
                            }
                            val nextSeq = sinceSeq + 100L
                            HttpResponse(
                                statusCode = 200,
                                body = buildPageJson(nextSeq, hasMore = nextSeq < 500L),
                            )
                        },
                    catalogStore = env.repository.catalog,
                    onSyncCursorUpdated = { cursor ->
                        cursorUpdates.add(cursor)
                        env.settings.update { it.copy(lastPeerSyncCursor = cursor) }
                    },
                )

            coordinator.syncAndCooperativePoll(
                currentSettings = env.settings.settings.first(),
                includeCooperativePoll = false,
            )

            assertEquals(listOf(300L, 400L), seenSinceSeqs.toList())
            assertEquals(
                PersistedSyncCursorRecord(origin, baseCursor = "50", committedCursor = "400"),
                midSyncRecord.get(),
            )
            assertEquals(400L, recoveredAfterSecondCrash.get())
            assertEquals(listOf("500"), cursorUpdates.toList())
            assertEquals("500", env.settings.settings.first().lastPeerSyncCursor)
            assertNull(dao.getLocalSyncFlag(FLAG_LAST_PEER_SYNC_CURSOR))
        }

    @Test
    fun `mid-sync reset_required on Page 2 persists reset atomically mirrors zero and crash-recovers zero`() =
        runTest {
            val dao = env.database.dao()
            val origin = normalizeSyncCursorOrigin(SERVER_A_URL)
            configureServer(cursor = "10")

            // Crash before DataStore mirrored reset "0" recovers "0" on restart
            dao.upsertLocalSyncFlag(
                LocalSyncFlagEntity(
                    FLAG_LAST_PEER_SYNC_CURSOR,
                    PersistedSyncCursorRecord(origin, baseCursor = "10", committedCursor = "0")
                        .encode(),
                )
            )
            val recoveredReset =
                resolveStartingSyncCursor(
                    dao = dao,
                    settings = env.settings.settings.first(),
                    sinceSeqOverride = null,
                )
            assertEquals("0", recoveredReset.effectiveCursor)
            assertEquals(0L, recoveredReset.startingSinceSeq)
            assertTrue(recoveredReset.recoveredFromSqlite)
            dao.deleteLocalSyncFlag(FLAG_LAST_PEER_SYNC_CURSOR)

            // Live mid-sync reset_required on Page 2
            val seenSinceSeqs = CopyOnWriteArrayList<Long>()
            val cursorUpdates = CopyOnWriteArrayList<String>()
            val pendingResetFlagAtRetry = AtomicReference<String?>(null)
            val sqliteCursorFlagAtRetry = AtomicReference<String?>(null)
            var callIndex = 0

            val coordinator =
                PeerSyncCoordinator(
                    dao = dao,
                    writeLock = env.database.writeLock,
                    serverApi =
                        tailnetServerApi { req ->
                            callIndex += 1
                            val sinceSeq = extractSinceSeq(req.body)
                            seenSinceSeqs.add(sinceSeq)
                            if (callIndex == 3) {
                                pendingResetFlagAtRetry.set(
                                    dao.getLocalSyncFlag(FLAG_PENDING_RESET_MODE)
                                )
                                sqliteCursorFlagAtRetry.set(
                                    dao.getLocalSyncFlag(FLAG_LAST_PEER_SYNC_CURSOR)
                                )
                            }
                            val body =
                                when (callIndex) {
                                    1 -> buildPageJson(20L, hasMore = true)
                                    2 -> buildResetResponseJson("compacted")
                                    else -> buildPageJson(30L, hasMore = false)
                                }
                            HttpResponse(statusCode = 200, body = body)
                        },
                    catalogStore = env.repository.catalog,
                    onSyncCursorUpdated = { cursor ->
                        cursorUpdates.add(cursor)
                        env.settings.update { it.copy(lastPeerSyncCursor = cursor) }
                    },
                )

            coordinator.syncAndCooperativePoll(
                currentSettings = env.settings.settings.first(),
                includeCooperativePoll = false,
            )

            assertEquals(listOf(10L, 20L, 0L), seenSinceSeqs.toList())
            assertNotNull(pendingResetFlagAtRetry.get())
            assertNull(sqliteCursorFlagAtRetry.get())
            assertEquals(listOf("0", "30"), cursorUpdates.toList())
            assertEquals("30", env.settings.settings.first().lastPeerSyncCursor)
            assertNull(dao.getLocalSyncFlag(FLAG_LAST_PEER_SYNC_CURSOR))
        }

    @Test
    fun `cancelling mid-Page-2 with Page-3 prefetch in flight mirrors Page-2 cursor once and cancels Page 3`() =
        runTest {
            configureServer(cursor = "0")
            val cursorUpdates = CopyOnWriteArrayList<String>()
            val page3StartedLatch = CountDownLatch(1)
            val cancelIssuedLatch = CountDownLatch(1)
            val page3Cancelled = CompletableDeferred<Unit>()
            val neverFinish = CompletableDeferred<Unit>()
            val page2ReconcilingReady = CompletableDeferred<Unit>()
            val cancelledOnce = AtomicBoolean(false)

            val coordinator =
                PeerSyncCoordinator(
                    dao = env.database.dao(),
                    writeLock = env.database.writeLock,
                    serverApi =
                        cancellablePage3Api(
                            page3StartedLatch = page3StartedLatch,
                            neverFinish = neverFinish,
                            page3Cancelled = page3Cancelled,
                        ),
                    catalogStore = env.repository.catalog,
                    onProgressUpdated = { state ->
                        if (
                            isPage2ItemsPullProgress(state) &&
                                cancelledOnce.compareAndSet(false, true)
                        ) {
                            assertTrue(
                                page3StartedLatch.await(LATCH_TIMEOUT_SECS, TimeUnit.SECONDS)
                            )
                            page2ReconcilingReady.complete(Unit)
                            assertTrue(
                                cancelIssuedLatch.await(LATCH_TIMEOUT_SECS, TimeUnit.SECONDS)
                            )
                        }
                    },
                    onSyncCursorUpdated = { cursor ->
                        cursorUpdates.add(cursor)
                        env.settings.update { it.copy(lastPeerSyncCursor = cursor) }
                    },
                )

            withContext(Dispatchers.Default) {
                val syncJob = launch {
                    coordinator.syncAndCooperativePoll(
                        currentSettings = env.settings.settings.first(),
                        includeCooperativePoll = false,
                    )
                }
                withTimeout(ASYNC_TIMEOUT_MS) { page2ReconcilingReady.await() }
                syncJob.cancel()
                cancelIssuedLatch.countDown()
                withTimeout(ASYNC_TIMEOUT_MS) { syncJob.join() }
                withTimeout(ASYNC_TIMEOUT_MS) { page3Cancelled.await() }
            }

            assertEquals(listOf("2"), cursorUpdates.toList())
            assertEquals("2", env.settings.settings.first().lastPeerSyncCursor)
            assertNotNull(env.database.dao().getEntryById("item-page-1"))
            assertNotNull(env.database.dao().getEntryById("item-page-2"))
            assertNull(env.database.dao().getEntryById("item-page-3"))
            assertNull(env.database.dao().getLocalSyncFlag(FLAG_LAST_PEER_SYNC_CURSOR))
        }

    @Test
    fun `DataStore error in mirrorCommittedCursorOnExit preserves SQLite flag and does not mask IncompleteSyncException`() =
        runTest {
            configureServer(cursor = "0")
            val dao = env.database.dao()
            val coordinator =
                PeerSyncCoordinator(
                    dao = dao,
                    writeLock = env.database.writeLock,
                    serverApi =
                        tailnetServerApi { req ->
                            val sinceSeq = extractSinceSeq(req.body)
                            if (sinceSeq == 0L) {
                                HttpResponse(
                                    statusCode = 200,
                                    body = buildPageJson(10L, hasMore = true),
                                )
                            } else {
                                throw SocketTimeoutException("Timed out on page 2")
                            }
                        },
                    catalogStore = env.repository.catalog,
                    onSyncCursorUpdated = { throw IOException("DataStore disk full") },
                )

            val err = runCatching {
                coordinator.syncAndCooperativePoll(
                    currentSettings = env.settings.settings.first(),
                    includeCooperativePoll = false,
                )
            }
                .exceptionOrNull()

            assertTrue(err is IncompleteSyncException)
            assertEquals("0", env.settings.settings.first().lastPeerSyncCursor)
            val retained =
                PersistedSyncCursorRecord.parse(dao.getLocalSyncFlag(FLAG_LAST_PEER_SYNC_CURSOR))
            assertEquals(
                PersistedSyncCursorRecord(
                    origin = normalizeSyncCursorOrigin(SERVER_A_URL),
                    baseCursor = "0",
                    committedCursor = "10",
                ),
                retained,
            )
            val recovered =
                resolveStartingSyncCursor(
                    dao = dao,
                    settings = env.settings.settings.first(),
                    sinceSeqOverride = null,
                )
            assertEquals(10L, recovered.startingSinceSeq)
            assertTrue(recovered.recoveredFromSqlite)
        }

    @Test
    fun `cross-origin server switch blocks stale cursor overwrite and unchanged SettingsFeatureModel preserves crash cursor`() =
        runTest {
            configureServer(serverUrl = SERVER_A_URL, cursor = "0")
            val dao = env.database.dao()
            val page2Started = CompletableDeferred<Unit>()
            val neverFinish = CompletableDeferred<Unit>()
            val repo =
                mockRepository(
                    database = env.database,
                    settings = env.settings,
                    transport = { req ->
                        val sinceSeq = extractSinceSeq(req.body)
                        if (sinceSeq == 0L) {
                            HttpResponse(
                                statusCode = 200,
                                body = buildPageJson(10L, hasMore = true),
                            )
                        } else {
                            page2Started.complete(Unit)
                            neverFinish.await()
                            HttpResponse(
                                statusCode = 200,
                                body = buildPageJson(20L, hasMore = false),
                            )
                        }
                    },
                )

            val syncJob = launch(Dispatchers.Default) { repo.sync.syncWithServer() }
            withContext(Dispatchers.Default) {
                withTimeout(ASYNC_TIMEOUT_MS) { page2Started.await() }
            }
            // User switches to Server B while Server A's sync is in flight
            configureServer(serverUrl = SERVER_B_URL, cursor = "99")
            val originB = normalizeSyncCursorOrigin(SERVER_B_URL)
            val serverBSqliteRecord =
                PersistedSyncCursorRecord(originB, baseCursor = "99", committedCursor = "120")
            dao.upsertLocalSyncFlag(
                LocalSyncFlagEntity(FLAG_LAST_PEER_SYNC_CURSOR, serverBSqliteRecord.encode())
            )
            assertTrue(repo.sync.cancelActiveSync())
            withContext(Dispatchers.Default) { withTimeout(ASYNC_TIMEOUT_MS) { syncJob.join() } }

            // Server A's exit mirror must not overwrite Server B's DataStore or SQLite cursor
            assertEquals("99", env.settings.settings.first().lastPeerSyncCursor)
            assertEquals(
                serverBSqliteRecord,
                PersistedSyncCursorRecord.parse(dao.getLocalSyncFlag(FLAG_LAST_PEER_SYNC_CURSOR)),
            )

            // Unchanged SettingsFeatureModel.updateServerConfig preserves SQLite crash cursor
            val settingsFeature =
                SettingsFeatureModel(
                    settingsRepository = env.settings,
                    syncManager = repo.sync,
                    onRefreshLocalNetworkTier = {},
                    onShowStatusMessage = {},
                    onShowUndoAction = {},
                )
            settingsFeature.updateServerConfig(
                MainAction.UpdateServerConfig(
                    serverUrl = SERVER_B_URL,
                    bearerToken = TEST_TOKEN,
                    feedback = ConfigSaveFeedback.SILENT,
                )
            )
            assertEquals(
                serverBSqliteRecord,
                PersistedSyncCursorRecord.parse(dao.getLocalSyncFlag(FLAG_LAST_PEER_SYNC_CURSOR)),
            )

            // Changing bearer token clears SQLite crash cursor
            settingsFeature.updateServerConfig(
                MainAction.UpdateServerConfig(
                    serverUrl = SERVER_B_URL,
                    bearerToken = "tok-rotated",
                    feedback = ConfigSaveFeedback.SILENT,
                )
            )
            assertNull(dao.getLocalSyncFlag(FLAG_LAST_PEER_SYNC_CURSOR))
        }

    @Test
    fun `MultiPageThrottleGuard rolls back depth on throw and CooperativePollBatchThrottle ignores post-close discoveries`() {
        val transitions = ArrayList<Boolean>()
        var throwOnFirstEnter = true
        val guard = MultiPageThrottleGuard { active ->
            if (active && throwOnFirstEnter) {
                throwOnFirstEnter = false
                error("Callback failure")
            }
            transitions.add(active)
        }

        assertTrue(runCatching { guard.enter() }.isFailure)
        assertTrue(transitions.isEmpty())

        // Depth rolled back to 0, so a subsequent enter/exit emits balanced [true, false]
        guard.enter()
        guard.exit()
        assertEquals(listOf(true, false), transitions)

        // CooperativePollBatchThrottle ignores discoveries after close()
        val pollTransitions = ArrayList<Boolean>()
        val pollGuard = MultiPageThrottleGuard { pollTransitions.add(it) }
        val closedThrottle = CooperativePollBatchThrottle(pollGuard)
        closedThrottle.close()
        closedThrottle.onDueSourcesDiscovered(3)
        assertTrue(pollTransitions.isEmpty())

        val activeThrottle = CooperativePollBatchThrottle(pollGuard)
        activeThrottle.onDueSourcesDiscovered(2)
        activeThrottle.close()
        activeThrottle.close()
        activeThrottle.onDueSourcesDiscovered(4)
        assertEquals(listOf(true, false), pollTransitions)
    }

    private suspend fun configureServer(serverUrl: String = SERVER_A_URL, cursor: String) {
        env.settings.update {
            it.copy(
                serverUrl = serverUrl,
                bearerToken = TEST_TOKEN,
                peerId = "android-resilience",
                deviceName = "Pixel",
                lastPeerSyncCursor = cursor,
            )
        }
    }

    private fun cancellablePage3Api(
        page3StartedLatch: CountDownLatch,
        neverFinish: CompletableDeferred<Unit>,
        page3Cancelled: CompletableDeferred<Unit>,
    ) = tailnetServerApi { req ->
        when (extractSinceSeq(req.body)) {
            0L -> {
                HttpResponse(statusCode = 200, body = buildPageJson(1L, hasMore = true))
            }
            1L -> {
                HttpResponse(
                    statusCode = 200,
                    body = buildPageJson(2L, hasMore = true, includeTombstone = true),
                )
            }
            else -> {
                try {
                    page3StartedLatch.countDown()
                    neverFinish.await()
                    HttpResponse(statusCode = 200, body = buildPageJson(3L, hasMore = false))
                } finally {
                    page3Cancelled.complete(Unit)
                }
            }
        }
    }

    private fun isPage2ItemsPullProgress(state: SyncProgressState): Boolean =
        state.phase == SyncPhase.PULLING &&
            state.currentPage == 2 &&
            state.activeEntity?.kind == SyncEntityKind.ITEMS

    private fun extractSinceSeq(body: String?): Long {
        val match = Regex(""""since_seq":(\d+)""").find(body.orEmpty())
        return match?.groupValues?.get(1)?.toLong() ?: 0L
    }

    private fun buildPageJson(
        seq: Long,
        hasMore: Boolean,
        includeTombstone: Boolean = false,
    ): String {
        val hlc = HlcTimestamp.create(1_795_600_000_000L + seq, 0, "server").encode()
        val tombstones =
            if (includeTombstone) {
                """[{"entity_type":"entry","natural_key":"nonexistent-$seq","deleted_at":"$TEST_TS","hlc":"$hlc"}]"""
            } else {
                "[]"
            }
        return """{"server_peer_id":"server","sync_seq":$seq,"server_hlc":"$hlc","sync_timestamp":"$TEST_TS","has_more":$hasMore,"active_peers":[],"entries":[{"id":"item-page-$seq","kind":"article","title":"Page $seq","url":"https://example.com/res/$seq","created_at":"$TEST_TS","hlc":"$hlc"}],"collection_entries":[],"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":$tombstones}"""
    }

    private fun buildResetResponseJson(reason: String): String {
        val hlc = HlcTimestamp.create(1_795_600_000_999L, 0, "server").encode()
        return """{"server_peer_id":"server","sync_seq":0,"server_hlc":"$hlc","sync_timestamp":"$TEST_TS","has_more":true,"reset_required":true,"reset_reason":"$reason","active_peers":[]}"""
    }

    private companion object {
        private const val SERVER_A_URL = "https://server-a.tail123.ts.net"
        private const val SERVER_B_URL = "https://server-b.tail123.ts.net"
        private const val TEST_TOKEN = "tok-resilience"
        private const val TEST_TS = "2026-12-17T11:00:00Z"
        private const val ASYNC_TIMEOUT_MS = 5_000L
        private const val LATCH_TIMEOUT_SECS = 5L
    }
}
