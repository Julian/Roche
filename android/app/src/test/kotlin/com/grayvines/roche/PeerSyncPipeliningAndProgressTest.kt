package com.grayvines.roche

import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.data.StampThrottleEvent
import com.grayvines.roche.data.SyncFallbackOutcome
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.mockRepository
import com.grayvines.roche.data.remote.HttpRequest
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpStatusException
import com.grayvines.roche.data.remote.PeerSyncRequestDto
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SYNC_CALL_TIMEOUT_MS
import com.grayvines.roche.data.remote.SYNC_READ_TIMEOUT_MS
import com.grayvines.roche.data.remote.SYNC_WRITE_TIMEOUT_MS
import com.grayvines.roche.data.remote.ServerOkHttpTransport
import com.grayvines.roche.data.remote.SyncBoardDto
import com.grayvines.roche.data.remote.SyncConsumptionLogDto
import com.grayvines.roche.data.remote.SyncEntityCountsDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncFeedSourceDto
import com.grayvines.roche.data.remote.SyncTombstoneDto
import com.grayvines.roche.data.remote.buildOkHttpRequest
import com.grayvines.roche.data.remote.buildRedirectedRequest
import com.grayvines.roche.data.sync.IncompleteSyncException
import com.grayvines.roche.data.sync.PeerSyncCoordinator
import com.grayvines.roche.data.sync.SyncEntityKind
import com.grayvines.roche.data.sync.SyncEntityStatus
import com.grayvines.roche.data.sync.SyncPhase
import com.grayvines.roche.data.sync.SyncProgressState
import com.grayvines.roche.data.sync.SyncProgressTracker
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import com.grayvines.roche.data.tailnetServerApi
import com.grayvines.roche.data.throttleDuringMultiPagePullEvents
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import okio.Buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PeerSyncPipeliningAndProgressTest {
    @TempDir lateinit var tempDir: File

    private lateinit var env: TestRocheEnv

    @BeforeEach
    fun setUp() {
        env = TestRocheEnv(tempDir, "peer_sync_pipelining_test.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        env.close()
    }

    @Test
    fun `SyncProgressTracker tracks upload multi-page remaining counts reconcile and idle`() {
        val states = ArrayList<SyncProgressState>()
        val tracker = SyncProgressTracker(onUpdate = { state -> states.add(state) })

        tracker.startConnecting()
        val connecting = states.last()
        assertTrue(connecting.isActive)
        assertEquals(SyncPhase.CONNECTING, connecting.phase)
        assertEquals("Connecting to server…", connecting.headline)
        assertNull(connecting.overallFraction)

        val uploadBatch1 =
            PeerSyncRequestDto(
                peerId = "android-1",
                entries =
                    listOf(
                        sampleFeedEntry("f-1"),
                        sampleItemEntry("i-1"),
                        sampleItemEntry("i-2"),
                    ),
                consumptionLog =
                    listOf(
                        SyncConsumptionLogDto(
                            id = "log-1",
                            entryId = "i-1",
                            ts = TEST_TS,
                            status = "consumed",
                        )
                    ),
            )
        tracker.startUpload(uploadBatch1, extraOverflowEntries = 1)
        val uploading1 = states.last()
        assertEquals(SyncPhase.UPLOADING, uploading1.phase)
        assertEquals(
            listOf(SyncEntityKind.FEEDS, SyncEntityKind.ITEMS, SyncEntityKind.DIARY),
            uploading1.entities.map { it.kind },
        )
        assertEquals(3, uploading1.entities.first { it.kind == SyncEntityKind.ITEMS }.total)
        assertEquals(0, uploading1.entities.first { it.kind == SyncEntityKind.ITEMS }.completed)

        tracker.markUploadAccepted(uploadBatch1)
        val uploadBatch2 =
            PeerSyncRequestDto(peerId = "android-1", entries = listOf(sampleItemEntry("i-3")))
        tracker.startUpload(uploadBatch2)
        val uploading2 = states.last()
        assertEquals(
            SyncEntityStatus.COMPLETED,
            uploading2.entities.first { it.kind == SyncEntityKind.FEEDS }.status,
        )
        assertEquals(
            SyncEntityStatus.ACTIVE,
            uploading2.entities.first { it.kind == SyncEntityKind.ITEMS }.status,
        )
        assertEquals(2, uploading2.entities.first { it.kind == SyncEntityKind.ITEMS }.completed)
        assertEquals(3, uploading2.entities.first { it.kind == SyncEntityKind.ITEMS }.total)
        assertEquals(0.8f, uploading2.overallFraction ?: -1f, 0.001f)

        tracker.startPull(0L)
        val page1 =
            PeerSyncResponseDto(
                serverPeerId = "server",
                syncSeq = 10L,
                serverHeadSeq = 30L,
                hasMore = true,
                entries =
                    listOf(
                        sampleFeedEntry("f-a"),
                        sampleFeedEntry("f-b"),
                        sampleItemEntry("i-a"),
                        sampleItemEntry("i-b"),
                        sampleItemEntry("i-c"),
                    ),
                remainingCounts = SyncEntityCountsDto(feeds = 0L, items = 7L, boards = 2L),
            )
        tracker.onPullPageReceived(1, page1)
        val recv1 = states.last()
        assertEquals(SyncPhase.PULLING, recv1.phase)
        assertEquals(1, recv1.currentPage)
        assertEquals(10L, recv1.currentSeq)
        assertEquals(30L, recv1.targetSeq)
        assertEquals("Page 1 · Feeds", recv1.detail)
        assertEquals(
            listOf(SyncEntityKind.FEEDS, SyncEntityKind.ITEMS, SyncEntityKind.BOARDS),
            recv1.entities.map { it.kind },
        )
        assertEquals(SyncEntityStatus.ACTIVE, recv1.activeEntity?.status)
        assertEquals(SyncEntityKind.FEEDS, recv1.activeEntity?.kind)

        tracker.onReconcileStage(SyncEntityKind.FEEDS)
        assertEquals(SyncEntityKind.FEEDS, states.last().activeEntity?.kind)
        assertEquals(
            SyncEntityStatus.PENDING,
            states.last().entities.first { it.kind == SyncEntityKind.ITEMS }.status,
        )

        tracker.onReconcileStage(SyncEntityKind.ITEMS)
        val stageItems = states.last()
        assertEquals(SyncEntityKind.ITEMS, stageItems.activeEntity?.kind)
        assertEquals(
            SyncEntityStatus.COMPLETED,
            stageItems.entities.first { it.kind == SyncEntityKind.FEEDS }.status,
        )

        tracker.onPullPageApplied(page1)
        val applied1 = states.last()
        val feedsAfterPage1 = applied1.entities.first { it.kind == SyncEntityKind.FEEDS }
        val itemsAfterPage1 = applied1.entities.first { it.kind == SyncEntityKind.ITEMS }
        val boardsAfterPage1 = applied1.entities.first { it.kind == SyncEntityKind.BOARDS }
        assertEquals(SyncEntityStatus.COMPLETED, feedsAfterPage1.status)
        assertEquals(2, feedsAfterPage1.completed)
        assertEquals(2, feedsAfterPage1.total)
        assertEquals(SyncEntityStatus.ACTIVE, itemsAfterPage1.status)
        assertEquals(3, itemsAfterPage1.completed)
        assertEquals(10, itemsAfterPage1.total)
        assertEquals(SyncEntityStatus.PENDING, boardsAfterPage1.status)
        assertEquals(0, boardsAfterPage1.completed)
        assertEquals(2, boardsAfterPage1.total)
        assertEquals(5f / 14f, applied1.overallFraction ?: -1f, 0.001f)

        val page2 =
            PeerSyncResponseDto(
                serverPeerId = "server",
                syncSeq = 30L,
                serverHeadSeq = 30L,
                hasMore = false,
                entries = (1..7).map { idx -> sampleItemEntry("i-rem-$idx") },
                boards = listOf(sampleBoardDto("b-1"), sampleBoardDto("b-2")),
            )
        tracker.onPullPageReceived(2, page2)
        tracker.onPullPageApplied(page2)
        val applied2 = states.last()
        assertEquals(1f, applied2.overallFraction ?: -1f, 0.001f)
        assertTrue(applied2.entities.all { it.status == SyncEntityStatus.COMPLETED })

        tracker.startMembershipReconcile()
        val reconciling = states.last()
        assertEquals(SyncPhase.RECONCILING, reconciling.phase)
        assertEquals("Verifying list links…", reconciling.headline)

        // Resetting upload state for a post-poll push starts fresh at 0 / N
        tracker.resetUploadForNewCycle()
        val postPollUpload =
            PeerSyncRequestDto(
                peerId = "android-1",
                entries = listOf(sampleItemEntry("post-1"), sampleItemEntry("post-2")),
            )
        tracker.startUpload(postPollUpload)
        val postPollState = states.last()
        val postPollItems = postPollState.entities.first { it.kind == SyncEntityKind.ITEMS }
        assertEquals(0, postPollItems.completed)
        assertEquals(2, postPollItems.total)

        tracker.finish()
        assertEquals(SyncProgressState.Idle, states.last())
    }

    @Test
    fun `SyncProgressTracker handles older servers dynamic local polling and 64-bit totals cleanly`() {
        val states = ArrayList<SyncProgressState>()
        val tracker = SyncProgressTracker(onUpdate = { state -> states.add(state) })

        // Older server with serverHeadSeq only (no remainingCounts) -> seq ratio fallback
        tracker.startPull(0L)
        val seqFallbackPage =
            PeerSyncResponseDto(
                serverPeerId = "server",
                syncSeq = 50L,
                serverHeadSeq = 200L,
                hasMore = true,
                entries = listOf(sampleItemEntry("old-1")),
            )
        tracker.onPullPageReceived(1, seqFallbackPage)
        tracker.onPullPageApplied(seqFallbackPage)
        val seqState = states.last()
        assertEquals(0.25f, seqState.overallFraction ?: -1f, 0.001f)
        assertNull(seqState.entities.first { it.kind == SyncEntityKind.ITEMS }.total)

        // Older server with neither remainingCounts nor serverHeadSeq -> indeterminate
        tracker.startPull(0L)
        val legacyPage =
            PeerSyncResponseDto(
                serverPeerId = "server",
                syncSeq = 50L,
                hasMore = true,
                entries = listOf(sampleItemEntry("legacy-1")),
            )
        tracker.onPullPageReceived(1, legacyPage)
        tracker.onPullPageApplied(legacyPage)
        assertNull(states.last().overallFraction)

        // 64-bit summation avoids Int overflow when multiple entity buckets exceed Int.MAX_VALUE
        tracker.startPull(0L)
        val hugePage =
            PeerSyncResponseDto(
                serverPeerId = "server",
                syncSeq = 10L,
                hasMore = true,
                entries = listOf(sampleItemEntry("huge-1")),
                remainingCounts =
                    SyncEntityCountsDto(
                        feeds = 1_500_000_000L,
                        items = 1_500_000_000L,
                    ),
            )
        tracker.onPullPageReceived(1, hugePage)
        tracker.onPullPageApplied(hugePage)
        val hugeFraction = checkNotNull(states.last().overallFraction)
        assertTrue(hugeFraction in 0f..1f)

        // Local polling progress with dynamic HRW candidate updates
        tracker.setLocalPollTotal(SyncEntityKind.FEEDS, 2)
        assertEquals(SyncPhase.POLLING_LOCAL, states.last().phase)
        assertEquals(0f, states.last().overallFraction ?: -1f, 0.001f)
        tracker.onLocalSourcePolled(SyncEntityKind.FEEDS)
        tracker.onLocalSourcePolled(SyncEntityKind.FEEDS)
        // HRW weight shift discovers one more feed in round 2
        tracker.setLocalPollTotal(SyncEntityKind.FEEDS, 3)
        assertEquals(2f / 3f, states.last().overallFraction ?: -1f, 0.001f)
        tracker.onLocalSourcePolled(SyncEntityKind.FEEDS)
        tracker.setLocalPollTotal(SyncEntityKind.BOARDS, 1)
        val feedsDone = states.last()
        assertEquals(
            SyncEntityStatus.COMPLETED,
            feedsDone.entities.first { it.kind == SyncEntityKind.FEEDS }.status,
        )
        assertEquals(
            SyncEntityStatus.ACTIVE,
            feedsDone.entities.first { it.kind == SyncEntityKind.BOARDS }.status,
        )
        assertEquals(0.75f, feedsDone.overallFraction ?: -1f, 0.001f)
        tracker.onLocalSourcePolled(SyncEntityKind.BOARDS)
        assertEquals(1f, states.last().overallFraction ?: -1f, 0.001f)

        tracker.finish()
        assertEquals(SyncProgressState.Idle, states.last())
    }

    @Test
    fun `real reconcilePeerSyncResponse with tombstones and entries never marks FEEDS or ITEMS completed early`() =
        runTest {
            val hlc = HlcTimestamp.create(1_795_100_000_100L, 0, "server").encode()
            val page =
                PeerSyncResponseDto(
                    serverPeerId = "server",
                    syncSeq = 15L,
                    serverHeadSeq = 30L,
                    serverHlc = hlc,
                    syncTimestamp = TEST_TS,
                    hasMore = true,
                    entries =
                        listOf(
                            sampleFeedEntry("f-order-1").copy(hlc = hlc),
                            sampleItemEntry("i-order-1").copy(hlc = hlc),
                        ),
                    tombstones =
                        listOf(
                            SyncTombstoneDto(
                                entityType = "entry",
                                naturalKey = "deleted-entry-1",
                                deletedAt = TEST_TS,
                                hlc = hlc,
                            )
                        ),
                    remainingCounts = SyncEntityCountsDto(feeds = 0L, items = 2L, tombstones = 0L),
                )
            val states = ArrayList<SyncProgressState>()
            val observedStages = ArrayList<SyncEntityKind>()
            val tracker = SyncProgressTracker(onUpdate = { state -> states.add(state) })

            tracker.startPull(0L)
            tracker.onPullPageReceived(1, page)
            val received = states.last()
            assertEquals(SyncEntityKind.DELETIONS, received.activeEntity?.kind)
            assertEquals(
                SyncEntityStatus.PENDING,
                received.entities.first { it.kind == SyncEntityKind.FEEDS }.status,
            )
            assertEquals(
                SyncEntityStatus.PENDING,
                received.entities.first { it.kind == SyncEntityKind.ITEMS }.status,
            )

            reconcilePeerSyncResponse(
                dao = env.database.dao(),
                response = page,
                writeLock = env.database.writeLock,
                localPeerId = "android-pipeline-peer",
                onEntityStage = { kind ->
                    observedStages.add(kind)
                    tracker.onReconcileStage(kind)
                },
            )
            assertEquals(
                listOf(SyncEntityKind.DELETIONS, SyncEntityKind.FEEDS, SyncEntityKind.ITEMS),
                observedStages,
            )

            val deletionsActive = states.first { it.activeEntity?.kind == SyncEntityKind.DELETIONS }
            assertEquals(
                SyncEntityStatus.PENDING,
                deletionsActive.entities.first { it.kind == SyncEntityKind.FEEDS }.status,
            )
            assertEquals(
                SyncEntityStatus.PENDING,
                deletionsActive.entities.first { it.kind == SyncEntityKind.ITEMS }.status,
            )

            val feedsActive = states.first { it.activeEntity?.kind == SyncEntityKind.FEEDS }
            assertEquals(
                SyncEntityStatus.COMPLETED,
                feedsActive.entities.first { it.kind == SyncEntityKind.DELETIONS }.status,
            )
            assertEquals(
                SyncEntityStatus.PENDING,
                feedsActive.entities.first { it.kind == SyncEntityKind.ITEMS }.status,
            )

            val itemsActive = states.first { it.activeEntity?.kind == SyncEntityKind.ITEMS }
            assertEquals(
                SyncEntityStatus.COMPLETED,
                itemsActive.entities.first { it.kind == SyncEntityKind.DELETIONS }.status,
            )
            assertEquals(
                SyncEntityStatus.COMPLETED,
                itemsActive.entities.first { it.kind == SyncEntityKind.FEEDS }.status,
            )

            tracker.onPullPageApplied(page)
            val applied = states.last()
            assertEquals(
                SyncEntityStatus.COMPLETED,
                applied.entities.first { it.kind == SyncEntityKind.DELETIONS }.status,
            )
            assertEquals(
                SyncEntityStatus.COMPLETED,
                applied.entities.first { it.kind == SyncEntityKind.FEEDS }.status,
            )
            val itemsApplied = applied.entities.first { it.kind == SyncEntityKind.ITEMS }
            assertEquals(SyncEntityStatus.ACTIVE, itemsApplied.status)
            assertEquals(1, itemsApplied.completed)
            assertEquals(3, itemsApplied.total)
        }

    @Test
    fun `PeerSyncCoordinator pipelines page N+1 fetch while page N reconciles`() = runTest {
        configureTestServer(cursor = "0")
        val seenSinceSeqs = CopyOnWriteArrayList<Long>()
        val page2ReadyToLock = CompletableDeferred<Unit>()
        val writeLockAcquired = CompletableDeferred<Unit>()
        val page3Requested = CompletableDeferred<Unit>()

        val lockHolderJob =
            launch(Dispatchers.Default) {
                page2ReadyToLock.await()
                env.database.writeLock.withLock {
                    writeLockAcquired.complete(Unit)
                    // Hold writeLock until page 3's prefetched network fetch actually begins!
                    withTimeout(ASYNC_TIMEOUT_MS) { page3Requested.await() }
                }
            }

        val coordinator =
            PeerSyncCoordinator(
                dao = env.database.dao(),
                writeLock = env.database.writeLock,
                serverApi =
                    tailnetServerApi { req ->
                        val sinceSeq = extractSinceSeq(req.body)
                        seenSinceSeqs.add(sinceSeq)
                        val nextSeq = sinceSeq + 1L
                        if (sinceSeq == 1L) {
                            page2ReadyToLock.complete(Unit)
                            withTimeout(ASYNC_TIMEOUT_MS) { writeLockAcquired.await() }
                        } else if (sinceSeq == 2L) {
                            page3Requested.complete(Unit)
                        }
                        val hasMore = nextSeq < 4L
                        HttpResponse(
                            statusCode = 200,
                            body = buildPageResponseJson(nextSeq, hasMore, serverHeadSeq = 4L),
                        )
                    },
                catalogStore = env.repository.catalog,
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
        lockHolderJob.join()

        assertTrue(page3Requested.isCompleted)
        assertEquals(listOf(0L, 1L, 2L, 3L), seenSinceSeqs.toList())
        assertEquals("4", env.settings.settings.first().lastPeerSyncCursor)
        assertEquals(4, env.database.dao().countConsumedEntriesForKind("song"))
    }

    @Test
    fun `mid-pagination reset_required does not prefetch extra page and cancel cleans up`() =
        runTest {
            configureTestServer(cursor = "10")
            val seenSinceSeqs = ArrayList<Long>()
            var callCount = 0
            val coordinator =
                PeerSyncCoordinator(
                    dao = env.database.dao(),
                    writeLock = env.database.writeLock,
                    serverApi =
                        tailnetServerApi { req ->
                            callCount += 1
                            seenSinceSeqs.add(extractSinceSeq(req.body))
                            val body =
                                when (callCount) {
                                    1 -> buildPageResponseJson(11L, hasMore = true)
                                    2 ->
                                        """{"server_peer_id":"server","sync_seq":0,"server_hlc":"001795100000012-0000-server","sync_timestamp":"$TEST_TS","has_more":true,"reset_required":true,"active_peers":[]}"""
                                    else -> buildPageResponseJson(5L, hasMore = false)
                                }
                            HttpResponse(statusCode = 200, body = body)
                        },
                    catalogStore = env.repository.catalog,
                    onSyncCursorUpdated = { cursor ->
                        env.settings.update { it.copy(lastPeerSyncCursor = cursor) }
                    },
                )

            coordinator.syncAndCooperativePoll(
                currentSettings = env.settings.settings.first(),
                includeCooperativePoll = false,
            )
            assertEquals(listOf(10L, 11L, 0L), seenSinceSeqs)
            assertEquals("5", env.settings.settings.first().lastPeerSyncCursor)

            // Now verify cancelling mid-pull keeps page 1 progress and resets SyncProgressState
            configureTestServer(cursor = "0")
            val page2Started = CompletableDeferred<Unit>()
            val neverFinish = CompletableDeferred<Unit>()
            var cancelCalls = 0
            val repo =
                mockRepository(
                    database = env.database,
                    settings = env.settings,
                    transport = {
                        cancelCalls += 1
                        if (cancelCalls == 1) {
                            HttpResponse(
                                statusCode = 200,
                                body =
                                    buildPageResponseJson(1L, hasMore = true, serverHeadSeq = 5L),
                            )
                        } else {
                            page2Started.complete(Unit)
                            neverFinish.await()
                            HttpResponse(statusCode = 200, body = buildPageResponseJson(2L, false))
                        }
                    },
                )

            val syncJob = launch(Dispatchers.Default) { repo.sync.syncWithServer() }
            withContext(Dispatchers.Default) {
                withTimeout(ASYNC_TIMEOUT_MS) { page2Started.await() }
            }
            assertTrue(repo.sync.cancelActiveSync())
            withContext(Dispatchers.Default) { withTimeout(ASYNC_TIMEOUT_MS) { syncJob.join() } }
            assertFalse(repo.sync.isSyncActive.value)
            assertEquals(SyncProgressState.Idle, repo.sync.syncProgress.value)
            assertEquals("1", env.settings.settings.first().lastPeerSyncCursor)
            assertNotNull(env.database.dao().getEntryById("song-page-1"))
        }

    @Test
    fun `pipelined page N+1 timeout while page N is blocked on writeLock commits page N before error`() =
        runTest {
            configureTestServer(cursor = "0")
            val page2ReadyToLock = CompletableDeferred<Unit>()
            val writeLockAcquired = CompletableDeferred<Unit>()
            val page3ThrewTimeout = CompletableDeferred<Unit>()

            val lockHolderJob =
                launch(Dispatchers.Default) {
                    page2ReadyToLock.await()
                    env.database.writeLock.withLock {
                        writeLockAcquired.complete(Unit)
                        withTimeout(ASYNC_TIMEOUT_MS) { page3ThrewTimeout.await() }
                    }
                }

            val coordinator =
                PeerSyncCoordinator(
                    dao = env.database.dao(),
                    writeLock = env.database.writeLock,
                    serverApi =
                        tailnetServerApi { req ->
                            val sinceSeq = extractSinceSeq(req.body)
                            when (sinceSeq) {
                                0L -> {
                                    HttpResponse(
                                        statusCode = 200,
                                        body =
                                            buildPageResponseJson(
                                                1L,
                                                hasMore = true,
                                                serverHeadSeq = 4L,
                                            ),
                                    )
                                }
                                1L -> {
                                    page2ReadyToLock.complete(Unit)
                                    withTimeout(ASYNC_TIMEOUT_MS) { writeLockAcquired.await() }
                                    HttpResponse(
                                        statusCode = 200,
                                        body =
                                            buildPageResponseJson(
                                                2L,
                                                hasMore = true,
                                                serverHeadSeq = 4L,
                                            ),
                                    )
                                }
                                else -> {
                                    page3ThrewTimeout.complete(Unit)
                                    throw SocketTimeoutException("Read timed out on page 3")
                                }
                            }
                        },
                    catalogStore = env.repository.catalog,
                    onSyncCursorUpdated = { cursor ->
                        env.settings.update { it.copy(lastPeerSyncCursor = cursor) }
                    },
                )

            val thrown =
                withContext(Dispatchers.Default) {
                    withTimeout(ASYNC_TIMEOUT_MS) {
                        runCatching {
                            coordinator.syncAndCooperativePoll(
                                currentSettings = env.settings.settings.first(),
                                includeCooperativePoll = false,
                            )
                        }
                            .exceptionOrNull()
                    }
                }
            lockHolderJob.join()

            assertTrue(
                thrown is IncompleteSyncException,
                "Expected IncompleteSyncException, got $thrown",
            )
            assertTrue(
                thrown?.message.orEmpty().startsWith("Sync timed out after page 2:"),
                "Unexpected message: ${thrown?.message}",
            )
            assertTrue(
                generateSequence(thrown) { it.cause }.any { it is SocketTimeoutException },
                "Expected SocketTimeoutException in cause chain, got $thrown (cause=${thrown?.cause})",
            )
            assertEquals("2", env.settings.settings.first().lastPeerSyncCursor)
            assertNotNull(env.database.dao().getEntryById("song-page-2"))
        }

    @Test
    fun `continuation IOException distinguishes timeout vs interrupted and rethrows 401 auth errors`() =
        runTest {
            configureTestServer(cursor = "0")
            var ioCalls = 0
            val interruptedCoordinator =
                PeerSyncCoordinator(
                    dao = env.database.dao(),
                    writeLock = env.database.writeLock,
                    serverApi =
                        tailnetServerApi {
                            ioCalls += 1
                            if (ioCalls == 1) {
                                HttpResponse(
                                    statusCode = 200,
                                    body = buildPageResponseJson(1L, hasMore = true),
                                )
                            } else {
                                throw IOException("Connection reset by peer")
                            }
                        },
                    catalogStore = env.repository.catalog,
                    onSyncCursorUpdated = { cursor ->
                        env.settings.update { it.copy(lastPeerSyncCursor = cursor) }
                    },
                )
            val interruptedErr = runCatching {
                interruptedCoordinator.syncAndCooperativePoll(
                    currentSettings = env.settings.settings.first(),
                    includeCooperativePoll = false,
                )
            }
                .exceptionOrNull()
            assertTrue(interruptedErr is IncompleteSyncException)
            assertTrue(
                interruptedErr?.message.orEmpty().startsWith("Sync interrupted after page 1:"),
                "Unexpected message: ${interruptedErr?.message}",
            )

            configureTestServer(cursor = "0")
            var authCalls = 0
            val authCoordinator =
                PeerSyncCoordinator(
                    dao = env.database.dao(),
                    writeLock = env.database.writeLock,
                    serverApi =
                        tailnetServerApi {
                            authCalls += 1
                            if (authCalls == 1) {
                                HttpResponse(
                                    statusCode = 200,
                                    body = buildPageResponseJson(1L, hasMore = true),
                                )
                            } else {
                                throw HttpStatusException(401, "Unauthorized")
                            }
                        },
                    catalogStore = env.repository.catalog,
                    onSyncCursorUpdated = { cursor ->
                        env.settings.update { it.copy(lastPeerSyncCursor = cursor) }
                    },
                )
            val authErr = runCatching {
                authCoordinator.syncAndCooperativePoll(
                    currentSettings = env.settings.settings.first(),
                    includeCooperativePoll = false,
                )
            }
                .exceptionOrNull()
            assertTrue(authErr is HttpStatusException, "Expected HttpStatusException, got $authErr")
            assertEquals(401, (authErr as? HttpStatusException)?.statusCode)
        }

    @Test
    fun `cancelActiveSync stops background mutation sync without cancelling scope or relaunching`() =
        runTest {
            configureTestServer(cursor = "0")
            val bgScope = CoroutineScope(Job() + Dispatchers.Default)
            val page2Started = CompletableDeferred<Unit>()
            val neverFinish = CompletableDeferred<Unit>()
            val syncCalls = AtomicInteger(0)
            val repo =
                mockRepository(
                    database = env.database,
                    settings = env.settings,
                    backgroundScope = bgScope,
                    transport = {
                        if (syncCalls.incrementAndGet() == 1) {
                            HttpResponse(
                                statusCode = 200,
                                body =
                                    buildPageResponseJson(1L, hasMore = true, serverHeadSeq = 5L),
                            )
                        } else {
                            page2Started.complete(Unit)
                            neverFinish.await()
                            HttpResponse(statusCode = 200, body = buildPageResponseJson(2L, false))
                        }
                    },
                )
            try {
                repo.sync.notifyLocalMutation()
                withContext(Dispatchers.Default) {
                    withTimeout(ASYNC_TIMEOUT_MS) { page2Started.await() }
                }
                // Queue a second coalesced mutation while the background sync is in flight
                repo.sync.notifyLocalMutation()
                assertTrue(repo.sync.isSyncActive.value)

                assertTrue(repo.sync.cancelActiveSync())
                withContext(Dispatchers.Default) {
                    withTimeout(ASYNC_TIMEOUT_MS) { repo.sync.isSyncActive.first { !it } }
                    delay(100L)
                }
                assertTrue(bgScope.isActive)
                assertEquals(SyncProgressState.Idle, repo.sync.syncProgress.value)
                assertEquals(2, syncCalls.get())
                assertEquals("1", env.settings.settings.first().lastPeerSyncCursor)
            } finally {
                bgScope.cancel()
            }
        }

    @Test
    fun `cancelActiveSync cancels active syncWithServer without dropping progress of queued sync`() =
        runTest {
            configureTestServer(cursor = "0")
            val firstSyncInFlight = CompletableDeferred<Unit>()
            val neverFinishFirst = CompletableDeferred<Unit>()
            val secondSyncInFlight = CompletableDeferred<Unit>()
            val releaseSecondSync = CompletableDeferred<Unit>()
            val syncCalls = AtomicInteger(0)
            val repo =
                mockRepository(
                    database = env.database,
                    settings = env.settings,
                    transport = {
                        if (syncCalls.incrementAndGet() == 1) {
                            firstSyncInFlight.complete(Unit)
                            neverFinishFirst.await()
                            HttpResponse(statusCode = 200, body = buildPageResponseJson(1L, false))
                        } else {
                            secondSyncInFlight.complete(Unit)
                            releaseSecondSync.await()
                            HttpResponse(statusCode = 200, body = buildPageResponseJson(2L, false))
                        }
                    },
                )

            val firstJob = launch(Dispatchers.Default) { repo.sync.syncWithServer() }
            withContext(Dispatchers.Default) {
                withTimeout(ASYNC_TIMEOUT_MS) { firstSyncInFlight.await() }
            }
            // UNDISPATCHED guarantees secondJob calls indicator.enter() before cancelActiveSync()
            val secondJob =
                launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    repo.sync.syncWithServer()
                }

            assertTrue(repo.sync.cancelActiveSync())
            withContext(Dispatchers.Default) {
                withTimeout(ASYNC_TIMEOUT_MS) {
                    firstJob.join()
                    secondSyncInFlight.await()
                }
            }
            assertTrue(repo.sync.isSyncActive.value)
            assertTrue(repo.sync.syncProgress.value.isActive)
            assertEquals(SyncPhase.CONNECTING, repo.sync.syncProgress.value.phase)

            releaseSecondSync.complete(Unit)
            withContext(Dispatchers.Default) {
                withTimeout(ASYNC_TIMEOUT_MS) { secondJob.join() }
            }
            assertFalse(repo.sync.isSyncActive.value)
            assertEquals(SyncProgressState.Idle, repo.sync.syncProgress.value)
            assertEquals("2", env.settings.settings.first().lastPeerSyncCursor)
        }

    @Test
    fun `concurrent cancelActiveSync calls against withSyncIndicator exit never wedge CANCELLING`() =
        runTest {
            val repo =
                mockRepository(
                    database = env.database,
                    settings = env.settings,
                    transport = { HttpResponse(statusCode = 200, body = "{}") },
                )
            assertFalse(repo.sync.cancelActiveSync())

            withContext(Dispatchers.Default) {
                repeat(150) {
                    val worker = launch { repo.sync.withSyncIndicator { yield() } }
                    val canceller = launch { repo.sync.cancelActiveSync() }
                    val secondCanceller = launch { repo.sync.cancelActiveSync() }
                    worker.join()
                    canceller.join()
                    secondCanceller.join()
                    assertFalse(repo.sync.isSyncActive.value)
                    assertEquals(SyncProgressState.Idle, repo.sync.syncProgress.value)
                }
            }
            assertFalse(repo.sync.cancelActiveSync())
        }

    @Test
    fun `mid-sync timeout after page 1 throws IncompleteSyncException preserving peers while page 1 failure falls back`() =
        runTest {
            val feedUrl = "https://timeout-fallback.example.com/rss.xml"
            seedDueFeed(feedUrl)
            configureTestServer(cursor = "0")
            val rssFetches = AtomicInteger(0)
            var syncCalls = 0
            val repo =
                mockRepository(
                    database = env.database,
                    settings = env.settings,
                    transport = { req ->
                        if (req.url == feedUrl) {
                            rssFetches.incrementAndGet()
                            HttpResponse(statusCode = 200, body = SAMPLE_RSS_XML)
                        } else {
                            syncCalls += 1
                            if (syncCalls == 1) {
                                HttpResponse(
                                    statusCode = 200,
                                    body =
                                        """{"server_peer_id":"server","sync_seq":10,"server_hlc":"001795100000010-0000-server","sync_timestamp":"$TEST_TS","has_more":true,"active_peers":[{"peer_id":"server","device_name":"Home","network_tier":"wired","weight":5.0,"last_seen_at":"$TEST_TS"}]}""",
                                )
                            } else {
                                throw SocketTimeoutException("Read timed out on page 2")
                            }
                        }
                    },
                )

            val midSyncResult = repo.sync.syncWithLocalFallback()
            assertTrue(midSyncResult.isFailure)
            val err = midSyncResult.exceptionOrNull()
            assertTrue(err is IncompleteSyncException, "Expected IncompleteSyncException, got $err")
            assertTrue(
                generateSequence(err) { it.cause }.any { it is SocketTimeoutException },
                "Expected SocketTimeoutException in cause chain, got $err (cause=${err?.cause})",
            )
            assertTrue(repo.sync.activePeers.value.any { it.peerId == "server" })
            assertEquals(0, rssFetches.get())
            assertFalse(repo.sync.isServerInBackoff())
            assertEquals("10", env.settings.settings.first().lastPeerSyncCursor)

            // Contrasting case: page-1 initial connection timeout still falls back locally
            val page1TimeoutRepo =
                mockRepository(
                    database = env.database,
                    settings = env.settings,
                    transport = { req ->
                        if (req.url == feedUrl) {
                            rssFetches.incrementAndGet()
                            HttpResponse(statusCode = 200, body = SAMPLE_RSS_XML)
                        } else {
                            throw SocketTimeoutException("Connect timed out on page 1")
                        }
                    },
                )
            val fallbackOutcome = page1TimeoutRepo.sync.syncWithLocalFallback().getOrThrow()
            assertTrue(fallbackOutcome is SyncFallbackOutcome.ServerUnreachablePolledLocally)
            assertEquals(1, rssFetches.get())
            assertTrue(page1TimeoutRepo.sync.activePeers.value.isEmpty())
        }

    @Test
    fun `RocheServerApi gates gzip by capability handles 415 fallback and applies sync timeouts`() =
        runTest {
            val observed = ArrayList<HttpRequest>()
            var failNextGzipWith415 = false
            val api = tailnetServerApi { req ->
                observed.add(req)
                when {
                    req.url.endsWith("/api/v1/sync/collection-memberships") -> {
                        HttpResponse(
                            statusCode = 200,
                            body =
                                """{"sync_seq":1,"digest":"${"0".repeat(64)}","collections":[]}""",
                        )
                    }
                    failNextGzipWith415 && req.compressBodyGzip -> {
                        failNextGzipWith415 = false
                        HttpResponse(statusCode = 415, body = "Unsupported Media Type")
                    }
                    else -> {
                        HttpResponse(
                            statusCode = 200,
                            body =
                                """{"server_peer_id":"server","sync_seq":1,"server_hlc":"001795100000001-0000-server","sync_timestamp":"$TEST_TS","has_more":false,"accepts_gzip_requests":true,"active_peers":[]}""",
                        )
                    }
                }
            }

            val largeRequest =
                PeerSyncRequestDto(
                    peerId = "android-gzip",
                    entries =
                        listOf(
                            SyncEntryRecordDto(
                                id = "big-item",
                                kind = "article",
                                title = "Big Payload",
                                summary = "x".repeat(5_000),
                            )
                        ),
                )
            val smallRequest = PeerSyncRequestDto(peerId = "android-gzip")

            // 1. First request is always uncompressed; response advertises
            // accepts_gzip_requests=true
            val resp1 = api.syncPeer(TEST_SERVER_URL, TEST_TOKEN, largeRequest)
            assertEquals(true, resp1?.acceptsGzipRequests)
            assertFalse(observed[0].compressBodyGzip)
            assertEquals(SYNC_READ_TIMEOUT_MS, observed[0].readTimeoutMs)
            assertEquals(SYNC_WRITE_TIMEOUT_MS, observed[0].writeTimeoutMs)
            assertEquals(SYNC_CALL_TIMEOUT_MS, observed[0].callTimeoutMs)

            // 2. Small payload stays uncompressed even when capability is known
            api.syncPeer(TEST_SERVER_URL, TEST_TOKEN, smallRequest)
            assertFalse(observed[1].compressBodyGzip)

            // 3. Large payload enables gzip compression
            api.syncPeer(TEST_SERVER_URL, TEST_TOKEN, largeRequest)
            assertTrue(observed[2].compressBodyGzip)

            // 4. HTTP 415 clears capability and immediately retries uncompressed
            failNextGzipWith415 = true
            val respAfter415 = api.syncPeer(TEST_SERVER_URL, TEST_TOKEN, largeRequest)
            assertNotNull(respAfter415)
            assertTrue(observed[3].compressBodyGzip)
            assertFalse(observed[4].compressBodyGzip)

            // 5. Subsequent large request stays uncompressed (no 415 ping-pong behind proxy)
            api.syncPeer(TEST_SERVER_URL, TEST_TOKEN, largeRequest)
            assertFalse(observed[5].compressBodyGzip)

            // 6. fetchMembershipSnapshot applies all three sync timeouts
            api.fetchMembershipSnapshot(TEST_SERVER_URL, TEST_TOKEN)
            val snapReq = observed.last()
            assertEquals(SYNC_READ_TIMEOUT_MS, snapReq.readTimeoutMs)
            assertEquals(SYNC_WRITE_TIMEOUT_MS, snapReq.writeTimeoutMs)
            assertEquals(SYNC_CALL_TIMEOUT_MS, snapReq.callTimeoutMs)

            // 7. buildOkHttpRequest compresses gzip body with Content-Encoding: gzip, strips
            // caller-supplied Content-Length, and sets JSON media type
            val rawJson = """{"hello":"${"z".repeat(4_200)}"}"""
            val okReq =
                buildOkHttpRequest(
                    request =
                        HttpRequest(
                            method = "POST",
                            url = "$TEST_SERVER_URL/api/v1/sync/peer",
                            headers = mapOf("Content-Length" to rawJson.length.toString()),
                            body = rawJson,
                            compressBodyGzip = true,
                        ),
                    canonicalUrl = "$TEST_SERVER_URL/api/v1/sync/peer",
                )
            assertNull(okReq.header("Content-Length"))
            assertEquals("gzip", okReq.header("Content-Encoding"))
            assertEquals("application/json", okReq.header("Content-Type"))
            assertEquals("application/json", okReq.body?.contentType().toString())
            val sink = Buffer()
            okReq.body?.writeTo(sink)
            val compressedBytes = sink.readByteArray()
            assertTrue(compressedBytes.size < rawJson.length)
            val inflated =
                GZIPInputStream(ByteArrayInputStream(compressedBytes)).bufferedReader().use { reader
                    ->
                    reader.readText()
                }
            assertEquals(rawJson, inflated)

            // 8. Redirect handling & resolveHopClient timeouts
            val redirectable =
                HttpRequest(
                    method = "POST",
                    url = "$TEST_SERVER_URL/api/v1/sync/peer",
                    body = rawJson,
                    readTimeoutMs = SYNC_READ_TIMEOUT_MS,
                    writeTimeoutMs = SYNC_WRITE_TIMEOUT_MS,
                    callTimeoutMs = SYNC_CALL_TIMEOUT_MS,
                    compressBodyGzip = true,
                )
            val sameOrigin307 =
                buildRedirectedRequest(redirectable, 307, "$TEST_SERVER_URL/v2/sync")
            assertEquals(SYNC_WRITE_TIMEOUT_MS, sameOrigin307.writeTimeoutMs)
            assertEquals(SYNC_CALL_TIMEOUT_MS, sameOrigin307.callTimeoutMs)
            assertTrue(sameOrigin307.compressBodyGzip)

            val sameOrigin302 =
                buildRedirectedRequest(redirectable, 302, "$TEST_SERVER_URL/v2/sync")
            assertFalse(sameOrigin302.compressBodyGzip)

            val crossOrigin307 =
                buildRedirectedRequest(redirectable, 307, "https://other.example.com/v2/sync")
            assertNull(crossOrigin307.readTimeoutMs)
            assertNull(crossOrigin307.writeTimeoutMs)
            assertNull(crossOrigin307.callTimeoutMs)
            assertFalse(crossOrigin307.compressBodyGzip)

            ServerOkHttpTransport().use { transport ->
                val customClient =
                    transport.resolveHopClient(
                        baseClient = transport.executeServerClient,
                        request = redirectable,
                        isStream = false,
                    )
                assertEquals(SYNC_READ_TIMEOUT_MS.toInt(), customClient.readTimeoutMillis)
                assertEquals(SYNC_WRITE_TIMEOUT_MS.toInt(), customClient.writeTimeoutMillis)
                assertEquals(SYNC_CALL_TIMEOUT_MS.toInt(), customClient.callTimeoutMillis)
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `throttleDuringMultiPagePullEvents emits cold start suppresses mid-pull rebuilds and flushes on end`() =
        runTest {
            val upstream = MutableSharedFlow<StampThrottleEvent<String>>(extraBufferCapacity = 16)
            val emitted = ArrayList<String>()
            val collectJob = launch {
                upstream.throttleDuringMultiPagePullEvents().collect { value -> emitted.add(value) }
            }
            runCurrent()

            // Cold start emits immediately even when multiPagePullActive == true
            upstream.emit(StampThrottleEvent("snap-0", multiPagePullActive = true))
            runCurrent()
            assertEquals(listOf("snap-0"), emitted)

            // Burst updates during an active multi-page pull are suppressed without periodic
            // full snapshot rebuilds, even after multiple seconds elapse.
            advanceTimeBy(300L)
            upstream.emit(StampThrottleEvent("snap-1", multiPagePullActive = true))
            advanceTimeBy(2_000L)
            upstream.emit(StampThrottleEvent("snap-2", multiPagePullActive = true))
            advanceTimeBy(10_000L)
            upstream.emit(StampThrottleEvent("snap-3", multiPagePullActive = true))
            runCurrent()
            assertEquals(listOf("snap-0"), emitted)

            // Transitioning out of multi-page pull immediately flushes the latest snapshot.
            upstream.emit(StampThrottleEvent("snap-4", multiPagePullActive = false))
            runCurrent()
            assertEquals(listOf("snap-0", "snap-4"), emitted)

            // Subsequent non-pull emissions pass through immediately; a new pull suppresses again.
            upstream.emit(StampThrottleEvent("snap-5", multiPagePullActive = false))
            upstream.emit(StampThrottleEvent("snap-6", multiPagePullActive = true))
            advanceTimeBy(5_000L)
            runCurrent()
            assertEquals(listOf("snap-0", "snap-4", "snap-5"), emitted)

            upstream.emit(StampThrottleEvent("snap-7", multiPagePullActive = false))
            runCurrent()
            assertEquals(listOf("snap-0", "snap-4", "snap-5", "snap-7"), emitted)

            collectJob.cancel()
        }

    private suspend fun configureTestServer(cursor: String) {
        env.settings.update {
            it.copy(
                serverUrl = TEST_SERVER_URL,
                bearerToken = TEST_TOKEN,
                peerId = "android-pipeline-peer",
                deviceName = "Pixel",
                lastPeerSyncCursor = cursor,
            )
        }
    }

    private suspend fun seedDueFeed(feedUrl: String) {
        env.database
            .dao()
            .upsertFeed(
                FeedRow(
                    id = "feed-due-timeout-test",
                    title = "Timeout Test Feed",
                    url = feedUrl,
                    lastPolled = null,
                    lastPolledBy = "server",
                ),
                markDirty = false,
            )
    }

    private fun extractSinceSeq(body: String?): Long {
        val match = Regex(""""since_seq":(\d+)""").find(body.orEmpty())
        return match?.groupValues?.get(1)?.toLong() ?: 0L
    }

    private fun buildPageResponseJson(
        seq: Long,
        hasMore: Boolean,
        serverHeadSeq: Long? = null,
    ): String {
        val hlc = HlcTimestamp.create(1_795_100_000_000L + seq, 0, "server").encode()
        val headFragment = serverHeadSeq?.let { ""","server_head_seq":$it""" }.orEmpty()
        return """{"server_peer_id":"server","sync_seq":$seq$headFragment,"server_hlc":"$hlc","sync_timestamp":"$TEST_TS","has_more":$hasMore,"active_peers":[],"entries":[{"id":"song-page-$seq","kind":"song","title":"Track $seq","created_at":"$TEST_TS","hlc":"$hlc"}],"collection_entries":[],"collection_generators":[],"consumption_log":[{"id":"log-page-$seq","entry_id":"song-page-$seq","ts":"$TEST_TS","status":"consumed","hlc":"$hlc"}],"comparisons":[],"tombstones":[]}"""
    }

    private fun sampleFeedEntry(id: String): SyncEntryRecordDto =
        SyncEntryRecordDto(
            id = id,
            kind = "feed",
            title = "Feed $id",
            feedSource = SyncFeedSourceDto(feedUrl = "https://example.com/$id.xml"),
        )

    private fun sampleItemEntry(id: String): SyncEntryRecordDto =
        SyncEntryRecordDto(id = id, kind = "article", title = "Article $id")

    private fun sampleBoardDto(id: String): SyncBoardDto =
        SyncBoardDto(
            id = id,
            adapterType = "hacker_news",
            sourceKey = "top-$id",
            sourceUrl = "https://news.ycombinator.com/",
            title = "Board $id",
        )

    private companion object {
        private const val TEST_SERVER_URL = "https://roche.tail123.ts.net"
        private const val TEST_TOKEN = "tok-pipeline"
        private const val TEST_TS = "2026-12-17T10:00:00Z"
        private const val ASYNC_TIMEOUT_MS = 5_000L
        private const val SAMPLE_RSS_XML =
            """<?xml version="1.0" encoding="UTF-8"?><rss version="2.0"><channel><title>Timeout Blog</title><link>https://timeout-fallback.example.com/</link><item><title>Fallback Post</title><link>https://timeout-fallback.example.com/1</link></item></channel></rss>"""
    }
}
