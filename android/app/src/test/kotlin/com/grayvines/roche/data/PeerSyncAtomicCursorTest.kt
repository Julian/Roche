package com.grayvines.roche.data

import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.LocalSyncFlagEntity
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.sync.FLAG_LAST_PEER_SYNC_CURSOR
import com.grayvines.roche.data.sync.IncompleteSyncException
import com.grayvines.roche.data.sync.MultiPageThrottleGuard
import com.grayvines.roche.data.sync.PeerSyncCoordinator
import com.grayvines.roche.data.sync.PersistedSyncCursorRecord
import com.grayvines.roche.data.sync.SyncEntityKind
import com.grayvines.roche.data.sync.SyncPhase
import com.grayvines.roche.data.sync.SyncProgressState
import com.grayvines.roche.data.sync.normalizeSyncCursorOrigin
import com.grayvines.roche.data.sync.pollCooperativeFeedsAndBoardsConcurrently
import com.grayvines.roche.data.sync.resolveStartingSyncCursor
import java.io.File
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PeerSyncAtomicCursorTest {
    @TempDir lateinit var tempDir: File

    private lateinit var env: TestRocheEnv

    @BeforeEach
    fun setUp() {
        env = TestRocheEnv(tempDir, "peer_sync_atomic_cursor.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        env.close()
    }

    @Test
    fun `Page 1 activates multi-page throttle before reconciliation and overlaps Page 2 HTTP prefetch`() =
        runTest {
            configureServer(cursor = "0")
            val flagTransitions = CopyOnWriteArrayList<Boolean>()
            val seenSinceSeqs = CopyOnWriteArrayList<Long>()
            val seenClientHlcs = CopyOnWriteArrayList<String?>()
            val serverHlcBaseMs = System.currentTimeMillis() + 20_000L
            val page2RequestedLatch = CountDownLatch(1)
            val throttleActiveBeforePage1Reconcile = AtomicBoolean(false)
            val waitedOnPage2DuringPage1 = AtomicBoolean(false)

            val coordinator =
                PeerSyncCoordinator(
                    dao = env.database.dao(),
                    writeLock = env.database.writeLock,
                    serverApi =
                        sequentialPagesApi(
                            totalPages = 3L,
                            seenSinceSeqs = seenSinceSeqs,
                            seenClientHlcs = seenClientHlcs,
                            serverHlcBaseMs = serverHlcBaseMs,
                            onPage2Request = page2RequestedLatch::countDown,
                        ),
                    catalogStore = env.repository.catalog,
                    onMultiPagePullActiveChanged = { active -> flagTransitions.add(active) },
                    onProgressUpdated = { state ->
                        recordPage1ThrottleAndWaitForPage2(
                            state = state,
                            flagTransitions = flagTransitions,
                            throttleActiveBeforePage1Reconcile = throttleActiveBeforePage1Reconcile,
                            waitedOnPage2DuringPage1 = waitedOnPage2DuringPage1,
                            page2RequestedLatch = page2RequestedLatch,
                        )
                    },
                    onSyncCursorUpdated = { cursor ->
                        env.settings.update { it.copy(lastPeerSyncCursor = cursor) }
                    },
                )

            withContext(Dispatchers.Default) {
                withTimeout(ASYNC_TIMEOUT_MS) {
                    coordinator.syncAndCooperativePoll(
                        currentSettings = env.settings.settings.first(),
                        includeCooperativePoll = false,
                    )
                }
            }

            assertTrue(throttleActiveBeforePage1Reconcile.get())
            assertTrue(waitedOnPage2DuringPage1.get())
            assertEquals(listOf(true, false), flagTransitions.toList())
            assertEquals(listOf(0L, 1L, 2L), seenSinceSeqs.toList())
            val expectedPage1ServerHlc =
                HlcTimestamp.create(serverHlcBaseMs + 1L, 0, "server").encode()
            assertEquals(expectedPage1ServerHlc, seenClientHlcs[1])
            assertEquals("3", env.settings.settings.first().lastPeerSyncCursor)
            assertNotNull(env.database.dao().getEntryById("item-page-1"))
            assertNotNull(env.database.dao().getEntryById("item-page-3"))
        }

    @Test
    fun `Page 2 prefetch cancels cleanly when Page 1 reconciliation fails and skips on reset_required`() =
        runTest {
            configureServer(cursor = "0")
            val flagTransitions = CopyOnWriteArrayList<Boolean>()
            val page2StartedLatch = CountDownLatch(1)
            val page2Cancelled = CompletableDeferred<Unit>()
            val neverFinish = CompletableDeferred<Unit>()
            val failOnce = AtomicBoolean(false)

            val failingCoordinator =
                PeerSyncCoordinator(
                    dao = env.database.dao(),
                    writeLock = env.database.writeLock,
                    serverApi =
                        tailnetServerApi { req ->
                            val sinceSeq = extractSinceSeq(req.body)
                            if (sinceSeq == 0L) {
                                HttpResponse(
                                    statusCode = 200,
                                    body =
                                        buildPageJson(1L, hasMore = true, includeTombstone = true),
                                )
                            } else {
                                try {
                                    page2StartedLatch.countDown()
                                    neverFinish.await()
                                    HttpResponse(
                                        statusCode = 200,
                                        body = buildPageJson(2L, hasMore = false),
                                    )
                                } finally {
                                    page2Cancelled.complete(Unit)
                                }
                            }
                        },
                    catalogStore = env.repository.catalog,
                    onMultiPagePullActiveChanged = { active -> flagTransitions.add(active) },
                    onProgressUpdated = { state ->
                        if (
                            isPage1ItemsPullProgress(state) && failOnce.compareAndSet(false, true)
                        ) {
                            assertTrue(
                                page2StartedLatch.await(LATCH_TIMEOUT_SECS, TimeUnit.SECONDS)
                            )
                            error("Simulated Page 1 reconcile failure")
                        }
                    },
                )

            val err =
                withContext(Dispatchers.Default) {
                    withTimeout(ASYNC_TIMEOUT_MS) {
                        runCatching {
                            failingCoordinator.syncAndCooperativePoll(
                                currentSettings = env.settings.settings.first(),
                                includeCooperativePoll = false,
                            )
                        }
                            .exceptionOrNull()
                    }
                }

            assertTrue(err is IllegalStateException)
            withContext(Dispatchers.Default) {
                withTimeout(ASYNC_TIMEOUT_MS) { page2Cancelled.await() }
            }
            assertEquals(listOf(true, false), flagTransitions.toList())

            // Reset on Page 1 must not launch a stale Page 2 prefetch before retry from 0
            configureServer(cursor = "10")
            val resetSeqs = CopyOnWriteArrayList<Long>()
            val resetTransitions = CopyOnWriteArrayList<Boolean>()
            var resetCalls = 0
            val resetCoordinator =
                PeerSyncCoordinator(
                    dao = env.database.dao(),
                    writeLock = env.database.writeLock,
                    serverApi =
                        tailnetServerApi { req ->
                            resetCalls += 1
                            resetSeqs.add(extractSinceSeq(req.body))
                            val body =
                                if (resetCalls == 1) {
                                    """{"server_peer_id":"server","sync_seq":0,"server_hlc":"001795500000001-0000-server","sync_timestamp":"$TEST_TS","has_more":true,"reset_required":true,"active_peers":[]}"""
                                } else {
                                    buildPageJson(5L, hasMore = false)
                                }
                            HttpResponse(statusCode = 200, body = body)
                        },
                    catalogStore = env.repository.catalog,
                    onMultiPagePullActiveChanged = { active -> resetTransitions.add(active) },
                    onSyncCursorUpdated = { cursor ->
                        env.settings.update { it.copy(lastPeerSyncCursor = cursor) }
                    },
                )

            resetCoordinator.syncAndCooperativePoll(
                currentSettings = env.settings.settings.first(),
                includeCooperativePoll = false,
            )
            assertEquals(listOf(10L, 0L), resetSeqs.toList())
            assertTrue(resetTransitions.isEmpty())
            assertEquals("5", env.settings.settings.first().lastPeerSyncCursor)
        }

    @Test
    fun `throttle guard nests safely across multi-round overflow drains and multi-source cooperative polls`() =
        runTest {
            // Part A: MultiPageThrottleGuard ref-counting never prematurely turns off outer
            // throttle
            val nestedEvents = ArrayList<Boolean>()
            val guard = MultiPageThrottleGuard { active -> nestedEvents.add(active) }
            guard.enter()
            guard.enter()
            guard.exit()
            assertEquals(listOf(true), nestedEvents)
            guard.exit()
            assertEquals(listOf(true, false), nestedEvents)

            // Part B: Multi-round overflow drain (>1 drain rounds via 413 split) activates throttle
            // cleanly
            configureServer(cursor = "0")
            val dao = env.database.dao()
            val dirtyHlc = HlcTimestamp.create(1_795_500_050_000L, 0, "android-atomic").encode()
            for (idx in 1..3) {
                val id = "overflow-entry-$idx"
                dao.upsertEntry(
                    EntryEntity(
                        id = id,
                        kind = "article",
                        title = "Overflow $idx",
                        url = "https://example.com/overflow/$idx",
                        createdAt = TEST_TS,
                        updatedAt = TEST_TS,
                        hlc = dirtyHlc,
                        isLocalDirty = true,
                    )
                )
                dao.upsertEntryContent(
                    EntryContentEntity(
                        entryId = id,
                        contentType = "article",
                        contentHtml = "<p>body $idx</p>",
                    )
                )
            }
            val drainTransitions = CopyOnWriteArrayList<Boolean>()
            var seq = 0L
            val drainCoordinator =
                PeerSyncCoordinator(
                    dao = dao,
                    writeLock = env.database.writeLock,
                    serverApi =
                        tailnetServerApi { req ->
                            val body = req.body.orEmpty()
                            val sentCount =
                                Regex(""""id":"overflow-entry-\d+"""").findAll(body).count()
                            if (sentCount > 1) {
                                HttpResponse(
                                    statusCode = 413,
                                    body = """{"title":"Payload Too Large","status":413}""",
                                )
                            } else {
                                seq += 1L
                                HttpResponse(
                                    statusCode = 200,
                                    body =
                                        """{"server_peer_id":"server","sync_seq":$seq,"server_hlc":"001795500000099-0000-server","sync_timestamp":"$TEST_TS","has_more":false,"active_peers":[]}""",
                                )
                            }
                        },
                    catalogStore = env.repository.catalog,
                    onMultiPagePullActiveChanged = { active -> drainTransitions.add(active) },
                )
            drainCoordinator.syncAndCooperativePoll(
                currentSettings = env.settings.settings.first(),
                includeCooperativePoll = false,
            )
            assertEquals(listOf(true, false), drainTransitions.toList())
            assertTrue(seq >= 3L)

            // Part C: Cooperative polling throttles only when >1 due source is polled
            val feed1Url = "https://coop-throttle.example.com/feed-1.xml"
            val feed2Url = "https://coop-throttle.example.com/feed-2.xml"
            dao.upsertFeed(
                FeedRow(
                    id = "feed-coop-1",
                    title = "Coop 1",
                    url = feed1Url,
                    lastPolled = null,
                    lastPolledBy = null,
                ),
                markDirty = false,
            )
            val singleFeedTransitions = CopyOnWriteArrayList<Boolean>()
            val webFetcher = PublicWebFetcher {
                HttpResponse(statusCode = 200, body = SAMPLE_RSS_XML)
            }
            pollCooperativeFeedsAndBoardsConcurrently(
                dao = dao,
                publicWebFetcher = webFetcher,
                localPeerId = "android-atomic",
                activePeers = emptyList(),
                writeLock = env.database.writeLock,
                throttleGuard = MultiPageThrottleGuard { singleFeedTransitions.add(it) },
            )
            assertTrue(singleFeedTransitions.isEmpty())

            // Reset feed-1 to due + add feed-2 -> 2 due feeds activates throttle [true, false]
            dao.upsertFeed(
                FeedRow(
                    id = "feed-coop-1",
                    title = "Coop 1",
                    url = feed1Url,
                    lastPolled = null,
                    lastPolledBy = null,
                ),
                markDirty = false,
            )
            dao.upsertFeed(
                FeedRow(
                    id = "feed-coop-2",
                    title = "Coop 2",
                    url = feed2Url,
                    lastPolled = null,
                    lastPolledBy = null,
                ),
                markDirty = false,
            )
            val multiFeedTransitions = CopyOnWriteArrayList<Boolean>()
            pollCooperativeFeedsAndBoardsConcurrently(
                dao = dao,
                publicWebFetcher = webFetcher,
                localPeerId = "android-atomic",
                activePeers = emptyList(),
                writeLock = env.database.writeLock,
                throttleGuard = MultiPageThrottleGuard { multiFeedTransitions.add(it) },
            )
            assertEquals(listOf(true, false), multiFeedTransitions.toList())
        }

    @Test
    fun `5-page pull persists cursor atomically in SQLite with 0 mid-sync DataStore calls and 1 end mirror`() =
        runTest {
            configureServer(cursor = "0")
            val cursorUpdates = CopyOnWriteArrayList<String>()
            var midSyncSqliteCursorOnPage3: String? = null
            var midSyncDataStoreUpdatesOnPage3 = -1

            val coordinator =
                PeerSyncCoordinator(
                    dao = env.database.dao(),
                    writeLock = env.database.writeLock,
                    serverApi =
                        tailnetServerApi { req ->
                            val sinceSeq = extractSinceSeq(req.body)
                            if (sinceSeq == 20L) {
                                val rawFlag =
                                    env.database.dao().getLocalSyncFlag(FLAG_LAST_PEER_SYNC_CURSOR)
                                midSyncSqliteCursorOnPage3 =
                                    PersistedSyncCursorRecord.parse(rawFlag)?.committedCursor
                                midSyncDataStoreUpdatesOnPage3 = cursorUpdates.size
                            }
                            val nextSeq = sinceSeq + 10L
                            HttpResponse(
                                statusCode = 200,
                                body = buildPageJson(nextSeq, hasMore = nextSeq < 50L),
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

            assertEquals(0, midSyncDataStoreUpdatesOnPage3)
            assertNotNull(midSyncSqliteCursorOnPage3)
            assertEquals(listOf("50"), cursorUpdates.toList())
            assertEquals("50", env.settings.settings.first().lastPeerSyncCursor)
            assertNull(env.database.dao().getLocalSyncFlag(FLAG_LAST_PEER_SYNC_CURSOR))

            // Partial progress before Page 3 timeout still mirrors Page 2 cursor once in finally
            configureServer(cursor = "0")
            val partialCursorUpdates = CopyOnWriteArrayList<String>()
            val partialCoordinator =
                PeerSyncCoordinator(
                    dao = env.database.dao(),
                    writeLock = env.database.writeLock,
                    serverApi =
                        tailnetServerApi { req ->
                            when (val sinceSeq = extractSinceSeq(req.body)) {
                                0L ->
                                    HttpResponse(
                                        statusCode = 200,
                                        body = buildPageJson(10L, hasMore = true),
                                    )
                                10L ->
                                    HttpResponse(
                                        statusCode = 200,
                                        body = buildPageJson(20L, hasMore = true),
                                    )
                                else ->
                                    throw SocketTimeoutException("Timed out at sinceSeq=$sinceSeq")
                            }
                        },
                    catalogStore = env.repository.catalog,
                    onSyncCursorUpdated = { cursor ->
                        partialCursorUpdates.add(cursor)
                        env.settings.update { it.copy(lastPeerSyncCursor = cursor) }
                    },
                )
            val err = runCatching {
                partialCoordinator.syncAndCooperativePoll(
                    currentSettings = env.settings.settings.first(),
                    includeCooperativePoll = false,
                )
            }
                .exceptionOrNull()

            assertTrue(err is IncompleteSyncException)
            assertEquals(listOf("20"), partialCursorUpdates.toList())
            assertEquals("20", env.settings.settings.first().lastPeerSyncCursor)
            assertNotNull(env.database.dao().getEntryById("item-page-20"))
            assertNull(env.database.dao().getLocalSyncFlag(FLAG_LAST_PEER_SYNC_CURSOR))
        }

    @Test
    fun `SQLite crash cursor recovers seamlessly and never interferes with server switch reset or test override`() =
        runTest {
            val dao = env.database.dao()
            val originA = normalizeSyncCursorOrigin(TEST_SERVER_URL)
            val crashRecord =
                PersistedSyncCursorRecord(
                    origin = originA,
                    baseCursor = "50",
                    committedCursor = "400",
                )

            // 1. Crash recovery: DataStore still holds "50", SQLite committed "400" for same server
            configureServer(serverUrl = TEST_SERVER_URL, cursor = "50")
            dao.upsertLocalSyncFlag(
                LocalSyncFlagEntity(FLAG_LAST_PEER_SYNC_CURSOR, crashRecord.encode())
            )
            val recoveredSeqs = CopyOnWriteArrayList<Long>()
            val recoveredMirrors = CopyOnWriteArrayList<String>()
            val recoveryCoordinator =
                PeerSyncCoordinator(
                    dao = dao,
                    writeLock = env.database.writeLock,
                    serverApi =
                        tailnetServerApi { req ->
                            recoveredSeqs.add(extractSinceSeq(req.body))
                            HttpResponse(
                                statusCode = 200,
                                body = buildPageJson(450L, hasMore = false),
                            )
                        },
                    catalogStore = env.repository.catalog,
                    onSyncCursorUpdated = { cursor ->
                        recoveredMirrors.add(cursor)
                        env.settings.update { it.copy(lastPeerSyncCursor = cursor) }
                    },
                )
            recoveryCoordinator.syncAndCooperativePoll(
                currentSettings = env.settings.settings.first(),
                includeCooperativePoll = false,
            )
            assertEquals(listOf(400L), recoveredSeqs.toList())
            assertEquals(listOf("450"), recoveredMirrors.toList())
            assertEquals("450", env.settings.settings.first().lastPeerSyncCursor)
            assertNull(dao.getLocalSyncFlag(FLAG_LAST_PEER_SYNC_CURSOR))

            // Re-seed crash record for non-interference checks
            dao.upsertLocalSyncFlag(
                LocalSyncFlagEntity(FLAG_LAST_PEER_SYNC_CURSOR, crashRecord.encode())
            )

            // 2. Server URL switched -> SQLite record for Server A is ignored
            configureServer(serverUrl = "https://other-server.tail123.ts.net", cursor = "")
            val switchedResolved =
                resolveStartingSyncCursor(
                    dao,
                    env.settings.settings.first(),
                    sinceSeqOverride = null,
                )
            assertEquals(0L, switchedResolved.startingSinceSeq)
            assertFalse(switchedResolved.recoveredFromSqlite)

            // 3. Manual cursor reset to "" (DataStore "" != base "50") -> SQLite record is ignored
            configureServer(serverUrl = TEST_SERVER_URL, cursor = "")
            val resetResolved =
                resolveStartingSyncCursor(
                    dao,
                    env.settings.settings.first(),
                    sinceSeqOverride = null,
                )
            assertEquals(0L, resetResolved.startingSinceSeq)
            assertFalse(resetResolved.recoveredFromSqlite)

            // 4. Test seeds Settings(lastPeerSyncCursor = "75") (!= base "50") -> uses "75"
            configureServer(serverUrl = TEST_SERVER_URL, cursor = "75")
            val overrideResolved =
                resolveStartingSyncCursor(
                    dao,
                    env.settings.settings.first(),
                    sinceSeqOverride = null,
                )
            assertEquals(75L, overrideResolved.startingSinceSeq)
            assertFalse(overrideResolved.recoveredFromSqlite)

            // 5. Explicit sinceSeqOverride = 0L takes precedence even when origin & base match
            configureServer(serverUrl = TEST_SERVER_URL, cursor = "50")
            val explicitOverride =
                resolveStartingSyncCursor(dao, env.settings.settings.first(), sinceSeqOverride = 0L)
            assertEquals(0L, explicitOverride.startingSinceSeq)
            assertFalse(explicitOverride.recoveredFromSqlite)
        }

    private suspend fun configureServer(
        serverUrl: String = TEST_SERVER_URL,
        cursor: String,
    ) {
        env.settings.update {
            it.copy(
                serverUrl = serverUrl,
                bearerToken = TEST_TOKEN,
                peerId = "android-atomic",
                deviceName = "Pixel",
                lastPeerSyncCursor = cursor,
            )
        }
    }

    private fun sequentialPagesApi(
        totalPages: Long,
        seenSinceSeqs: CopyOnWriteArrayList<Long>,
        seenClientHlcs: CopyOnWriteArrayList<String?> = CopyOnWriteArrayList(),
        serverHlcBaseMs: Long = 1_795_500_000_000L,
        onPage2Request: () -> Unit,
    ): RocheServerApi = tailnetServerApi { req ->
        val sinceSeq = extractSinceSeq(req.body)
        seenSinceSeqs.add(sinceSeq)
        seenClientHlcs.add(extractClientHlc(req.body))
        if (sinceSeq == 1L) {
            onPage2Request()
        }
        val nextSeq = sinceSeq + 1L
        HttpResponse(
            statusCode = 200,
            body =
                buildPageJson(
                    seq = nextSeq,
                    hasMore = nextSeq < totalPages,
                    includeTombstone = nextSeq == 1L,
                    hlcBaseMs = serverHlcBaseMs,
                ),
        )
    }

    private fun recordPage1ThrottleAndWaitForPage2(
        state: SyncProgressState,
        flagTransitions: CopyOnWriteArrayList<Boolean>,
        throttleActiveBeforePage1Reconcile: AtomicBoolean,
        waitedOnPage2DuringPage1: AtomicBoolean,
        page2RequestedLatch: CountDownLatch,
    ) {
        if (state.phase != SyncPhase.PULLING || state.currentPage != 1) return
        if (
            state.activeEntity?.kind == SyncEntityKind.DELETIONS &&
                flagTransitions.lastOrNull() == true
        ) {
            throttleActiveBeforePage1Reconcile.set(true)
        }
        if (
            isPage1ItemsPullProgress(state) && waitedOnPage2DuringPage1.compareAndSet(false, true)
        ) {
            assertTrue(
                page2RequestedLatch.await(LATCH_TIMEOUT_SECS, TimeUnit.SECONDS),
                "Expected Page 2 HTTP fetch to start while Page 1 reconciles",
            )
        }
    }

    private fun isPage1ItemsPullProgress(state: SyncProgressState): Boolean =
        state.phase == SyncPhase.PULLING &&
            state.currentPage == 1 &&
            state.activeEntity?.kind == SyncEntityKind.ITEMS

    private fun extractSinceSeq(body: String?): Long {
        val match = Regex(""""since_seq":(\d+)""").find(body.orEmpty())
        return match?.groupValues?.get(1)?.toLong() ?: 0L
    }

    private fun extractClientHlc(body: String?): String? {
        val match = Regex(""""client_hlc":"([^"]+)"""").find(body.orEmpty())
        return match?.groupValues?.get(1)
    }

    private fun buildPageJson(
        seq: Long,
        hasMore: Boolean,
        includeTombstone: Boolean = false,
        hlcBaseMs: Long = 1_795_500_000_000L,
    ): String {
        val hlc = HlcTimestamp.create(hlcBaseMs + seq, 0, "server").encode()
        val tombstonesJson =
            if (includeTombstone) {
                """[{"entity_type":"entry","natural_key":"nonexistent-page-$seq","deleted_at":"$TEST_TS","hlc":"$hlc"}]"""
            } else {
                "[]"
            }
        return """{"server_peer_id":"server","sync_seq":$seq,"server_hlc":"$hlc","sync_timestamp":"$TEST_TS","has_more":$hasMore,"active_peers":[],"entries":[{"id":"item-page-$seq","kind":"article","title":"Page $seq","url":"https://example.com/p/$seq","created_at":"$TEST_TS","hlc":"$hlc"}],"collection_entries":[],"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":$tombstonesJson}"""
    }

    private companion object {
        private const val TEST_SERVER_URL = "https://roche.tail123.ts.net"
        private const val TEST_TOKEN = "tok-atomic"
        private const val TEST_TS = "2026-12-17T10:00:00Z"
        private const val ASYNC_TIMEOUT_MS = 5_000L
        private const val LATCH_TIMEOUT_SECS = 5L
        private const val SAMPLE_RSS_XML =
            """<?xml version="1.0" encoding="UTF-8"?><rss version="2.0"><channel><title>Coop Blog</title><link>https://coop-throttle.example.com/</link><item><title>Post 1</title><link>https://coop-throttle.example.com/1</link></item></channel></rss>"""
    }
}
