package com.grayvines.roche.data

import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionGeneratorEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.remote.HttpRequest
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.PeerSyncRequestDto
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SYNC_READ_TIMEOUT_MS
import com.grayvines.roche.data.remote.SyncBoardDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncEntryStateDto
import com.grayvines.roche.data.remote.SyncMembershipRepairPairDto
import com.grayvines.roche.data.remote.SyncMembershipRepairRequestDto
import com.grayvines.roche.data.remote.buildPeerSyncRequestPayload
import com.grayvines.roche.data.remote.rocheJson
import com.grayvines.roche.data.sync.ANTI_ENTROPY_COOLDOWN_MS
import com.grayvines.roche.data.sync.FLAG_RECONCILED_MEMBER_COOLDOWN_UNTIL
import com.grayvines.roche.data.sync.FLAG_RECONCILED_MEMBER_PAIR
import com.grayvines.roche.data.sync.PeerSyncCoordinator
import com.grayvines.roche.data.sync.PeerSyncRequestConfig
import com.grayvines.roche.data.sync.REPAIR_PAIR_CHUNK_SIZE
import com.grayvines.roche.data.sync.SyncPhase
import com.grayvines.roche.data.sync.SyncProgressState
import com.grayvines.roche.data.sync.SyncProgressTracker
import com.grayvines.roche.data.sync.buildTrackedPeerSyncRequest
import com.grayvines.roche.data.sync.computeMembershipsDigest
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import com.grayvines.roche.ui.components.formatSyncPageBadge
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

private const val REPAIR_TS = "2026-12-18T10:00:00Z"
private const val REPAIR_TS_NEWER = "2026-12-18T11:00:00Z"
private const val REPAIR_HLC = "001797501600000-0000-server"
private const val REPAIR_HLC_NEWER = "001797505200000-0000-server"
private const val REPAIR_SNAP_HLC = "001797501600000-0001-server"
private const val REPAIR_COL_ID = "1001-albums-repair"
private const val REPAIR_SERVER_URL = "https://roche.tailnet.ts.net"
private const val REPAIR_TOKEN = "test-repair-token"
private const val REPAIR_BASE_CLOCK_MS = 1_797_501_600_000L

class PeerSyncTargetedRepairAndEchoTest {
    @TempDir lateinit var tempDir: File

    private lateinit var env: TestRocheEnv

    @BeforeEach
    fun setUp() {
        env = TestRocheEnv(tempDir, "peer_sync_targeted_repair_echo.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        env.close()
    }

    @Test
    fun `omitUnchangedEcho is true only on non-reset delta pushes and encodes cleanly`() = runTest {
        val dao = env.database.dao()
        dao.upsertEntry(
            EntryEntity(
                id = "dirty-delta-item",
                kind = "article",
                title = "Dirty Delta Article",
                url = "https://example.com/delta",
                createdAt = REPAIR_TS,
                updatedAt = REPAIR_TS,
                hlc = REPAIR_HLC,
                isLocalDirty = true,
            )
        )

        val deltaReq =
            buildTrackedPeerSyncRequest(
                    dao = dao,
                    config =
                        PeerSyncRequestConfig(
                            peerId = "android-echo",
                            deviceName = "Pixel",
                            sinceSeq = 42L,
                            isResetRetry = false,
                        ),
                )
                .request
        assertTrue(deltaReq.omitUnchangedEcho)
        assertTrue(buildPeerSyncRequestPayload(deltaReq).contains("\"omit_unchanged_echo\":true"))

        val initialReq =
            buildTrackedPeerSyncRequest(
                    dao = dao,
                    config =
                        PeerSyncRequestConfig(
                            peerId = "android-echo",
                            deviceName = "Pixel",
                            sinceSeq = 0L,
                            isResetRetry = false,
                        ),
                )
                .request
        assertFalse(initialReq.omitUnchangedEcho)
        assertFalse(buildPeerSyncRequestPayload(initialReq).contains("omit_unchanged_echo"))

        val resetDeltaReq =
            buildTrackedPeerSyncRequest(
                    dao = dao,
                    config =
                        PeerSyncRequestConfig(
                            peerId = "android-echo",
                            deviceName = "Pixel",
                            sinceSeq = 42L,
                            isResetRetry = true,
                        ),
                )
                .request
        assertFalse(resetDeltaReq.omitUnchangedEcho)
    }

    @Test
    fun `incoming entry with null content preserves existing local entry_content fields`() =
        runTest {
            env.repository.catalog.ensureSystemSeeded()
            val dao = env.database.dao()
            seedEntryWithFullContent(
                entryId = "pod-ep-1",
                kind = "podcast_episode",
                contentType = "audio",
                contentHtml = "<p>Full podcast notes</p>",
                contentText = "Full podcast notes",
                audioUrl = "https://cdn.example.com/ep1.mp3",
                videoUrl = "https://cdn.example.com/ep1.mp4",
                duration = "45:30",
            )
            seedEntryWithFullContent(
                entryId = "art-short-1",
                kind = "article",
                contentType = "article",
                contentHtml = "<p>Short saved body</p>",
                contentText = "Short saved body",
                audioUrl = null,
                videoUrl = null,
                duration = "3m",
            )

            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = env.database.writeLock,
                catalogStore = env.repository.catalog,
                response =
                    PeerSyncResponseDto(
                        serverPeerId = "server",
                        syncSeq = 60L,
                        serverHlc = REPAIR_HLC_NEWER,
                        syncTimestamp = REPAIR_TS_NEWER,
                        entries =
                            listOf(
                                SyncEntryRecordDto(
                                    id = "pod-ep-1",
                                    kind = "podcast_episode",
                                    title = "Updated Podcast Title",
                                    url = "https://example.com/pod-ep-1",
                                    updatedAt = REPAIR_TS_NEWER,
                                    hlc = REPAIR_HLC_NEWER,
                                    content = null,
                                    state =
                                        SyncEntryStateDto(
                                            inboxState = "dismissed",
                                            readAt = null,
                                            progress = 0.75,
                                            interactionUpdatedAt = REPAIR_TS_NEWER,
                                            hlc = REPAIR_HLC_NEWER,
                                        ),
                                ),
                                SyncEntryRecordDto(
                                    id = "art-short-1",
                                    kind = "article",
                                    title = "Updated Article Title",
                                    url = "https://example.com/art-short-1",
                                    summary = "Short summary",
                                    updatedAt = REPAIR_TS_NEWER,
                                    hlc = REPAIR_HLC_NEWER,
                                    content = null,
                                    state =
                                        SyncEntryStateDto(
                                            inboxState = "dismissed",
                                            readAt = REPAIR_TS_NEWER,
                                            progress = 1.0,
                                            interactionUpdatedAt = REPAIR_TS_NEWER,
                                            hlc = REPAIR_HLC_NEWER,
                                        ),
                                ),
                            ),
                    ),
            )

            val podContent = checkNotNull(dao.getEntryContentById("pod-ep-1"))
            assertEquals("audio", podContent.contentType)
            assertEquals("<p>Full podcast notes</p>", podContent.contentHtml)
            assertEquals("Full podcast notes", podContent.contentText)
            assertEquals("https://cdn.example.com/ep1.mp3", podContent.audioUrl)
            assertEquals("https://cdn.example.com/ep1.mp4", podContent.videoUrl)
            assertEquals("45:30", podContent.duration)
            assertEquals("dismissed", dao.getEntryStateById("pod-ep-1")?.inboxState)

            val artContent = checkNotNull(dao.getEntryContentById("art-short-1"))
            assertEquals("<p>Short saved body</p>", artContent.contentHtml)
            assertEquals("Short saved body", artContent.contentText)
            assertEquals("3m", artContent.duration)
            assertEquals("Updated Article Title", dao.getEntryById("art-short-1")?.title)
        }

    @Test
    fun `incoming board with null snapshotItems preserves local board_items while updating telemetry`() =
        runTest {
            env.repository.catalog.ensureSystemSeeded()
            val dao = env.database.dao()
            env.database.inWriteTx {
                dao.upsertBoard(
                    BoardEntity(
                        id = "board-hn-top",
                        adapterType = "hacker_news",
                        sourceKey = "top",
                        sourceUrl = "https://news.ycombinator.com/",
                        title = "HN Top",
                        lastPolledAt = REPAIR_TS,
                        snapshotFetchedAt = REPAIR_TS,
                        snapshotHlc = REPAIR_SNAP_HLC,
                        createdAt = REPAIR_TS,
                        updatedAt = REPAIR_TS,
                        hlc = REPAIR_HLC,
                    )
                )
                dao.insertBoardItems(
                    listOf(
                        BoardItemEntity(
                            boardId = "board-hn-top",
                            externalId = "story-1",
                            rank = 1,
                            title = "First Story",
                            url = "https://example.com/story-1",
                            fetchedAt = REPAIR_TS,
                        ),
                        BoardItemEntity(
                            boardId = "board-hn-top",
                            externalId = "story-2",
                            rank = 2,
                            title = "Second Story",
                            url = "https://example.com/story-2",
                            fetchedAt = REPAIR_TS,
                        ),
                    )
                )
            }

            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = env.database.writeLock,
                catalogStore = env.repository.catalog,
                response =
                    PeerSyncResponseDto(
                        serverPeerId = "server",
                        syncSeq = 61L,
                        serverHlc = REPAIR_HLC_NEWER,
                        syncTimestamp = REPAIR_TS_NEWER,
                        boards =
                            listOf(
                                SyncBoardDto(
                                    id = "board-hn-top",
                                    adapterType = "hacker_news",
                                    sourceKey = "top",
                                    sourceUrl = "https://news.ycombinator.com/",
                                    title = "HN Top Renamed",
                                    pollInterval = 45,
                                    lastPolledAt = REPAIR_TS_NEWER,
                                    lastPolledBy = "server",
                                    snapshotFetchedAt = REPAIR_TS_NEWER,
                                    snapshotHlc = REPAIR_HLC_NEWER,
                                    createdAt = REPAIR_TS,
                                    updatedAt = REPAIR_TS_NEWER,
                                    hlc = REPAIR_HLC_NEWER,
                                    snapshotItems = null,
                                )
                            ),
                    ),
            )

            val updatedBoard = checkNotNull(dao.getBoardById("board-hn-top"))
            assertEquals("HN Top Renamed", updatedBoard.title)
            assertEquals(45, updatedBoard.pollInterval)
            assertEquals(REPAIR_TS_NEWER, updatedBoard.lastPolledAt)
            assertEquals(REPAIR_SNAP_HLC, updatedBoard.snapshotHlc)
            assertEquals(REPAIR_TS, updatedBoard.snapshotFetchedAt)
            val boardItemIds = dao.getBoardItemsForBoard("board-hn-top").map { it.externalId }
            assertEquals(listOf("story-1", "story-2"), boardItemIds)
        }

    @Test
    fun `targeted repair fixes missing pairs and deduped remaps without sinceSeq 0 full pull`() =
        runTest {
            env.repository.catalog.ensureSystemSeeded()
            val dao = env.database.dao()
            seedManualList(listOf("alb-1", "alb-local-uuid"))
            env.database.inWriteTx {
                dao.insertEntryIdentifierIgnore(
                    EntryIdentifierEntity("musicbrainz", "mbid-remap-1", "alb-local-uuid")
                )
            }
            val serverDigest =
                computeMembershipsDigest(
                    listOf(
                        REPAIR_COL_ID to "alb-1",
                        REPAIR_COL_ID to "alb-server-uuid",
                        REPAIR_COL_ID to "alb-missing-2",
                    )
                )
            val peerSinceSeqs = ArrayList<Long>()
            val repairRequests = ArrayList<SyncMembershipRepairRequestDto>()
            var snapshotCalls = 0
            val coordinator = buildCoordinator { req ->
                when {
                    req.url.endsWith("/api/v1/sync/collection-memberships") -> {
                        snapshotCalls++
                        HttpResponse(
                            statusCode = 200,
                            body =
                                """{"sync_seq":50,"digest":"$serverDigest","collections":[{"collection_id":"$REPAIR_COL_ID","entry_ids":["alb-1","alb-server-uuid","alb-missing-2"]}]}""",
                        )
                    }
                    req.url.endsWith("/api/v1/sync/collection-memberships/repair") -> {
                        repairRequests.add(decodeRepairRequest(req))
                        HttpResponse(
                            statusCode = 200,
                            body =
                                """{"server_peer_id":"server","sync_seq":50,"server_hlc":"$REPAIR_HLC_NEWER","sync_timestamp":"$REPAIR_TS_NEWER","entries":[{"id":"alb-server-uuid","kind":"album","title":"Album alb-local-uuid","identifiers":[{"scheme":"musicbrainz","value":"mbid-remap-1"}],"created_at":"$REPAIR_TS","hlc":"$REPAIR_HLC_NEWER"},{"id":"alb-missing-2","kind":"album","title":"Album Missing 2","created_at":"$REPAIR_TS","hlc":"$REPAIR_HLC_NEWER"}],"collection_entries":[{"collection_id":"$REPAIR_COL_ID","entry_id":"alb-server-uuid","added_at":"$REPAIR_TS","hlc":"$REPAIR_HLC_NEWER"},{"collection_id":"$REPAIR_COL_ID","entry_id":"alb-missing-2","added_at":"$REPAIR_TS","hlc":"$REPAIR_HLC_NEWER"}],"collection_generators":[],"tombstones":[]}""",
                        )
                    }
                    else -> {
                        peerSinceSeqs.add(decodePeerSyncRequest(req).sinceSeq)
                        HttpResponse(
                            statusCode = 200,
                            body = emptyPeerSyncJson(syncSeq = 50, digest = serverDigest),
                        )
                    }
                }
            }
            configureServer(cursor = "50")

            coordinator.syncAndCooperativePoll(env.settings.settings.first())

            assertEquals(listOf(50L), peerSinceSeqs)
            assertEquals(1, snapshotCalls)
            assertEquals(1, repairRequests.size)
            assertEquals(
                setOf(
                    SyncMembershipRepairPairDto(REPAIR_COL_ID, "alb-server-uuid"),
                    SyncMembershipRepairPairDto(REPAIR_COL_ID, "alb-missing-2"),
                ),
                repairRequests.single().pairs.toSet(),
            )
            assertEquals(
                listOf("alb-1", "alb-local-uuid", "alb-missing-2"),
                sortedMembershipIds(REPAIR_COL_ID),
            )
            assertNotNull(dao.getLocalSyncFlag(FLAG_RECONCILED_MEMBER_PAIR))
            assertEquals("50", env.settings.settings.first().lastPeerSyncCursor)

            // Re-syncing must NOT re-fetch snapshot or re-call repair
            coordinator.syncAndCooperativePoll(env.settings.settings.first())
            assertEquals(1, snapshotCalls)
            assertEquals(1, repairRequests.size)
            assertEquals(listOf(50L, 50L), peerSinceSeqs)
        }

    @Test
    fun `targeted repair chunks missing pairs in batches of 500 without full pull`() = runTest {
        seedManualList(emptyList())
        val totalMissing = REPAIR_PAIR_CHUNK_SIZE + 5
        val entryIds = (1..totalMissing).map { idx -> "alb-chunk-$idx" }
        val serverDigest = computeMembershipsDigest(entryIds.map { REPAIR_COL_ID to it })
        val entryIdsJson = entryIds.joinToString(",") { "\"$it\"" }
        val peerSinceSeqs = ArrayList<Long>()
        val chunkSizes = ArrayList<Int>()
        val coordinator = buildCoordinator { req ->
            when {
                req.url.endsWith("/api/v1/sync/collection-memberships") -> {
                    HttpResponse(
                        statusCode = 200,
                        body =
                            """{"sync_seq":50,"digest":"$serverDigest","collections":[{"collection_id":"$REPAIR_COL_ID","entry_ids":[$entryIdsJson]}]}""",
                    )
                }
                req.url.endsWith("/api/v1/sync/collection-memberships/repair") -> {
                    val repairReq = decodeRepairRequest(req)
                    chunkSizes.add(repairReq.pairs.size)
                    HttpResponse(
                        statusCode = 200,
                        body =
                            """{"server_peer_id":"server","sync_seq":50,"server_hlc":"$REPAIR_HLC_NEWER","sync_timestamp":"$REPAIR_TS_NEWER","entries":[],"collection_entries":[],"collection_generators":[],"tombstones":[]}""",
                    )
                }
                else -> {
                    peerSinceSeqs.add(decodePeerSyncRequest(req).sinceSeq)
                    HttpResponse(
                        statusCode = 200,
                        body = emptyPeerSyncJson(syncSeq = 50, digest = serverDigest),
                    )
                }
            }
        }
        configureServer(cursor = "50")

        coordinator.syncAndCooperativePoll(env.settings.settings.first())

        assertEquals(listOf(50L), peerSinceSeqs)
        assertEquals(listOf(REPAIR_PAIR_CHUNK_SIZE, 5), chunkSizes)
    }

    @Test
    fun `dangling generator repair uses targeted repair endpoint without sinceSeq 0 full pull`() =
        runTest {
            env.repository.catalog.ensureSystemSeeded()
            val dao = env.database.dao()
            seedManualList(listOf("alb-1", "alb-stale"))
            env.database.inWriteTx {
                dao.upsertCollectionGenerator(
                    CollectionGeneratorEntity(
                        collectionId = REPAIR_COL_ID,
                        enabled = true,
                        currentEntryId = "alb-stale",
                        drawnAt = REPAIR_TS,
                        updatedAt = REPAIR_TS,
                        hlc = REPAIR_HLC,
                        isLocalDirty = false,
                    )
                )
            }
            val serverDigest = computeMembershipsDigest(listOf(REPAIR_COL_ID to "alb-1"))
            val peerSinceSeqs = ArrayList<Long>()
            val repairRequests = ArrayList<SyncMembershipRepairRequestDto>()
            val coordinator = buildCoordinator { req ->
                when {
                    req.url.endsWith("/api/v1/sync/collection-memberships") -> {
                        HttpResponse(
                            statusCode = 200,
                            body =
                                """{"sync_seq":50,"digest":"$serverDigest","collections":[{"collection_id":"$REPAIR_COL_ID","entry_ids":["alb-1"]}]}""",
                        )
                    }
                    req.url.endsWith("/api/v1/sync/collection-memberships/repair") -> {
                        repairRequests.add(decodeRepairRequest(req))
                        HttpResponse(
                            statusCode = 200,
                            body =
                                """{"server_peer_id":"server","sync_seq":50,"server_hlc":"$REPAIR_HLC_NEWER","sync_timestamp":"$REPAIR_TS_NEWER","entries":[],"collection_entries":[],"collection_generators":[{"collection_id":"$REPAIR_COL_ID","enabled":true,"current_entry_id":"alb-1","drawn_at":"$REPAIR_TS_NEWER","updated_at":"$REPAIR_TS_NEWER","hlc":"$REPAIR_HLC_NEWER"}],"tombstones":[]}""",
                        )
                    }
                    else -> {
                        peerSinceSeqs.add(decodePeerSyncRequest(req).sinceSeq)
                        HttpResponse(
                            statusCode = 200,
                            body = emptyPeerSyncJson(syncSeq = 50, digest = serverDigest),
                        )
                    }
                }
            }
            configureServer(cursor = "50")

            coordinator.syncAndCooperativePoll(env.settings.settings.first())

            assertEquals(listOf(50L), peerSinceSeqs)
            assertEquals(1, repairRequests.size)
            assertTrue(repairRequests.single().pairs.isEmpty())
            assertEquals(listOf(REPAIR_COL_ID), repairRequests.single().generatorCollectionIds)
            assertEquals("alb-1", dao.getCollectionGenerator(REPAIR_COL_ID)?.currentEntryId)
            assertNull(dao.getLocalSyncFlag(FLAG_RECONCILED_MEMBER_PAIR))
        }

    @Test
    fun `server advancing sync_seq with zero local extras finalizes without aborting or looping`() =
        runTest {
            env.repository.catalog.ensureSystemSeeded()
            val dao = env.database.dao()
            seedManualList(listOf("alb-1"))
            val serverDigest =
                computeMembershipsDigest(listOf(REPAIR_COL_ID to "alb-1", REPAIR_COL_ID to "alb-2"))
            var snapshotCalls = 0
            var repairCalls = 0
            val peerSinceSeqs = ArrayList<Long>()
            val coordinator = buildCoordinator { req ->
                when {
                    req.url.endsWith("/api/v1/sync/collection-memberships") -> {
                        snapshotCalls++
                        HttpResponse(
                            statusCode = 200,
                            body =
                                """{"sync_seq":50,"digest":"$serverDigest","collections":[{"collection_id":"$REPAIR_COL_ID","entry_ids":["alb-1","alb-2"]}]}""",
                        )
                    }
                    req.url.endsWith("/api/v1/sync/collection-memberships/repair") -> {
                        repairCalls++
                        HttpResponse(
                            statusCode = 200,
                            body =
                                """{"server_peer_id":"server","sync_seq":51,"server_hlc":"$REPAIR_HLC_NEWER","sync_timestamp":"$REPAIR_TS_NEWER","entries":[{"id":"alb-2","kind":"album","title":"Album 2","created_at":"$REPAIR_TS","hlc":"$REPAIR_HLC_NEWER"}],"collection_entries":[{"collection_id":"$REPAIR_COL_ID","entry_id":"alb-2","added_at":"$REPAIR_TS","hlc":"$REPAIR_HLC_NEWER"}],"collection_generators":[],"tombstones":[]}""",
                        )
                    }
                    else -> {
                        peerSinceSeqs.add(decodePeerSyncRequest(req).sinceSeq)
                        HttpResponse(
                            statusCode = 200,
                            body = emptyPeerSyncJson(syncSeq = 50, digest = serverDigest),
                        )
                    }
                }
            }
            configureServer(cursor = "50")

            coordinator.syncAndCooperativePoll(env.settings.settings.first())
            assertEquals(1, snapshotCalls)
            assertEquals(1, repairCalls)
            assertEquals(listOf(50L), peerSinceSeqs)
            assertEquals("50", env.settings.settings.first().lastPeerSyncCursor)
            assertNull(dao.getLocalSyncFlag(FLAG_RECONCILED_MEMBER_COOLDOWN_UNTIL))

            // Second sync matches digest immediately — zero snapshot/repair calls
            coordinator.syncAndCooperativePoll(env.settings.settings.first())
            assertEquals(1, snapshotCalls)
            assertEquals(1, repairCalls)
            assertEquals(listOf(50L, 50L), peerSinceSeqs)
        }

    @Test
    fun `server advancing sync_seq with local extras refetches snapshot once and prunes cleanly`() =
        runTest {
            env.repository.catalog.ensureSystemSeeded()
            val dao = env.database.dao()
            seedManualList(listOf("alb-1", "alb-stale-extra"))
            val digest =
                computeMembershipsDigest(listOf(REPAIR_COL_ID to "alb-1", REPAIR_COL_ID to "alb-2"))
            var repaired = false
            var snapshotCalls = 0
            val peerSinceSeqs = ArrayList<Long>()
            val coordinator = buildCoordinator { req ->
                when {
                    req.url.endsWith("/api/v1/sync/collection-memberships") -> {
                        snapshotCalls++
                        val snapSeq = if (repaired) 51L else 50L
                        HttpResponse(
                            statusCode = 200,
                            body =
                                """{"sync_seq":$snapSeq,"digest":"$digest","collections":[{"collection_id":"$REPAIR_COL_ID","entry_ids":["alb-1","alb-2"]}]}""",
                        )
                    }
                    req.url.endsWith("/api/v1/sync/collection-memberships/repair") -> {
                        repaired = true
                        HttpResponse(
                            statusCode = 200,
                            body =
                                """{"server_peer_id":"server","sync_seq":51,"server_hlc":"$REPAIR_HLC_NEWER","sync_timestamp":"$REPAIR_TS_NEWER","entries":[{"id":"alb-2","kind":"album","title":"Album 2","created_at":"$REPAIR_TS","hlc":"$REPAIR_HLC_NEWER"}],"collection_entries":[{"collection_id":"$REPAIR_COL_ID","entry_id":"alb-2","added_at":"$REPAIR_TS","hlc":"$REPAIR_HLC_NEWER"}],"collection_generators":[],"tombstones":[]}""",
                        )
                    }
                    else -> {
                        peerSinceSeqs.add(decodePeerSyncRequest(req).sinceSeq)
                        HttpResponse(
                            statusCode = 200,
                            body = emptyPeerSyncJson(syncSeq = 50, digest = digest),
                        )
                    }
                }
            }
            configureServer(cursor = "50")

            coordinator.syncAndCooperativePoll(env.settings.settings.first())
            assertEquals(2, snapshotCalls)
            assertEquals(listOf(50L), peerSinceSeqs)
            assertEquals(listOf("alb-1", "alb-2"), sortedMembershipIds(REPAIR_COL_ID))
            assertNull(dao.getLocalSyncFlag(FLAG_RECONCILED_MEMBER_PAIR))
            assertNull(dao.getLocalSyncFlag(FLAG_RECONCILED_MEMBER_COOLDOWN_UNTIL))
        }

    @Test
    fun `legacy server 404 fallback applies cooldown on advancing sync_seq race and avoids infinite loop`() =
        runTest {
            env.repository.catalog.ensureSystemSeeded()
            val dao = env.database.dao()
            seedManualList(listOf("alb-1"))
            var nowMs = REPAIR_BASE_CLOCK_MS
            val server = LegacyRaceMockServer()
            val coordinator = buildCoordinator(clockMs = { nowMs }) { req -> server.handle(req) }
            configureServer(cursor = "50")

            // Sync 1: 404 on /repair falls back to sinceSeq=0; race sets cooldown and preserves
            // alb-3
            coordinator.syncAndCooperativePoll(env.settings.settings.first())
            assertEquals(1, server.fullPullCalls)
            assertEquals(listOf("alb-1", "alb-2", "alb-3"), sortedMembershipIds(REPAIR_COL_ID))
            val cooldownFlag =
                dao.getLocalSyncFlag(FLAG_RECONCILED_MEMBER_COOLDOWN_UNTIL)?.toLongOrNull()
            assertEquals(REPAIR_BASE_CLOCK_MS + ANTI_ENTROPY_COOLDOWN_MS, cooldownFlag)

            // Sync 2 within cooldown window: must NOT fetch snapshot or loop full pull
            val snapshotsAfterSync1 = server.snapshotCalls
            nowMs += 60_000L
            coordinator.syncAndCooperativePoll(env.settings.settings.first())
            assertEquals(snapshotsAfterSync1, server.snapshotCalls)
            assertEquals(1, server.fullPullCalls)

            // Sync 3 after cooldown expires: retries snapshot fetch
            nowMs += ANTI_ENTROPY_COOLDOWN_MS
            coordinator.syncAndCooperativePoll(env.settings.settings.first())
            assertTrue(server.snapshotCalls > snapshotsAfterSync1)

            // Sync 4 when digests match: immediately clears cooldown flag
            val snapshotsBeforeMatch = server.snapshotCalls
            server.returnMatchingDigest = true
            coordinator.syncAndCooperativePoll(env.settings.settings.first())
            assertNull(dao.getLocalSyncFlag(FLAG_RECONCILED_MEMBER_COOLDOWN_UNTIL))
            assertEquals(snapshotsBeforeMatch, server.snapshotCalls)
        }

    @Test
    fun `allowReconcile false skips anti-entropy and repairMembershipSnapshot handles 404 405 and timeouts`() =
        runTest {
            seedManualList(listOf("alb-1", "alb-extra"))
            val serverDigest = computeMembershipsDigest(listOf(REPAIR_COL_ID to "alb-1"))
            var snapshotCalls = 0
            val coordinator = buildCoordinator { req ->
                if (req.url.endsWith("/api/v1/sync/collection-memberships")) {
                    snapshotCalls++
                    HttpResponse(statusCode = 500, body = "must skip when allowReconcile=false")
                } else {
                    HttpResponse(
                        statusCode = 200,
                        body = emptyPeerSyncJson(syncSeq = 50, digest = serverDigest),
                    )
                }
            }
            configureServer(cursor = "50")

            coordinator.syncAndCooperativePoll(
                currentSettings = env.settings.settings.first(),
                includeCooperativePoll = false,
                allowReconcile = false,
            )
            assertEquals(0, snapshotCalls)

            val observed = ArrayList<HttpRequest>()
            var nextStatus = 404
            val api = tailnetServerApi { req ->
                observed.add(req)
                HttpResponse(statusCode = nextStatus, body = "")
            }
            val repairReq =
                SyncMembershipRepairRequestDto(
                    pairs = listOf(SyncMembershipRepairPairDto(REPAIR_COL_ID, "alb-missing"))
                )
            assertNull(api.repairMembershipSnapshot(REPAIR_SERVER_URL, REPAIR_TOKEN, repairReq))
            assertEquals(SYNC_READ_TIMEOUT_MS, observed.last().readTimeoutMs)
            assertEquals("POST", observed.last().method)

            nextStatus = 405
            assertNull(api.repairMembershipSnapshot(REPAIR_SERVER_URL, REPAIR_TOKEN, repairReq))
        }

    @Test
    fun `formatSyncPageBadge displays delta counts on delta syncs and absolute counts on initial sync`() {
        val deltaPartial =
            SyncProgressState(
                isActive = true,
                phase = SyncPhase.PULLING,
                currentPage = 1,
                pullStartSeq = 84_316L,
                currentSeq = 84_318L,
                targetSeq = 84_321L,
            )
        assertEquals("Page 1 · 2/5", formatSyncPageBadge(deltaPartial))

        val deltaComplete = deltaPartial.copy(currentSeq = 84_321L)
        assertEquals("Page 1 · 5/5", formatSyncPageBadge(deltaComplete))

        val deltaIdle =
            SyncProgressState(
                isActive = true,
                phase = SyncPhase.PULLING,
                currentPage = 1,
                pullStartSeq = 84_321L,
                currentSeq = 84_321L,
                targetSeq = 84_321L,
            )
        assertEquals("Page 1", formatSyncPageBadge(deltaIdle))

        val initialSync =
            SyncProgressState(
                isActive = true,
                phase = SyncPhase.PULLING,
                currentPage = 2,
                pullStartSeq = 0L,
                currentSeq = 120L,
                targetSeq = 400L,
            )
        assertEquals("Page 2 · 120/400", formatSyncPageBadge(initialSync))

        val emitted = ArrayList<SyncProgressState>()
        val tracker = SyncProgressTracker(onUpdate = emitted::add)
        tracker.startPull(84_316L)
        tracker.onPullPageReceived(
            pageNumber = 1,
            response =
                PeerSyncResponseDto(
                    serverPeerId = "server",
                    syncSeq = 84_321L,
                    serverHeadSeq = 84_321L,
                    hasMore = false,
                ),
        )
        assertEquals(84_316L, emitted.last().pullStartSeq)
        assertEquals("Page 1 · 5/5", formatSyncPageBadge(emitted.last()))
    }

    private fun decodePeerSyncRequest(req: HttpRequest): PeerSyncRequestDto =
        rocheJson.decodeFromString(PeerSyncRequestDto.serializer(), req.body.orEmpty())

    private fun decodeRepairRequest(req: HttpRequest): SyncMembershipRepairRequestDto =
        rocheJson.decodeFromString(SyncMembershipRepairRequestDto.serializer(), req.body.orEmpty())

    private suspend fun sortedMembershipIds(collectionId: String): List<String> {
        val rows = env.database.dao().getCollectionMemberships(collectionId)
        return rows.map { it.entryId }.sorted()
    }

    private suspend fun seedEntryWithFullContent(
        entryId: String,
        kind: String,
        contentType: String,
        contentHtml: String,
        contentText: String,
        audioUrl: String?,
        videoUrl: String?,
        duration: String?,
    ) {
        val dao = env.database.dao()
        env.database.inWriteTx {
            dao.upsertEntry(
                EntryEntity(
                    id = entryId,
                    kind = kind,
                    title = "Initial $entryId",
                    url = "https://example.com/$entryId",
                    createdAt = REPAIR_TS,
                    updatedAt = REPAIR_TS,
                    hlc = REPAIR_HLC,
                )
            )
            dao.upsertEntryContent(
                EntryContentEntity(
                    entryId = entryId,
                    contentType = contentType,
                    contentText = contentText,
                    contentHtml = contentHtml,
                    audioUrl = audioUrl,
                    videoUrl = videoUrl,
                    duration = duration,
                )
            )
            dao.upsertEntryState(
                EntryStateEntity(
                    entryId = entryId,
                    inboxState = "unread",
                    updatedAt = REPAIR_TS,
                    hlc = REPAIR_HLC,
                )
            )
        }
    }

    private suspend fun seedManualList(albumIds: List<String>) {
        env.repository.catalog.ensureSystemSeeded()
        val dao = env.database.dao()
        env.database.inWriteTx {
            dao.upsertEntry(
                EntryEntity(
                    id = REPAIR_COL_ID,
                    kind = "collection",
                    title = "1001 Albums Repair",
                    createdAt = REPAIR_TS,
                    updatedAt = REPAIR_TS,
                    hlc = REPAIR_HLC,
                )
            )
            dao.upsertCollectionSpec(
                CollectionSpecEntity(
                    collectionId = REPAIR_COL_ID,
                    slug = "1001-repair",
                    role = "list",
                )
            )
            for (albumId in albumIds) {
                dao.upsertEntry(
                    EntryEntity(
                        id = albumId,
                        kind = "album",
                        title = "Album $albumId",
                        createdAt = REPAIR_TS,
                        updatedAt = REPAIR_TS,
                        hlc = REPAIR_HLC,
                    )
                )
                dao.upsertCollectionEntry(
                    CollectionEntryEntity(
                        collectionId = REPAIR_COL_ID,
                        entryId = albumId,
                        addedAt = REPAIR_TS,
                        hlc = REPAIR_HLC,
                    )
                )
            }
        }
    }

    private fun buildCoordinator(
        clockMs: () -> Long = System::currentTimeMillis,
        handler: suspend (HttpRequest) -> HttpResponse,
    ): PeerSyncCoordinator =
        PeerSyncCoordinator(
            dao = env.database.dao(),
            writeLock = env.database.writeLock,
            serverApi = tailnetServerApi(handler),
            catalogStore = env.repository.catalog,
            onSyncCursorUpdated = { cursor ->
                env.settings.update { it.copy(lastPeerSyncCursor = cursor) }
            },
            clockMs = clockMs,
        )

    private suspend fun configureServer(cursor: String) {
        env.settings.update {
            it.copy(
                serverUrl = REPAIR_SERVER_URL,
                bearerToken = REPAIR_TOKEN,
                lastPeerSyncCursor = cursor,
            )
        }
    }

    private fun emptyPeerSyncJson(syncSeq: Long, digest: String?): String =
        buildEmptyPeerSyncJson(syncSeq, digest)
}

private fun buildEmptyPeerSyncJson(syncSeq: Long, digest: String?): String {
    val digestField = digest?.let { ""","collection_memberships_digest":"$it"""" }.orEmpty()
    return """{"server_peer_id":"server","sync_seq":$syncSeq,"server_hlc":"$REPAIR_HLC","sync_timestamp":"$REPAIR_TS","has_more":false,"reset_required":false,"active_peers":[],"entries":[],"collection_entries":[],"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":[]$digestField}"""
}

private class LegacyRaceMockServer {
    private val digestAt50 =
        computeMembershipsDigest(listOf(REPAIR_COL_ID to "alb-1", REPAIR_COL_ID to "alb-2"))
    private val digestAt51 =
        computeMembershipsDigest(
            listOf(
                REPAIR_COL_ID to "alb-1",
                REPAIR_COL_ID to "alb-2",
                REPAIR_COL_ID to "alb-3",
            )
        )
    private val nextHlc = HlcTimestamp.create(REPAIR_BASE_CLOCK_MS + 10_000L, 0, "server").encode()
    var fullPullCalls = 0
    var snapshotCalls = 0
    var returnMatchingDigest = false

    fun handle(req: HttpRequest): HttpResponse =
        when {
            req.url.endsWith("/api/v1/sync/collection-memberships") -> {
                snapshotCalls++
                HttpResponse(
                    statusCode = 200,
                    body =
                        """{"sync_seq":50,"digest":"$digestAt50","collections":[{"collection_id":"$REPAIR_COL_ID","entry_ids":["alb-1","alb-2"]}]}""",
                )
            }
            req.url.endsWith("/api/v1/sync/collection-memberships/repair") -> {
                HttpResponse(statusCode = 404, body = "")
            }
            else -> {
                handlePeerSync(req)
            }
        }

    private fun handlePeerSync(req: HttpRequest): HttpResponse {
        val parsed = rocheJson.decodeFromString(PeerSyncRequestDto.serializer(), req.body.orEmpty())
        return if (parsed.sinceSeq == 0L) {
            fullPullCalls++
            HttpResponse(
                statusCode = 200,
                body =
                    """{"server_peer_id":"server","sync_seq":51,"server_hlc":"$nextHlc","sync_timestamp":"$REPAIR_TS_NEWER","has_more":false,"reset_required":false,"active_peers":[],"entries":[{"id":"alb-2","kind":"album","title":"Album 2","created_at":"$REPAIR_TS","hlc":"$nextHlc"},{"id":"alb-3","kind":"album","title":"Album 3","created_at":"$REPAIR_TS","hlc":"$nextHlc"}],"collection_entries":[{"collection_id":"$REPAIR_COL_ID","entry_id":"alb-2","added_at":"$REPAIR_TS","hlc":"$nextHlc"},{"collection_id":"$REPAIR_COL_ID","entry_id":"alb-3","added_at":"$REPAIR_TS","hlc":"$nextHlc"}],"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":[],"collection_memberships_digest":"$digestAt51"}""",
            )
        } else {
            val digest = if (returnMatchingDigest) digestAt51 else digestAt50
            val seq = if (fullPullCalls > 0) 51L else 50L
            HttpResponse(
                statusCode = 200,
                body = buildEmptyPeerSyncJson(syncSeq = seq, digest = digest),
            )
        }
    }
}
