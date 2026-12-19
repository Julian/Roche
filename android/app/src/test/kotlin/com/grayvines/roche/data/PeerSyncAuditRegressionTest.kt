package com.grayvines.roche.data

import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.data.boards.BoardAdapter
import com.grayvines.roche.data.boards.BoardAdapterRegistry
import com.grayvines.roche.data.boards.BoardPollBatch
import com.grayvines.roche.data.boards.BoardPollCandidate
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.local.BoardItemStateEntity
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ComparisonEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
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
import com.grayvines.roche.data.remote.PeerSyncRequestDto
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.ProblemDetailsException
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.RocheProblemTypes
import com.grayvines.roche.data.remote.SyncCollectionEntryDto
import com.grayvines.roche.data.remote.SyncConsumptionLogDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncEntryStateDto
import com.grayvines.roche.data.remote.SyncTombstoneDto
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.sync.FLAG_LOCAL_THROUGHPUT_WEIGHT
import com.grayvines.roche.data.sync.MAX_PEER_SYNC_PAYLOAD_BYTES
import com.grayvines.roche.data.sync.OverflowDrainState
import com.grayvines.roche.data.sync.PeerPollDecisionCache
import com.grayvines.roche.data.sync.PeerSyncRequestConfig
import com.grayvines.roche.data.sync.SinglePeerSyncResult
import com.grayvines.roche.data.sync.buildRetriedTrackedRequest
import com.grayvines.roche.data.sync.buildTrackedPeerSyncRequest
import com.grayvines.roche.data.sync.hasIncomingAutoDownloadTrigger
import com.grayvines.roche.data.sync.pollCooperativeFeedsAndBoardsConcurrently
import com.grayvines.roche.data.sync.retrySyncRoundAfter413
import com.grayvines.roche.data.sync.splitEntriesInMemoryFor413
import com.grayvines.roche.data.sync.splitNonEntrySlicesFor413Retry
import com.grayvines.roche.media.OfflineCacheManager
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.BoardOrderMode
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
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

@OptIn(ExperimentalCoroutinesApi::class)
class PeerSyncAuditRegressionTest {
    private lateinit var tempDir: File
    private lateinit var env: TestRocheEnv

    @BeforeEach
    fun setUp() {
        tempDir = Files.createTempDirectory("roche-audit-reg-test").toFile()
        env = TestRocheEnv(tempDir, "peer_sync_audit_reg.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        env.close()
        tempDir.deleteRecursively()
    }

    @Test
    fun `BoardDao pruneExpiredBoardItemStates handles Rust microseconds plus-zero and offsets`() =
        runTest {
            val dao = env.database.dao()
            val boardId = "board-rfc3339-prune"
            dao.upsertBoard(auditBoardEntity(boardId))
            dao.insertBoardItems(
                listOf(
                    BoardItemEntity(
                        boardId = boardId,
                        externalId = "active-snap",
                        rank = 1,
                        title = "Still in Snapshot",
                        url = "https://example.com/active",
                        fetchedAt = AUDIT_TS,
                    )
                )
            )
            dao.upsertBoardItemStates(
                listOf(
                    auditBoardState(boardId, "rust-micro-live", "2026-11-21T20:00:00.500123Z"),
                    auditBoardState(boardId, "plus-zero-live", "2026-11-21T20:00:00.500+00:00"),
                    auditBoardState(boardId, "neg-offset-live", "2026-11-21T16:00:00-05:00"),
                    auditBoardState(boardId, "pos-offset-old", "2026-11-22T09:00:00+14:00"),
                    auditBoardState(boardId, "utc-old", "2026-11-21T19:59:59Z"),
                    auditBoardState(boardId, "active-snap", "2026-11-20T00:00:00Z"),
                )
            )

            val pruned = dao.pruneExpiredBoardItemStates("2026-11-21T20:00:00.500Z")
            assertEquals(2, pruned)

            assertNotNull(dao.getBoardItemState(boardId, "rust-micro-live"))
            assertNotNull(dao.getBoardItemState(boardId, "plus-zero-live"))
            assertNotNull(dao.getBoardItemState(boardId, "neg-offset-live"))
            assertNotNull(dao.getBoardItemState(boardId, "active-snap"))
            assertNull(dao.getBoardItemState(boardId, "pos-offset-old"))
            assertNull(dao.getBoardItemState(boardId, "utc-old"))
        }

    @Test
    fun `PeerSyncOut preserves entry packing under large slices clamps HTML and tracks empty board snapshots`() =
        runTest {
            val dao = env.database.dao()
            seedEntryDependentHeavySlices(dao, entryCount = 20)
            val packedBatch =
                buildTrackedPeerSyncRequest(
                    dao = dao,
                    config =
                        PeerSyncRequestConfig(
                            peerId = "android-audit",
                            deviceName = "Pixel",
                            sinceSeq = 10L,
                            maxPayloadBytes = 200_000,
                        ),
                )
            val packedArticleIds =
                packedBatch.request.entries.filter { it.kind == "article" }.map { it.id }
            assertEquals(
                20,
                packedArticleIds.size,
                "Entry-dependent pre-filter slices must not collapse entry packing to 1 entry/round",
            )

            // Part B: 2.5 MB local contentHtml is clamped to maxInlineHtmlBytes (~512 KB) so two
            // articles fit in a 2.5 MB payload budget instead of falsely overflowing.
            val freshEnv =
                TestRocheEnv(
                    File(tempDir, "html-clamp").apply { mkdirs() },
                    "html_clamp.preferences_pb",
                )
            try {
                val htmlDao = freshEnv.database.dao()
                val giantHtml = "<p>" + "a".repeat(2_500_000) + "</p>"
                for (idx in 1..2) {
                    val id = "giant-html-$idx"
                    htmlDao.upsertEntry(auditArticleEntry(id, isLocalDirty = true))
                    htmlDao.upsertEntryContent(
                        EntryContentEntity(id, contentType = "article", contentHtml = giantHtml)
                    )
                }
                val htmlBatch =
                    buildTrackedPeerSyncRequest(
                        dao = htmlDao,
                        config =
                            PeerSyncRequestConfig(
                                peerId = "android-audit",
                                deviceName = "Pixel",
                                sinceSeq = 10L,
                                maxPayloadBytes = 2_500_000,
                            ),
                    )
                assertEquals(2, htmlBatch.request.entries.size)
                assertTrue(htmlBatch.byteOverflowEntryIds.isEmpty())
                for (dto in htmlBatch.request.entries) {
                    val wireHtmlBytes =
                        checkNotNull(dto.content?.contentHtml).toByteArray(Charsets.UTF_8).size
                    assertTrue(wireHtmlBytes <= 512_000)
                }

                // Part C: empty dirty board snapshot stripped on 413 stays tracked in deferred
                // boardSnapshotIds.
                val boardId = "board-empty-snap"
                htmlDao.upsertBoard(
                    auditBoardEntity(boardId)
                        .copy(
                            isLocalDirty = false,
                            isSnapshotDirty = true,
                            snapshotHlc = AUDIT_HLC,
                        )
                )
                val emptySnapBatch =
                    buildTrackedPeerSyncRequest(
                        dao = htmlDao,
                        config =
                            PeerSyncRequestConfig(
                                peerId = "android-audit",
                                deviceName = "Pixel",
                                sinceSeq = 10L,
                            ),
                    )
                assertTrue(boardId in emptySnapBatch.sentBoardSnapshotIds)
                val strippedReq =
                    emptySnapBatch.request.copy(
                        boards = emptySnapBatch.request.boards.map { it.copy(snapshotItems = null) }
                    )
                val retriedTracked = buildRetriedTrackedRequest(emptySnapBatch, strippedReq)
                assertTrue(boardId in retriedTracked.deferredOverflow.boardSnapshotIds)
            } finally {
                freshEnv.close()
            }
        }

    @Test
    fun `SyncManager auto-download handles Cellular-to-WiFi pickup and content-omitted deltas`() =
        runTest {
            val dao = env.database.dao()
            configureAuditServer(cursor = "10")
            seedAuditAutoDownloadPodcast(dao)

            val currentTier = AtomicReference(NetworkTier.CELLULAR)
            val audioDownloads = AtomicInteger(0)
            val nextResponseBody = AtomicReference(incomingPodcastSyncJson(syncSeq = 11L))
            val mutationDone = AtomicReference(CompletableDeferred<Unit>())
            val bgScope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())
            val syncManager =
                buildAuditSyncManager(
                    backgroundScope = bgScope,
                    mutationDebounceMs = 0L,
                    tierProvider = { currentTier.get() },
                ) { req ->
                    when {
                        req.url == "https://cdn.example.com/audit-ep1.mp3" -> {
                            audioDownloads.incrementAndGet()
                            HttpResponse(
                                statusCode = 200,
                                body = "",
                                bodyBytes = ByteArray(128) { 1 },
                            )
                        }
                        req.url.endsWith("/api/v1/sync/peer") -> {
                            mutationDone.get().complete(Unit)
                            HttpResponse(statusCode = 200, body = nextResponseBody.get())
                        }
                        else -> {
                            HttpResponse(statusCode = 404, body = "{}")
                        }
                    }
                }
            try {
                // 1. Incoming podcast on Cellular: sets pending flag without downloading off Wi-Fi
                assertTrue(syncManager.syncWithServer().isSuccess)
                assertEquals(0, audioDownloads.get())

                // 2. Switch to Wi-Fi and run an idle debounced mutation push -> pending flag fires!
                currentTier.set(NetworkTier.WIFI)
                nextResponseBody.set(okAuditSyncJson(syncSeq = 12L))
                val wifiDone = CompletableDeferred<Unit>()
                mutationDone.set(wifiDone)
                syncManager.notifyLocalMutation()
                runCurrent()
                withContext(Dispatchers.Default) {
                    withTimeout(AUDIT_TIMEOUT_MS) { wifiDone.await() }
                }
                awaitCondition { audioDownloads.get() >= 1 }
                val afterFirstWifiCount = audioDownloads.get()
                assertTrue(afterFirstWifiCount >= 1)

                // 3. Periodic Wi-Fi sync with active auto-download feed picks up another uncached
                // episode even when the server delta is idle.
                seedExtraUncachedEpisode(dao, "audit-ep-2", "https://cdn.example.com/audit-ep2.mp3")
                val ep2Downloads = AtomicInteger(0)
                val periodicSync =
                    buildAuditSyncManager(
                        backgroundScope = null,
                        mutationDebounceMs = 0L,
                        tierProvider = { NetworkTier.WIFI },
                    ) { req ->
                        when {
                            req.url == "https://cdn.example.com/audit-ep2.mp3" -> {
                                ep2Downloads.incrementAndGet()
                                HttpResponse(
                                    statusCode = 200,
                                    body = "",
                                    bodyBytes = ByteArray(128) { 2 },
                                )
                            }
                            req.url.endsWith("/api/v1/sync/peer") -> {
                                HttpResponse(
                                    statusCode = 200,
                                    body = okAuditSyncJson(syncSeq = 13L),
                                )
                            }
                            else -> {
                                HttpResponse(statusCode = 404, body = "{}")
                            }
                        }
                    }
                assertTrue(periodicSync.runBackgroundPeerSyncAndPoll().isSuccess)
                assertEquals(1, ep2Downloads.get())

                // 4. Content-omitted unread state delta on existing audio entry triggers download
                val contentOmittedResp =
                    PeerSyncResponseDto(
                        serverPeerId = "server",
                        syncTimestamp = AUDIT_TS,
                        entries =
                            listOf(
                                SyncEntryRecordDto(
                                    id = "audit-ep-1",
                                    kind = "article",
                                    title = "Existing Audio",
                                    hlc = AUDIT_HLC,
                                    state =
                                        SyncEntryStateDto(inboxState = "unread", hlc = AUDIT_HLC),
                                )
                            ),
                    )
                assertTrue(hasIncomingAutoDownloadTrigger(dao, contentOmittedResp))

                // 5. Membership-only delta linking an entry to an active auto-download feed
                val membershipOnlyResp =
                    PeerSyncResponseDto(
                        serverPeerId = "server",
                        syncTimestamp = AUDIT_TS,
                        collectionEntries =
                            listOf(
                                SyncCollectionEntryDto(
                                    collectionId = "audit-pod-feed",
                                    entryId = "any-ep",
                                    addedAt = AUDIT_TS,
                                    hlc = AUDIT_HLC,
                                )
                            ),
                    )
                assertTrue(hasIncomingAutoDownloadTrigger(dao, membershipOnlyResp))
            } finally {
                bgScope.cancel()
            }
        }

    @Test
    fun `SyncManager debounce hits max wait cap triggers follow-up during active sync and cancels`() =
        runTest {
            configureAuditServer(cursor = "10")

            // Part A: Continuous mutations hit max-wait cap without starving.
            val capCalls = AtomicInteger(0)
            val capDone = CompletableDeferred<Unit>()
            val capScope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())
            val capManager =
                buildAuditSyncManager(
                    backgroundScope = capScope,
                    mutationDebounceMs = 1_000L,
                ) {
                    capCalls.incrementAndGet()
                    capDone.complete(Unit)
                    HttpResponse(statusCode = 200, body = okAuditSyncJson(syncSeq = 11L))
                }
            try {
                capManager.ensureSyncStatusLoaded()
                env.settings.settings.first()
                repeat(7) {
                    capManager.notifyLocalMutation()
                    runCurrent()
                    advanceTimeBy(700L)
                    runCurrent()
                }
                withContext(Dispatchers.Default) {
                    withTimeout(AUDIT_TIMEOUT_MS) { capDone.await() }
                }
                assertTrue(capCalls.get() >= 1, "Continuous mutations must fire at max-wait cap")
            } finally {
                capScope.cancel()
            }

            // Part B: Mutation arriving during an active sync triggers a follow-up sync.
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val secondDone = CompletableDeferred<Unit>()
            val followUpCalls = AtomicInteger(0)
            val followScope =
                CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())
            val followManager =
                buildAuditSyncManager(
                    backgroundScope = followScope,
                    mutationDebounceMs = 500L,
                ) {
                    val callNum = followUpCalls.incrementAndGet()
                    if (callNum == 1) {
                        firstStarted.complete(Unit)
                        releaseFirst.await()
                    } else {
                        secondDone.complete(Unit)
                    }
                    HttpResponse(
                        statusCode = 200,
                        body = okAuditSyncJson(syncSeq = 11L + callNum),
                    )
                }
            try {
                followManager.ensureSyncStatusLoaded()
                env.settings.settings.first()
                followManager.notifyLocalMutation()
                runCurrent()
                advanceTimeBy(600L)
                runCurrent()
                withContext(Dispatchers.Default) {
                    withTimeout(AUDIT_TIMEOUT_MS) { firstStarted.await() }
                }
                followManager.notifyLocalMutation()
                runCurrent()
                releaseFirst.complete(Unit)
                awaitCondition { followManager.isSyncActive.value.not() }
                advanceTimeBy(600L)
                runCurrent()
                withContext(Dispatchers.Default) {
                    withTimeout(AUDIT_TIMEOUT_MS) { secondDone.await() }
                }
                assertEquals(2, followUpCalls.get())
            } finally {
                followScope.cancel()
            }

            // Part C: cancelActiveSync() during debounce wait aborts the pending debounced sync.
            val cancelCalls = AtomicInteger(0)
            val cancelScope =
                CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())
            val cancelManager =
                buildAuditSyncManager(
                    backgroundScope = cancelScope,
                    mutationDebounceMs = 1_500L,
                ) {
                    cancelCalls.incrementAndGet()
                    HttpResponse(statusCode = 200, body = okAuditSyncJson(syncSeq = 15L))
                }
            try {
                cancelManager.ensureSyncStatusLoaded()
                env.settings.settings.first()
                cancelManager.notifyLocalMutation()
                runCurrent()
                advanceTimeBy(500L)
                runCurrent()
                assertTrue(cancelManager.cancelActiveSync())
                advanceTimeBy(10_000L)
                runCurrent()
                assertEquals(0, cancelCalls.get())
            } finally {
                cancelScope.cancel()
            }
        }

    @Test
    fun `OverflowDrainState locks recovery ceiling after post-recovery 413 without oscillation`() {
        val baseSettings = Settings(serverUrl = "http://127.0.0.1:8080", bearerToken = "tok")
        val initialRound =
            SinglePeerSyncResult(
                response = PeerSyncResponseDto(serverPeerId = "srv", syncTimestamp = AUDIT_TS),
                sentEntryIds = setOf("e0", "e1"),
                byteOverflowEntryIds = (2 until 20).mapTo(LinkedHashSet()) { "e$it" },
                sentAnyPayload = true,
                had413Retry = true,
                acceptedSplitBudgetBytes = 500_000,
                acceptedSplitMaxEntries = 2,
            )
        val state =
            OverflowDrainState.create(
                initialSettings = baseSettings,
                initialCaughtUp = true,
                initialDigest = null,
                initialRound = initialRound,
            )
        assertEquals(2, state.budgets.maxEntries)
        assertEquals(500_000, state.budgets.maxPayloadBytes)

        // Two clean rounds trigger a single recovery probe doubling 2 -> 4.
        repeat(2) { idx ->
            val prev = state.snapshotProgress()
            val sentId = "e${2 + idx}"
            state.queues.alreadySentIds.add(sentId)
            val cleanRound =
                SinglePeerSyncResult(
                    response = PeerSyncResponseDto(serverPeerId = "srv", syncTimestamp = AUDIT_TS),
                    sentEntryIds = setOf(sentId),
                    sentAnyPayload = true,
                )
            state.updateAfterRound(cleanRound, setOf(sentId), prev)
        }
        assertEquals(4, state.budgets.maxEntries)
        assertEquals(1_000_000, state.budgets.maxPayloadBytes)

        // Recovery probe hits 413 without server max_bytes and falls back to 2 / 500_000.
        val probePrev = state.snapshotProgress()
        state.queues.alreadySentIds.add("e4")
        val failedProbe =
            SinglePeerSyncResult(
                response = PeerSyncResponseDto(serverPeerId = "srv", syncTimestamp = AUDIT_TS),
                sentEntryIds = setOf("e4"),
                sentAnyPayload = true,
                had413Retry = true,
                acceptedSplitBudgetBytes = 500_000,
                acceptedSplitMaxEntries = 2,
            )
        state.updateAfterRound(failedProbe, setOf("e4"), probePrev)
        assertEquals(2, state.budgets.maxEntries)
        assertEquals(500_000, state.budgets.maxPayloadBytes)

        // 6 more consecutive clean rounds must NOT re-double past the locked ceiling!
        repeat(6) { idx ->
            val prev = state.snapshotProgress()
            val sentId = "e${5 + idx}"
            state.queues.alreadySentIds.add(sentId)
            val cleanRound =
                SinglePeerSyncResult(
                    response = PeerSyncResponseDto(serverPeerId = "srv", syncTimestamp = AUDIT_TS),
                    sentEntryIds = setOf(sentId),
                    sentAnyPayload = true,
                )
            state.updateAfterRound(cleanRound, setOf(sentId), prev)
            assertEquals(2, state.budgets.maxEntries)
            assertEquals(500_000, state.budgets.maxPayloadBytes)
        }
    }

    @Test
    fun `PeerSync413Split isolates single entry drops heaviest non-entry slice and drops orphan merge stubs`() =
        runTest {
            val tinyEntry = SyncEntryRecordDto(id = "small-1", kind = "article", title = "Tiny")
            val hugeLog =
                SyncConsumptionLogDto(
                    id = "huge-log",
                    entryId = "clean-other",
                    ts = AUDIT_TS,
                    status = "consumed",
                    notes = "n".repeat(250_000),
                    hlc = AUDIT_HLC,
                )
            val smallTomb =
                SyncTombstoneDto(
                    entityType = "entry",
                    naturalKey = "url:https://example.com/old",
                    deletedAt = AUDIT_TS,
                    hlc = AUDIT_HLC,
                )
            val initialProblem =
                ProblemDetailsException(
                    statusCode = 413,
                    title = "Payload Too Large",
                    detail = "too big",
                    problemType = RocheProblemTypes.PAYLOAD_TOO_LARGE,
                )

            // 1. Small single entry + huge non-entry log: isolates [tinyEntry] alone (NO
            // quarantine!)
            val reqWithHugeLog =
                PeerSyncRequestDto(
                    peerId = "android-audit",
                    deviceName = "Pixel",
                    entries = listOf(tinyEntry),
                    consumptionLog = listOf(hugeLog),
                    tombstones = listOf(smallTomb),
                )
            val attempts = ArrayList<PeerSyncRequestDto>()
            val isolatedOk =
                retrySyncRoundAfter413(
                    originalRequest = reqWithHugeLog,
                    initialProblem = initialProblem,
                    currentMaxPayloadBytes = MAX_PEER_SYNC_PAYLOAD_BYTES,
                ) { nextReq ->
                    attempts.add(nextReq)
                    PeerSyncResponseDto(serverPeerId = "srv", syncTimestamp = AUDIT_TS)
                }
            assertEquals(1, attempts.size)
            assertEquals(listOf("small-1"), attempts[0].entries.map { it.id })
            assertTrue(attempts[0].consumptionLog.isEmpty())
            assertTrue(checkNotNull(isolatedOk).failedEntryIdsOn413.orEmpty().isEmpty())

            // 2. If [tinyEntry] ALONE still hits 413, THEN mark it failedSingleEntryId
            val quarantineAttempts = ArrayList<PeerSyncRequestDto>()
            val quarantinedResult =
                retrySyncRoundAfter413(
                    originalRequest = reqWithHugeLog,
                    initialProblem = initialProblem,
                    currentMaxPayloadBytes = MAX_PEER_SYNC_PAYLOAD_BYTES,
                ) { nextReq ->
                    quarantineAttempts.add(nextReq)
                    if (nextReq.entries.isNotEmpty()) {
                        throw initialProblem
                    }
                    PeerSyncResponseDto(serverPeerId = "srv", syncTimestamp = AUDIT_TS)
                }
            assertEquals(2, quarantineAttempts.size)
            assertEquals(setOf("small-1"), checkNotNull(quarantinedResult).failedEntryIdsOn413)

            // 3. Size-1 huge consumptionLog + size-1 small tombstone -> drops ONLY heaviest slice
            val singleSlicesReq =
                PeerSyncRequestDto(
                    peerId = "android-audit",
                    deviceName = "Pixel",
                    consumptionLog = listOf(hugeLog),
                    tombstones = listOf(smallTomb),
                )
            val droppedHeaviest = checkNotNull(splitNonEntrySlicesFor413Retry(singleSlicesReq))
            assertTrue(droppedHeaviest.consumptionLog.isEmpty())
            assertEquals(listOf(smallTomb), droppedHeaviest.tombstones)

            // 4. Merge stub pointing to dropped merge target is also dropped across 413 split
            val stubA =
                SyncEntryRecordDto(
                    id = "stub-a",
                    kind = "article",
                    title = "Stub A",
                    mergedIntoId = "target-c",
                )
            val normalB = SyncEntryRecordDto(id = "normal-b", kind = "article", title = "Normal B")
            val targetC = SyncEntryRecordDto(id = "target-c", kind = "article", title = "Target C")
            val mergeReq =
                PeerSyncRequestDto(
                    peerId = "android-audit",
                    deviceName = "Pixel",
                    entries = listOf(stubA, normalB, targetC),
                )
            val splitMerge =
                splitEntriesInMemoryFor413(
                    request = mergeReq,
                    targetPayloadBytes = 50_000,
                    hasServerMaxBytes = false,
                )
            val keptIds = splitMerge.request.entries.map { it.id }.toSet()
            assertFalse("target-c" in keptIds)
            assertFalse(
                "stub-a" in keptIds,
                "Merge stub must not be sent without its dropped target",
            )
            assertTrue("normal-b" in keptIds)
        }

    @Test
    fun `pollCooperativeFeedsAndBoardsConcurrently enforces Semaphore combines weight and cancels`() =
        runTest {
            val dao = env.database.dao()
            // Part A: 1 feed + 1 board rendezvous proves feed & board execute concurrently.
            dao.upsertFeed(
                FeedRow(
                    id = "conc-feed-1",
                    title = "Feed 1",
                    url = "https://feeds.example.com/f1.xml",
                    feedType = "rss",
                    pollInterval = 30,
                    isActive = true,
                    lastPolled = "2020-01-01T00:00:00Z",
                ),
                markDirty = false,
            )
            dao.upsertBoard(
                auditBoardEntity("conc-board-1")
                    .copy(
                        sourceKey = "top-1",
                        sourceUrl = "https://boards.example.com/b1",
                        lastPolledAt = "2020-01-01T00:00:00Z",
                    )
            )
            val feedEntered = CompletableDeferred<Unit>()
            val boardEntered = CompletableDeferred<Unit>()
            val overlapCombined =
                withContext(Dispatchers.Default) {
                    pollCooperativeFeedsAndBoardsConcurrently(
                        dao = dao,
                        publicWebFetcher =
                            PublicWebFetcher { req ->
                                feedEntered.complete(Unit)
                                withTimeout(AUDIT_TIMEOUT_MS) { boardEntered.await() }
                                HttpResponse(statusCode = 200, body = minimalAuditRss(req.url))
                            },
                        localPeerId = "android-audit",
                        activePeers = emptyList(),
                        writeLock = env.database.writeLock,
                        adapterRegistry =
                            BoardAdapterRegistry(
                                listOf(
                                    FakeDelayedBoardAdapter { sourceKey ->
                                        boardEntered.complete(Unit)
                                        withTimeout(AUDIT_TIMEOUT_MS) { feedEntered.await() }
                                        Result.success(auditBoardBatch(sourceKey))
                                    }
                                )
                            ),
                        maxConcurrency = 2,
                    )
                }
            assertEquals(2, overlapCombined.polledCount)
            assertNotNull(overlapCombined.measuredWeight)
            assertEquals(
                overlapCombined.measuredWeight.toString(),
                dao.getLocalSyncFlag(FLAG_LOCAL_THROUGHPUT_WEIGHT),
            )

            // Part B: 2 feeds + 2 boards with maxConcurrency = 2 reaches 2 and never exceeds 2.
            for (idx in 1..2) {
                dao.upsertFeed(
                    FeedRow(
                        id = "sem-feed-$idx",
                        title = "Sem Feed $idx",
                        url = "https://feeds.example.com/sem-$idx.xml",
                        feedType = "rss",
                        pollInterval = 30,
                        isActive = true,
                        lastPolled = "2020-01-01T00:00:00Z",
                    ),
                    markDirty = false,
                )
                dao.upsertBoard(
                    auditBoardEntity("sem-board-$idx")
                        .copy(
                            sourceKey = "sem-$idx",
                            sourceUrl = "https://boards.example.com/sem-$idx",
                            lastPolledAt = "2020-01-01T00:00:00Z",
                        )
                )
            }
            val inFlight = AtomicInteger(0)
            val maxInFlight = AtomicInteger(0)
            val twoInFlight = CompletableDeferred<Unit>()
            val semCombined =
                withContext(Dispatchers.Default) {
                    pollCooperativeFeedsAndBoardsConcurrently(
                        dao = dao,
                        publicWebFetcher =
                            PublicWebFetcher { req ->
                                val cur = inFlight.incrementAndGet()
                                maxInFlight.accumulateAndGet(cur, ::maxOf)
                                if (cur >= 2) twoInFlight.complete(Unit)
                                withTimeout(AUDIT_TIMEOUT_MS) { twoInFlight.await() }
                                inFlight.decrementAndGet()
                                HttpResponse(statusCode = 200, body = minimalAuditRss(req.url))
                            },
                        localPeerId = "android-audit",
                        activePeers = emptyList(),
                        writeLock = env.database.writeLock,
                        adapterRegistry =
                            BoardAdapterRegistry(
                                listOf(
                                    FakeDelayedBoardAdapter { sourceKey ->
                                        val cur = inFlight.incrementAndGet()
                                        maxInFlight.accumulateAndGet(cur, ::maxOf)
                                        if (cur >= 2) twoInFlight.complete(Unit)
                                        withTimeout(AUDIT_TIMEOUT_MS) { twoInFlight.await() }
                                        inFlight.decrementAndGet()
                                        Result.success(auditBoardBatch(sourceKey))
                                    }
                                )
                            ),
                        maxConcurrency = 2,
                    )
                }
            assertEquals(4, semCombined.polledCount)
            assertEquals(
                2,
                maxInFlight.get(),
                "Shared Semaphore must cap combined concurrency at 2",
            )

            // Part C: PeerPollDecisionCache namespaces feed vs board sharing an ID and invalidates
            // when lastPolled changes.
            val sharedId = "shared-source-id"
            val cache = PeerPollDecisionCache("android-audit", emptyList())
            val now = Instant.parse("2026-11-25T12:00:00Z")
            val dueFeed =
                FeedRow(
                    id = sharedId,
                    title = "Due Feed",
                    url = "https://feeds.example.com/shared.xml",
                    pollInterval = 30,
                    isActive = true,
                    lastPolled = "2020-01-01T00:00:00Z",
                )
            val freshBoard =
                auditBoardEntity(sharedId)
                    .copy(
                        pollInterval = 60,
                        lastPolledAt = "2026-11-25T11:55:00Z",
                    )
            assertTrue(cache.shouldPollFeed(emptyList(), dueFeed, now))
            assertFalse(cache.shouldPollBoard(emptyList(), freshBoard, now.epochSecond))
            assertEquals(2, cache.ffiEvaluationCount)
            val freshFeed = dueFeed.copy(lastPolled = "2026-11-25T11:55:00Z")
            assertFalse(cache.shouldPollFeed(emptyList(), freshFeed, now))
            assertEquals(3, cache.ffiEvaluationCount)

            // Part D: Cancellation propagation on in-flight concurrent poll.
            dao.upsertFeed(
                FeedRow(
                    id = "cancel-feed",
                    title = "Hanging Feed",
                    url = "https://feeds.example.com/hang.xml",
                    feedType = "rss",
                    pollInterval = 30,
                    isActive = true,
                    lastPolled = "2020-01-01T00:00:00Z",
                ),
                markDirty = false,
            )
            val hangStarted = CompletableDeferred<Unit>()
            val cancelledFlag = CompletableDeferred<Unit>()
            val hangingFetcher = PublicWebFetcher {
                hangStarted.complete(Unit)
                try {
                    awaitCancellation()
                } catch (err: CancellationException) {
                    cancelledFlag.complete(Unit)
                    throw err
                }
            }
            val pollJob =
                launch(Dispatchers.Default) {
                    pollCooperativeFeedsAndBoardsConcurrently(
                        dao = dao,
                        publicWebFetcher = hangingFetcher,
                        localPeerId = "android-audit",
                        activePeers = emptyList(),
                        writeLock = env.database.writeLock,
                        adapterRegistry = BoardAdapterRegistry(emptyList()),
                        maxConcurrency = 2,
                    )
                }
            withContext(Dispatchers.Default) {
                withTimeout(AUDIT_TIMEOUT_MS) { hangStarted.await() }
                pollJob.cancelAndJoin()
                withTimeout(AUDIT_TIMEOUT_MS) { cancelledFlag.await() }
            }
            assertTrue(cancelledFlag.isCompleted)
        }

    private suspend fun configureAuditServer(cursor: String) {
        env.settings.update {
            it.copy(
                serverUrl = "http://127.0.0.1:8080",
                bearerToken = "tok-audit",
                peerId = "android-audit",
                deviceName = "Pixel",
                lastPeerSyncCursor = cursor,
            )
        }
    }

    private fun buildAuditSyncManager(
        backgroundScope: CoroutineScope?,
        mutationDebounceMs: Long,
        tierProvider: () -> NetworkTier = { NetworkTier.WIFI },
        transport: suspend (HttpRequest) -> HttpResponse,
    ): SyncManager {
        val fetcher = PublicWebFetcher(transport)
        val serverApi = tailnetServerApi(transport)
        val netTier = tailnetNetworkTierProvider(tierProvider)
        val offlineCache =
            OfflineCacheManager(
                dao = env.database.dao(),
                serverApi = serverApi,
                settings = env.settings,
                writeLock = env.database.writeLock,
                publicWebFetcher = fetcher,
                cacheDir = tempDir,
                networkTierProvider = netTier,
            )
        val catalog = CatalogStore(dao = env.database.dao(), writeLock = env.database.writeLock)
        return SyncManager(
            database = env.database,
            serverApi = serverApi,
            settings = env.settings,
            networkTierProvider = netTier,
            publicWebFetcher = fetcher,
            boardAdapterRegistry = BoardAdapterRegistry.default(fetcher),
            offlineCacheManager = offlineCache,
            catalogSync = catalog,
            backgroundScope = backgroundScope,
            mutationDebounceMs = mutationDebounceMs,
        )
    }

    private suspend fun seedEntryDependentHeavySlices(dao: RocheDao, entryCount: Int) {
        val listIds = (1..100).map { "heavy-list-$it" }
        dao.upsertEntries(
            listIds.map { listId ->
                EntryEntity(
                    id = listId,
                    kind = "collection",
                    title = "List $listId",
                    createdAt = AUDIT_TS,
                    updatedAt = AUDIT_TS,
                    hlc = AUDIT_HLC,
                    isLocalDirty = false,
                )
            }
        )
        dao.upsertCollectionSpecs(listIds.map { CollectionSpecEntity(it, role = "list") })
        val articleIds = (1..entryCount).map { "heavy-art-$it" }
        dao.upsertEntries(articleIds.map { auditArticleEntry(it, isLocalDirty = true) })
        val memberships = ArrayList<CollectionEntryEntity>(entryCount * listIds.size)
        for (artId in articleIds) {
            for (listId in listIds) {
                memberships.add(
                    CollectionEntryEntity(
                        collectionId = listId,
                        entryId = artId,
                        addedAt = AUDIT_TS,
                        hlc = AUDIT_HLC,
                        isLocalDirty = true,
                    )
                )
            }
        }
        dao.upsertCollectionEntries(memberships)
        dao.insertConsumptionLogsIgnore(
            (1..500).map { idx ->
                ConsumptionLogEntity(
                    id = "heavy-log-$idx",
                    entryId = articleIds[idx % entryCount],
                    ts = AUDIT_TS,
                    status = "consumed",
                    notes = "note-".repeat(20),
                    createdAt = AUDIT_TS,
                    hlc = AUDIT_HLC,
                    isLocalDirty = true,
                )
            }
        )
        dao.insertComparisonsIgnore(
            (1..500).map { idx ->
                val a = articleIds[idx % entryCount]
                val b = articleIds[(idx + 1) % entryCount]
                ComparisonEntity(
                    id = "heavy-cmp-$idx",
                    ts = AUDIT_TS,
                    scopeCollectionId = listIds[0],
                    orderingJson = """[["$a"],["$b"]]""",
                    createdAt = AUDIT_TS,
                    hlc = AUDIT_HLC,
                    isLocalDirty = true,
                )
            }
        )
        val lanBoardId = "lan-unsynced-board"
        dao.upsertBoard(auditBoardEntity(lanBoardId).copy(sourceUrl = "http://192.168.1.10/board"))
        dao.upsertBoardItemStates(
            (1..500).map { idx ->
                auditBoardState(lanBoardId, "lan-item-$idx", AUDIT_TS).copy(isLocalDirty = true)
            }
        )
    }

    private suspend fun seedAuditAutoDownloadPodcast(dao: RocheDao) {
        val freshNow = nowUtcIso()
        dao.upsertFeed(
            FeedRow(
                id = "audit-pod-feed",
                title = "Audit Pod",
                url = "https://pod.example.com/audit.xml",
                feedType = "podcast",
                pollInterval = 1_440,
                isActive = true,
                autoDownloadEpisodes = true,
                lastPolled = freshNow,
            ),
            markDirty = false,
        )
        dao.upsertFeedSource(
            FeedSourceEntity(
                collectionId = "audit-pod-feed",
                feedUrl = "https://pod.example.com/audit.xml",
                sourceType = "podcast",
                feedTitle = "Audit Pod",
                pollInterval = 1_440,
                isActive = true,
                autoDownloadEpisodes = true,
                lastPolledAt = freshNow,
                hlc = AUDIT_HLC,
                isLocalDirty = false,
            )
        )
        dao.upsertEntry(
            EntryEntity(
                id = "audit-ep-1",
                kind = "podcast_episode",
                title = "Audit Ep 1",
                url = "https://pod.example.com/ep1",
                publishedAt = freshNow,
                createdAt = freshNow,
                updatedAt = freshNow,
                hlc = AUDIT_HLC,
                isLocalDirty = false,
            )
        )
        dao.upsertEntryContent(
            EntryContentEntity(
                entryId = "audit-ep-1",
                contentType = "audio",
                audioUrl = "https://cdn.example.com/audit-ep1.mp3",
            )
        )
        dao.upsertEntryState(
            EntryStateEntity(
                entryId = "audit-ep-1",
                inboxState = "unread",
                updatedAt = freshNow,
                hlc = AUDIT_HLC,
                isLocalDirty = false,
            )
        )
        dao.upsertCollectionEntry(
            CollectionEntryEntity(
                collectionId = "audit-pod-feed",
                entryId = "audit-ep-1",
                addedAt = freshNow,
                hlc = AUDIT_HLC,
                isLocalDirty = false,
            )
        )
    }

    private suspend fun seedExtraUncachedEpisode(dao: RocheDao, id: String, audioUrl: String) {
        val freshNow = nowUtcIso()
        dao.upsertEntry(
            EntryEntity(
                id = id,
                kind = "podcast_episode",
                title = "Audit Ep $id",
                url = "https://pod.example.com/$id",
                publishedAt = freshNow,
                createdAt = freshNow,
                updatedAt = freshNow,
                hlc = AUDIT_HLC,
                isLocalDirty = false,
            )
        )
        dao.upsertEntryContent(
            EntryContentEntity(entryId = id, contentType = "audio", audioUrl = audioUrl)
        )
        dao.upsertEntryState(
            EntryStateEntity(
                entryId = id,
                inboxState = "unread",
                updatedAt = freshNow,
                hlc = AUDIT_HLC,
                isLocalDirty = false,
            )
        )
        dao.upsertCollectionEntry(
            CollectionEntryEntity(
                collectionId = "audit-pod-feed",
                entryId = id,
                addedAt = freshNow,
                hlc = AUDIT_HLC,
                isLocalDirty = false,
            )
        )
    }

    private suspend fun awaitCondition(predicate: () -> Boolean) {
        withContext(Dispatchers.Default) {
            withTimeout(AUDIT_TIMEOUT_MS) {
                while (!predicate()) {
                    delay(10L)
                }
            }
        }
    }
}

private const val AUDIT_TS = "2026-11-25T10:00:00Z"
private const val AUDIT_TIMEOUT_MS = 5_000L
private val AUDIT_HLC = HlcTimestamp.create(1_795_200_000_000L, 1, "android-audit").encode()

private fun auditArticleEntry(id: String, isLocalDirty: Boolean): EntryEntity =
    EntryEntity(
        id = id,
        kind = "article",
        title = "Article $id",
        url = "https://example.com/$id",
        createdAt = AUDIT_TS,
        updatedAt = AUDIT_TS,
        hlc = AUDIT_HLC,
        isLocalDirty = isLocalDirty,
    )

private fun auditBoardEntity(id: String): BoardEntity =
    BoardEntity(
        id = id,
        adapterType = BoardAdapterType.HACKER_NEWS.wireValue,
        sourceKey = "top",
        sourceUrl = "https://news.ycombinator.com/",
        title = "Board $id",
        createdAt = AUDIT_TS,
        updatedAt = AUDIT_TS,
        hlc = AUDIT_HLC,
    )

private fun auditBoardState(boardId: String, externalId: String, ts: String): BoardItemStateEntity =
    BoardItemStateEntity(
        boardId = boardId,
        externalId = externalId,
        lastSeenInSnapshotAt = ts,
        updatedAt = ts,
        hlc = AUDIT_HLC,
        isLocalDirty = false,
    )

private fun okAuditSyncJson(syncSeq: Long): String =
    """{"server_peer_id":"server","sync_seq":$syncSeq,"server_hlc":"001797300000010-0000-server","sync_timestamp":"$AUDIT_TS","has_more":false,"active_peers":[]}"""

private fun incomingPodcastSyncJson(syncSeq: Long): String =
    """{"server_peer_id":"server","sync_seq":$syncSeq,"server_hlc":"001797300000010-0000-server","sync_timestamp":"$AUDIT_TS","has_more":false,"active_peers":[],"entries":[{"id":"ep-incoming-cell","kind":"podcast_episode","title":"Cell Ep","url":"https://pod.example.com/cell","hlc":"001797300000010-0000-server","content":{"content_type":"audio","audio_url":"https://cdn.example.com/cell.mp3"},"state":{"inbox_state":"unread","hlc":"001797300000010-0000-server"}}]}"""

private fun minimalAuditRss(url: String): String =
    """<?xml version="1.0" encoding="UTF-8"?><rss version="2.0"><channel><title>Feed</title><link>$url</link><item><title>Post</title><link>$url/post1</link><guid>$url/post1</guid></item></channel></rss>"""

private fun auditBoardBatch(sourceKey: String): BoardPollBatch =
    BoardPollBatch(
        items =
            listOf(
                BoardPollCandidate(
                    externalId = "$sourceKey-item-1",
                    rank = 1,
                    title = "Board Item $sourceKey",
                    url = "https://boards.example.com/$sourceKey/1",
                    discussionUrl = null,
                    author = "alice",
                    domain = "boards.example.com",
                    publishedAt = AUDIT_TS,
                    score = 10,
                    commentCount = 2,
                    summary = null,
                    selfTextHtml = null,
                )
            ),
        fetchedAtIso = AUDIT_TS,
    )

private class FakeDelayedBoardAdapter(
    private val onFetch: suspend (sourceKey: String) -> Result<BoardPollBatch>
) : BoardAdapter {
    override val adapterType: BoardAdapterType = BoardAdapterType.HACKER_NEWS

    override fun orderMode(sourceKey: String, sourceConfigJson: String): BoardOrderMode =
        BoardOrderMode.RANKED

    override fun defaultTitle(sourceKey: String, sourceConfigJson: String): String = "HN"

    override suspend fun fetchSnapshot(
        sourceKey: String,
        sourceConfigJson: String,
        limit: Int,
    ): Result<BoardPollBatch> = onFetch(sourceKey)

    override suspend fun fetchPage(
        sourceKey: String,
        sourceConfigJson: String,
        offset: Int,
        limit: Int,
    ): Result<BoardPollBatch> = onFetch(sourceKey)

    override suspend fun fetchSingleItem(
        sourceKey: String,
        sourceConfigJson: String,
        externalId: String,
    ): Result<BoardPollCandidate?> = Result.success(null)
}
