package com.grayvines.roche.data

import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.data.boards.BoardAdapterRegistry
import com.grayvines.roche.data.boards.pruneExpiredBoardStatesInDao
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.local.BoardItemStateEntity
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.remote.HttpRequest
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.PeerNodeDto
import com.grayvines.roche.data.remote.PeerSyncRequestDto
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.SyncCollectionEntryDto
import com.grayvines.roche.data.remote.SyncComparisonDto
import com.grayvines.roche.data.remote.SyncConsumptionLogDto
import com.grayvines.roche.data.remote.rocheJson
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.sync.BOARD_PRUNE_INTERVAL_MS
import com.grayvines.roche.data.sync.BoardPruneThrottle
import com.grayvines.roche.data.sync.MAX_PEER_SYNC_PAYLOAD_BYTES
import com.grayvines.roche.data.sync.OverflowDrainState
import com.grayvines.roche.data.sync.PeerPollDecisionCache
import com.grayvines.roche.data.sync.PeerSyncCoordinator
import com.grayvines.roche.data.sync.SinglePeerSyncResult
import com.grayvines.roche.data.sync.splitNonEntrySlicesFor413Retry
import com.grayvines.roche.media.OfflineCacheManager
import java.io.File
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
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

private const val RETRY_TS = "2026-12-16T12:00:00Z"
private const val RETRY_HLC = "001797300000001-0000-android"
private const val RETRY_PEER_ID = "android-retry"
private const val RETRY_LIST_ID = "col-retry-list"
private const val RETRY_SERVER_URL = "https://roche.tail4321.ts.net"
private const val RETRY_TIMEOUT_MS = 5_000L

@OptIn(ExperimentalCoroutinesApi::class)
class PeerSyncRetryAndSchedulingTest {
    @TempDir lateinit var tempDir: File

    private lateinit var env: TestRocheEnv

    @BeforeEach
    fun setUp() {
        env = TestRocheEnv(tempDir, "peer_sync_retry_sched.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        env.close()
    }

    @Test
    fun `413 in-memory split honors maxBytes, delivers partial subset on first retry, and keeps unsent dirty`() =
        runTest {
            val dao = env.database.dao()
            val entryIds = (1..6).map { "e-split-$it" }
            seedSizedDirtyEntries(dao, entryIds, summaryLen = 20_000)
            configureRetryServer(cursor = "10")

            var nextSeq = 11L
            var server413Count = 0
            val attemptEntryCounts = ArrayList<Int>()
            val uploadedIds = LinkedHashSet<String>()
            val serverLimitBytes = 55_000L
            val coordinator = buildRetryCoordinator { req ->
                val rawBody = req.body.orEmpty()
                val parsed = rocheJson.decodeFromString(PeerSyncRequestDto.serializer(), rawBody)
                attemptEntryCounts.add(parsed.entries.size)
                if (rawBody.toByteArray(Charsets.UTF_8).size > serverLimitBytes) {
                    server413Count += 1
                    HttpResponse(
                        statusCode = 413,
                        body =
                            """{"type":"urn:roche:problem:payload-too-large","title":"Payload Too Large","status":413,"detail":"Too large","max_bytes":$serverLimitBytes}""",
                    )
                } else {
                    parsed.entries.forEach { uploadedIds.add(it.id) }
                    HttpResponse(statusCode = 200, body = okRetrySyncJson(syncSeq = nextSeq++))
                }
            }

            assertNotNull(coordinator.syncAndCooperativePoll(env.settings.settings.first()))
            assertEquals(
                1,
                server413Count,
                "in-memory split must respect max_bytes without extra 413s",
            )
            assertEquals(entryIds.size + 1, attemptEntryCounts[0], "first attempt sends full batch")
            assertTrue(
                attemptEntryCounts[1] in 1 until attemptEntryCounts[0],
                "first retry must split in memory instead of stripping to 0, got $attemptEntryCounts",
            )
            assertTrue(uploadedIds.containsAll(entryIds))
            for (id in entryIds) {
                assertFalse(checkNotNull(dao.getEntryById(id)).isLocalDirty)
                assertFalse(checkNotNull(dao.getCollectionEntry(RETRY_LIST_ID, id)).isLocalDirty)
            }
        }

    @Test
    fun `413 in-memory split on two entries never quarantines second entry and non-entry slices degrade safely`() =
        runTest {
            val dao = env.database.dao()
            val pairIds = listOf("e-pair-1", "e-pair-2")
            seedStandaloneDirtyEntries(dao, pairIds, summaryLen = 1_000)
            configureRetryServer(cursor = "10")

            var nextSeq = 11L
            val uploadedIds = LinkedHashSet<String>()
            val attemptSizes = ArrayList<Int>()
            val coordinator = buildRetryCoordinator { req ->
                val parsed =
                    rocheJson.decodeFromString(PeerSyncRequestDto.serializer(), req.body.orEmpty())
                attemptSizes.add(parsed.entries.size)
                if (parsed.entries.size > 1) {
                    HttpResponse(
                        statusCode = 413,
                        body = """{"title":"Payload Too Large","status":413}""",
                    )
                } else {
                    parsed.entries.forEach { uploadedIds.add(it.id) }
                    HttpResponse(statusCode = 200, body = okRetrySyncJson(syncSeq = nextSeq++))
                }
            }

            assertNotNull(coordinator.syncAndCooperativePoll(env.settings.settings.first()))
            assertEquals(listOf(2, 1, 1), attemptSizes)
            assertEquals(pairIds.toSet(), uploadedIds)
            for (id in pairIds) {
                assertFalse(checkNotNull(dao.getEntryById(id)).isLocalDirty)
            }

            // Verify non-entry slice 413 degradation converges cleanly to empty pull-only request
            val sliceHeavy =
                PeerSyncRequestDto(
                    peerId = RETRY_PEER_ID,
                    collectionEntries =
                        listOf(
                            SyncCollectionEntryDto("c1", "e1", addedAt = RETRY_TS),
                            SyncCollectionEntryDto("c1", "e2", addedAt = RETRY_TS),
                        ),
                    consumptionLog =
                        listOf(
                            SyncConsumptionLogDto("l1", "e1", RETRY_TS, "consumed"),
                            SyncConsumptionLogDto("l2", "e2", RETRY_TS, "consumed"),
                        ),
                    comparisons =
                        listOf(
                            SyncComparisonDto(
                                "cmp1",
                                RETRY_TS,
                                ordering = listOf(listOf("e1"), listOf("e2")),
                            ),
                            SyncComparisonDto(
                                "cmp2",
                                RETRY_TS,
                                ordering = listOf(listOf("e2"), listOf("e1")),
                            ),
                        ),
                )
            val halved = checkNotNull(splitNonEntrySlicesFor413Retry(sliceHeavy))
            assertEquals(1, halved.collectionEntries.size)
            assertEquals(1, halved.consumptionLog.size)
            assertEquals(1, halved.comparisons.size)
            // Progressive degradation drops the heaviest size-1 slice at a time until empty
            val drop1 = checkNotNull(splitNonEntrySlicesFor413Retry(halved))
            assertEquals(
                2,
                drop1.collectionEntries.size + drop1.consumptionLog.size + drop1.comparisons.size,
            )
            val drop2 = checkNotNull(splitNonEntrySlicesFor413Retry(drop1))
            assertEquals(
                1,
                drop2.collectionEntries.size + drop2.consumptionLog.size + drop2.comparisons.size,
            )
            val emptyFallback = checkNotNull(splitNonEntrySlicesFor413Retry(drop2))
            assertTrue(emptyFallback.collectionEntries.isEmpty())
            assertTrue(emptyFallback.consumptionLog.isEmpty())
            assertTrue(emptyFallback.comparisons.isEmpty())
            assertNull(splitNonEntrySlicesFor413Retry(emptyFallback))
        }

    @Test
    fun `OverflowDrainState recovers budgets after two consecutive clean rounds capped at serverMaxPayloadBytes`() {
        val initialRound =
            SinglePeerSyncResult(
                response = PeerSyncResponseDto(syncSeq = 11L),
                sentEntryIds = setOf("e1"),
                byteOverflowEntryIds = setOf("e2", "e3", "e4", "e5", "e6"),
                serverMaxPayloadBytes = 1_200_000L,
                had413Retry = true,
                acceptedSplitBudgetBytes = 500_000,
                acceptedSplitMaxEntries = 10,
            )
        val state =
            OverflowDrainState.create(
                initialSettings = Settings(peerId = RETRY_PEER_ID),
                initialCaughtUp = true,
                initialDigest = null,
                initialRound = initialRound,
            )
        assertEquals(500_000, state.budgets.maxPayloadBytes)
        assertEquals(10, state.budgets.maxEntries)

        fun applyCleanRound(sentId: String, remaining: Set<String>) {
            val prev = state.snapshotProgress()
            state.queues.alreadySentIds.add(sentId)
            state.updateAfterRound(
                nextRound =
                    SinglePeerSyncResult(
                        response = PeerSyncResponseDto(syncSeq = 12L),
                        sentEntryIds = setOf(sentId),
                        byteOverflowEntryIds = remaining,
                        sentAnyPayload = true,
                    ),
                attemptedForcedIds = remaining + sentId,
                prev = prev,
            )
        }

        // 1st clean round: below threshold (2), budgets stay unchanged
        applyCleanRound("e2", setOf("e3", "e4", "e5", "e6"))
        assertEquals(500_000, state.budgets.maxPayloadBytes)
        assertEquals(10, state.budgets.maxEntries)

        // 2nd consecutive clean round: doubles toward cap
        applyCleanRound("e3", setOf("e4", "e5", "e6"))
        assertEquals(1_000_000, state.budgets.maxPayloadBytes)
        assertEquals(20, state.budgets.maxEntries)

        // 3rd clean round: unchanged
        applyCleanRound("e4", setOf("e5", "e6"))
        assertEquals(1_000_000, state.budgets.maxPayloadBytes)
        assertEquals(20, state.budgets.maxEntries)

        // 4th clean round: maxPayloadBytes clamps to serverMaxPayloadBytes (1_200_000), maxEntries
        // doubles to 40
        applyCleanRound("e5", setOf("e6"))
        assertEquals(1_200_000, state.budgets.maxPayloadBytes)
        assertEquals(40, state.budgets.maxEntries)
        assertTrue(state.budgets.maxPayloadBytes < MAX_PEER_SYNC_PAYLOAD_BYTES)
    }

    @Test
    fun `SyncManager notifyLocalMutation coalesces rapid mutations within debounce window`() =
        runTest {
            configureRetryServer(cursor = "10")
            val syncCalls = AtomicInteger(0)
            val syncCompleted = CompletableDeferred<Unit>()
            val testDispatcher = StandardTestDispatcher(testScheduler)
            val bgScope = CoroutineScope(SupervisorJob() + testDispatcher)
            val syncManager =
                buildCustomSyncManager(
                    backgroundScope = bgScope,
                    mutationDebounceMs = 1_500L,
                ) {
                    syncCalls.incrementAndGet()
                    syncCompleted.complete(Unit)
                    HttpResponse(statusCode = 200, body = okRetrySyncJson(syncSeq = 11L))
                }
            try {
                // Warm sync status & settings cache so pre-debounce check does not hop off
                // TestDispatcher
                syncManager.ensureSyncStatusLoaded()
                env.settings.settings.first()
                repeat(10) { idx ->
                    syncManager.notifyLocalMutation()
                    runCurrent()
                    if (idx < 9) {
                        advanceTimeBy(100L)
                        runCurrent()
                    }
                }
                assertEquals(0, syncCalls.get(), "mutations must wait for debounce window")

                advanceTimeBy(1_400L)
                runCurrent()
                assertEquals(0, syncCalls.get(), "still inside 1.5s window after last mutation")

                advanceTimeBy(200L)
                runCurrent()
                withContext(Dispatchers.Default) {
                    withTimeout(RETRY_TIMEOUT_MS) { syncCompleted.await() }
                }
                assertEquals(1, syncCalls.get(), "10 rapid mutations must coalesce into 1 sync")
            } finally {
                bgScope.cancel()
            }
        }

    @Test
    fun `SyncManager gates autoDownloadNewEpisodes on mutation push and opts out of countItems`() =
        runTest {
            val dao = env.database.dao()
            configureRetryServer(cursor = "10")
            seedAutoDownloadPodcastFixture(dao)

            val audioDownloadCalls = AtomicInteger(0)
            val mutationSyncDone = CompletableDeferred<Unit>()
            val bgScope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())
            val syncManager =
                buildCustomSyncManager(
                    backgroundScope = bgScope,
                    mutationDebounceMs = 0L,
                ) { req ->
                    when {
                        req.url == "https://cdn.example.com/ep1.mp3" -> {
                            audioDownloadCalls.incrementAndGet()
                            HttpResponse(
                                statusCode = 200,
                                body = "",
                                bodyBytes = ByteArray(128) { 1 },
                            )
                        }
                        req.url.endsWith("/api/v1/sync/peer") -> {
                            mutationSyncDone.complete(Unit)
                            HttpResponse(statusCode = 200, body = okRetrySyncJson(syncSeq = 11L))
                        }
                        else -> {
                            HttpResponse(statusCode = 404, body = "{}")
                        }
                    }
                }
            try {
                // 1. Idle debounced mutation push (even with active auto-download feed on Wi-Fi):
                // gated off!
                syncManager.ensureSyncStatusLoaded()
                env.settings.settings.first()
                syncManager.notifyLocalMutation()
                runCurrent()
                withContext(Dispatchers.Default) {
                    withTimeout(RETRY_TIMEOUT_MS) { mutationSyncDone.await() }
                }
                advanceUntilIdle()
                assertEquals(0, audioDownloadCalls.get())

                // 2. Foreground sync on Wi-Fi with active auto-download feed / incoming podcast
                // triggers auto-download!
                val foregroundSync =
                    buildCustomSyncManager(
                        backgroundScope = null,
                        mutationDebounceMs = 0L,
                    ) { req ->
                        when {
                            req.url == "https://cdn.example.com/ep1.mp3" -> {
                                audioDownloadCalls.incrementAndGet()
                                HttpResponse(
                                    statusCode = 200,
                                    body = "",
                                    bodyBytes = ByteArray(128) { 1 },
                                )
                            }
                            req.url.endsWith("/api/v1/sync/peer") -> {
                                HttpResponse(
                                    statusCode = 200,
                                    body =
                                        """{"server_peer_id":"server","sync_seq":12,"server_hlc":"001797300000010-0000-server","sync_timestamp":"$RETRY_TS","has_more":false,"active_peers":[],"entries":[{"id":"ep-incoming","kind":"podcast_episode","title":"Incoming Ep","url":"https://pod.example.com/ep2","hlc":"001797300000010-0000-server","content":{"content_type":"audio","audio_url":"https://cdn.example.com/ep2.mp3"},"state":{"inbox_state":"unread","hlc":"001797300000010-0000-server"}}]}""",
                                )
                            }
                            else -> {
                                HttpResponse(statusCode = 404, body = "{}")
                            }
                        }
                    }
                assertTrue(foregroundSync.syncWithServer().isSuccess)
                assertTrue(audioDownloadCalls.get() >= 1)
            } finally {
                bgScope.cancel()
            }

            // 3. Opt-in includeItemCount check on PeerSyncCoordinator
            val coordinator = buildRetryCoordinator {
                HttpResponse(statusCode = 200, body = okRetrySyncJson(syncSeq = 13L))
            }
            val withoutCount =
                coordinator.syncAndCooperativePollDetailed(
                    currentSettings = env.settings.settings.first(),
                    includeCooperativePoll = false,
                    includeItemCount = false,
                )
            val withCount =
                coordinator.syncAndCooperativePollDetailed(
                    currentSettings = env.settings.settings.first(),
                    includeCooperativePoll = false,
                    includeItemCount = true,
                )
            assertEquals(0, withoutCount?.itemCount)
            val countedItems = withCount?.itemCount ?: 0
            assertTrue(countedItems >= 1)
        }

    @Test
    fun `BoardDao pruneExpiredBoardItemStates handles fractional ISO cutoffs and BoardPruneThrottle enforces hourly interval`() =
        runTest {
            val dao = env.database.dao()
            val boardId = "board-iso-prune"
            dao.upsertBoard(
                BoardEntity(
                    id = boardId,
                    adapterType = "hacker_news",
                    sourceKey = "top",
                    sourceUrl = "https://news.ycombinator.com/",
                    title = "HN",
                    createdAt = RETRY_TS,
                    updatedAt = RETRY_TS,
                    hlc = RETRY_HLC,
                )
            )
            dao.insertBoardItems(
                listOf(
                    BoardItemEntity(
                        boardId = boardId,
                        externalId = "in-snap",
                        rank = 1,
                        title = "Live",
                        url = "https://example.com/live",
                        fetchedAt = "2026-11-23T18:00:00Z",
                    )
                )
            )
            dao.upsertBoardItemStates(
                listOf(
                    boardState(boardId, "before-ms", "2026-11-21T18:59:59.999Z"),
                    boardState(boardId, "same-sec-after-ms", "2026-11-21T19:00:00.500Z"),
                    boardState(boardId, "exact-cutoff-ms", "2026-11-21T19:00:00.000Z"),
                    boardState(boardId, "empty-ts", ""),
                    boardState(boardId, "in-snap", "2026-11-10T00:00:00Z"),
                )
            )

            // Cutoff is 2026-11-21T19:00:00Z (48h before 2026-11-23T19:00:00Z)
            var nowMs = Instant.parse("2026-11-23T19:00:00Z").toEpochMilli()
            val throttle = BoardPruneThrottle(clockMs = { nowMs })

            val prunedFirst = throttle.pruneIfDue(dao, env.database.writeLock)
            assertEquals(1, prunedFirst)
            assertEquals(1, throttle.pruneExecutions)
            assertNull(dao.getBoardItemState(boardId, "before-ms"))
            assertNotNull(dao.getBoardItemState(boardId, "same-sec-after-ms"))
            assertNotNull(dao.getBoardItemState(boardId, "exact-cutoff-ms"))
            assertNotNull(dao.getBoardItemState(boardId, "empty-ts"))
            assertNotNull(dao.getBoardItemState(boardId, "in-snap"))

            // Within 1 hour: throttled (no execution)
            nowMs += BOARD_PRUNE_INTERVAL_MS - 1_000L
            assertEquals(0, throttle.pruneIfDue(dao, env.database.writeLock))
            assertEquals(1, throttle.pruneExecutions)

            // At >= 1 hour: executes again and prunes states that are now past 48h grace
            nowMs += 1_000L
            val prunedSecond = throttle.pruneIfDue(dao, env.database.writeLock)
            assertEquals(2, prunedSecond)
            assertEquals(2, throttle.pruneExecutions)
            assertNull(dao.getBoardItemState(boardId, "same-sec-after-ms"))
            assertNull(dao.getBoardItemState(boardId, "exact-cutoff-ms"))

            // Reset allows immediate re-run; verify fractional cutoff prunes .200Z and keeps .800Z
            throttle.reset()
            assertEquals(0, throttle.pruneIfDue(dao, env.database.writeLock))
            assertEquals(3, throttle.pruneExecutions)
            dao.upsertBoardItemStates(
                listOf(
                    boardState(boardId, "frac-before", "2026-11-21T20:00:00.200Z"),
                    boardState(boardId, "frac-after", "2026-11-21T20:00:00.800Z"),
                )
            )
            assertEquals(
                1,
                pruneExpiredBoardStatesInDao(dao, Instant.parse("2026-11-23T20:00:00.500Z")),
            )
            assertNull(dao.getBoardItemState(boardId, "frac-before"))
            assertNotNull(dao.getBoardItemState(boardId, "frac-after"))
        }

    @Test
    fun `PeerPollDecisionCache eliminates duplicate HRW FFI evaluations within the same poll pass`() {
        val now = Instant.parse("2026-12-16T12:00:00Z")
        val peers =
            listOf(
                PeerNodeDto(
                    peerId = RETRY_PEER_ID,
                    deviceName = "Pixel",
                    networkTier = "wifi",
                    weight = 1.0,
                    lastSeenAt = RETRY_TS,
                ),
                PeerNodeDto(
                    peerId = "server",
                    deviceName = "Server",
                    networkTier = "wired",
                    weight = 2.0,
                    lastSeenAt = RETRY_TS,
                ),
            )
        val feeds =
            (1..3).map { idx ->
                FeedRow(
                    id = "feed-$idx",
                    title = "Feed $idx",
                    url = "https://feeds.example.com/$idx.xml",
                    lastPolled = null,
                )
            }
        val boards =
            (1..2).map { idx ->
                BoardEntity(
                    id = "board-$idx",
                    adapterType = "hacker_news",
                    sourceKey = "top-$idx",
                    sourceUrl = "https://news.ycombinator.com/top-$idx",
                    title = "HN $idx",
                    createdAt = RETRY_TS,
                    updatedAt = RETRY_TS,
                    hlc = RETRY_HLC,
                )
            }
        val cache = PeerPollDecisionCache(RETRY_PEER_ID, peers)

        val firstPass =
            feeds.map { cache.shouldPollFeed(peers, it, now) } +
                boards.map { cache.shouldPollBoard(peers, it, now.epochSecond) }
        assertEquals(5, cache.ffiEvaluationCount)

        // Second pass with identical peers & timestamp hits cache with ZERO extra FFI evaluations
        val secondPass =
            feeds.map { cache.shouldPollFeed(peers, it, now) } +
                boards.map { cache.shouldPollBoard(peers, it, now.epochSecond) }
        assertEquals(firstPass, secondPass)
        assertEquals(5, cache.ffiEvaluationCount)

        // Updating peer weight invalidates cached decisions and re-evaluates
        val updatedPeers = peers.map {
            if (it.peerId == RETRY_PEER_ID) it.copy(weight = 5.0) else it
        }
        feeds.forEach { cache.shouldPollFeed(updatedPeers, it, now) }
        assertEquals(8, cache.ffiEvaluationCount)
    }

    private suspend fun configureRetryServer(cursor: String) {
        env.settings.update {
            it.copy(
                peerId = RETRY_PEER_ID,
                deviceName = "Pixel",
                serverUrl = RETRY_SERVER_URL,
                bearerToken = "tok-retry",
                lastPeerSyncCursor = cursor,
            )
        }
    }

    private fun buildRetryCoordinator(
        handler: suspend (HttpRequest) -> HttpResponse
    ): PeerSyncCoordinator =
        PeerSyncCoordinator(
            dao = env.database.dao(),
            writeLock = env.database.writeLock,
            serverApi = tailnetServerApi(handler),
            catalogStore = env.repository.catalog,
            onSyncCursorUpdated = { cursor ->
                env.settings.update { it.copy(lastPeerSyncCursor = cursor) }
            },
        )

    private fun buildCustomSyncManager(
        backgroundScope: CoroutineScope?,
        mutationDebounceMs: Long,
        transport: suspend (HttpRequest) -> HttpResponse,
    ): SyncManager {
        val fetcher = PublicWebFetcher(transport)
        val serverApi = tailnetServerApi(transport)
        val tierProvider = tailnetNetworkTierProvider { NetworkTier.WIFI }
        val offlineCache =
            OfflineCacheManager(
                dao = env.database.dao(),
                serverApi = serverApi,
                settings = env.settings,
                writeLock = env.database.writeLock,
                publicWebFetcher = fetcher,
                cacheDir = tempDir,
                networkTierProvider = tierProvider,
            )
        val catalog = CatalogStore(dao = env.database.dao(), writeLock = env.database.writeLock)
        return SyncManager(
            database = env.database,
            serverApi = serverApi,
            settings = env.settings,
            networkTierProvider = tierProvider,
            publicWebFetcher = fetcher,
            boardAdapterRegistry = BoardAdapterRegistry.default(fetcher),
            offlineCacheManager = offlineCache,
            catalogSync = catalog,
            backgroundScope = backgroundScope,
            mutationDebounceMs = mutationDebounceMs,
        )
    }

    private suspend fun seedSizedDirtyEntries(
        dao: RocheDao,
        ids: List<String>,
        summaryLen: Int,
    ) {
        dao.upsertEntry(
            EntryEntity(
                id = RETRY_LIST_ID,
                kind = "collection",
                title = "Retry List",
                createdAt = RETRY_TS,
                updatedAt = RETRY_TS,
                hlc = RETRY_HLC,
                isLocalDirty = false,
            )
        )
        dao.upsertCollectionSpec(CollectionSpecEntity(RETRY_LIST_ID, role = "list"))
        val summary = "s".repeat(summaryLen)
        for (id in ids) {
            dao.upsertEntry(
                EntryEntity(
                    id = id,
                    kind = "article",
                    title = "Article $id",
                    url = "https://example.com/$id",
                    summary = summary,
                    createdAt = RETRY_TS,
                    updatedAt = RETRY_TS,
                    hlc = RETRY_HLC,
                    isLocalDirty = true,
                )
            )
            dao.upsertCollectionEntry(
                CollectionEntryEntity(
                    collectionId = RETRY_LIST_ID,
                    entryId = id,
                    addedAt = RETRY_TS,
                    hlc = RETRY_HLC,
                    isLocalDirty = true,
                )
            )
        }
    }

    private suspend fun seedStandaloneDirtyEntries(
        dao: RocheDao,
        ids: List<String>,
        summaryLen: Int,
    ) {
        val summary = "s".repeat(summaryLen)
        for (id in ids) {
            dao.upsertEntry(
                EntryEntity(
                    id = id,
                    kind = "article",
                    title = "Article $id",
                    url = "https://example.com/$id",
                    summary = summary,
                    createdAt = RETRY_TS,
                    updatedAt = RETRY_TS,
                    hlc = RETRY_HLC,
                    isLocalDirty = true,
                )
            )
        }
    }

    private suspend fun seedAutoDownloadPodcastFixture(dao: RocheDao) {
        val freshNowIso = nowUtcIso()
        dao.upsertFeed(
            FeedRow(
                id = "pod-auto",
                title = "Auto Pod",
                url = "https://pod.example.com/feed.xml",
                feedType = "podcast",
                pollInterval = 1_440,
                isActive = true,
                autoDownloadEpisodes = true,
                lastPolled = freshNowIso,
            ),
            markDirty = false,
        )
        dao.upsertFeedSource(
            FeedSourceEntity(
                collectionId = "pod-auto",
                feedUrl = "https://pod.example.com/feed.xml",
                sourceType = "podcast",
                feedTitle = "Auto Pod",
                pollInterval = 1_440,
                isActive = true,
                autoDownloadEpisodes = true,
                lastPolledAt = freshNowIso,
                hlc = RETRY_HLC,
                isLocalDirty = false,
            )
        )
        dao.upsertEntry(
            EntryEntity(
                id = "ep-1",
                kind = "podcast_episode",
                title = "Episode 1",
                url = "https://pod.example.com/ep1",
                createdAt = RETRY_TS,
                updatedAt = RETRY_TS,
                hlc = RETRY_HLC,
                isLocalDirty = false,
            )
        )
        dao.upsertEntryContent(
            EntryContentEntity(
                entryId = "ep-1",
                contentType = "audio",
                audioUrl = "https://cdn.example.com/ep1.mp3",
            )
        )
        dao.upsertEntryState(
            EntryStateEntity(
                entryId = "ep-1",
                inboxState = "unread",
                updatedAt = RETRY_TS,
                isCachedOffline = false,
                hlc = RETRY_HLC,
                isLocalDirty = false,
            )
        )
        dao.upsertCollectionEntry(
            CollectionEntryEntity(
                collectionId = "pod-auto",
                entryId = "ep-1",
                addedAt = RETRY_TS,
                hlc = RETRY_HLC,
                isLocalDirty = false,
            )
        )
    }

    private fun boardState(boardId: String, externalId: String, ts: String): BoardItemStateEntity =
        BoardItemStateEntity(
            boardId = boardId,
            externalId = externalId,
            seenAt = ts.ifEmpty { null },
            lastSeenInSnapshotAt = ts,
            updatedAt = ts,
            hlc = RETRY_HLC,
        )

    private fun okRetrySyncJson(syncSeq: Long): String =
        """{"server_peer_id":"server","sync_seq":$syncSeq,"server_hlc":"$RETRY_HLC","sync_timestamp":"$RETRY_TS","has_more":false,"active_peers":[]}"""
}
