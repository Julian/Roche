package com.grayvines.roche.data

import com.grayvines.roche.core.FLAG_LOCAL_HLC
import com.grayvines.roche.core.compareHlc
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionGeneratorEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.LocalSyncFlagEntity
import com.grayvines.roche.data.remote.HttpRequest
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.PeerSyncRequestDto
import com.grayvines.roche.data.remote.SyncMembershipRepairPairDto
import com.grayvines.roche.data.remote.SyncMembershipRepairRequestDto
import com.grayvines.roche.data.remote.rocheJson
import com.grayvines.roche.data.sync.ANTI_ENTROPY_COOLDOWN_MS
import com.grayvines.roche.data.sync.FLAG_RECONCILED_MEMBER_COOLDOWN_UNTIL
import com.grayvines.roche.data.sync.FLAG_RECONCILED_MEMBER_PAIR
import com.grayvines.roche.data.sync.MAX_TARGETED_REPAIR_PAIRS
import com.grayvines.roche.data.sync.PeerSyncCoordinator
import com.grayvines.roche.data.sync.REPAIR_GENERATOR_CHUNK_SIZE
import com.grayvines.roche.data.sync.REPAIR_PAIR_CHUNK_SIZE
import com.grayvines.roche.data.sync.SyncPhase
import com.grayvines.roche.data.sync.SyncProgressState
import com.grayvines.roche.data.sync.computeMembershipsDigest
import com.grayvines.roche.ui.components.formatSyncPageBadge
import java.io.File
import java.util.Locale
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

private const val EDGE2_TS = "2026-12-18T10:00:00Z"
private const val EDGE2_TS_NEWER = "2026-12-18T11:00:00Z"
private const val EDGE2_HLC = "001797501600000-0000-server"
private const val EDGE2_HLC_NEWER = "001797505200000-0000-server"
private const val EDGE2_COL_ID = "1001-albums-edge2"
private const val EDGE2_EMPTY_GEN_COL_ID = "1001-albums-empty-gen"
private const val EDGE2_SERVER_URL = "https://roche.tailnet.ts.net"
private const val EDGE2_TOKEN = "test-edge2-token"
private const val EDGE2_BASE_CLOCK_MS = 1_797_501_600_000L

class PeerSyncTargetedRepairEdgeCasesTest {
    @TempDir lateinit var tempDir: File

    private lateinit var env: TestRocheEnv

    @BeforeEach
    fun setUp() {
        env = TestRocheEnv(tempDir, "peer_sync_targeted_repair_edge_cases.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        env.close()
    }

    @Test
    fun `coordinator delta push with omitUnchangedEcho clears dirty flags advances cursor and witnesses server HLC`() =
        runTest {
            val dao = env.database.dao()
            env.database.inWriteTx {
                dao.upsertEntry(
                    EntryEntity(
                        id = "echo-item-1",
                        kind = "article",
                        title = "Local Dirty Edit",
                        url = "https://example.com/echo-1",
                        createdAt = EDGE2_TS,
                        updatedAt = EDGE2_TS,
                        hlc = EDGE2_HLC,
                        isLocalDirty = true,
                    )
                )
                dao.upsertEntryState(
                    EntryStateEntity(
                        entryId = "echo-item-1",
                        inboxState = "dismissed",
                        readAt = EDGE2_TS,
                        progress = 1.0,
                        interactionUpdatedAt = EDGE2_TS,
                        updatedAt = EDGE2_TS,
                        hlc = EDGE2_HLC,
                        isLocalDirty = true,
                    )
                )
            }
            val capturedRequests = ArrayList<PeerSyncRequestDto>()
            val coordinator = buildCoordinator { req ->
                capturedRequests.add(decodePeerReq(req))
                HttpResponse(
                    statusCode = 200,
                    body =
                        """{"server_peer_id":"server","sync_seq":55,"server_hlc":"$EDGE2_HLC_NEWER","sync_timestamp":"$EDGE2_TS_NEWER","has_more":false,"reset_required":false,"active_peers":[],"entries":[],"collection_entries":[],"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":[]}""",
                )
            }
            configureServer(cursor = "50")

            coordinator.syncAndCooperativePoll(
                currentSettings = env.settings.settings.first(),
                includeCooperativePoll = false,
            )

            assertEquals(1, capturedRequests.size)
            val sent = capturedRequests.single()
            assertTrue(sent.omitUnchangedEcho)
            assertEquals(50L, sent.sinceSeq)
            assertTrue(sent.entries.any { it.id == "echo-item-1" })
            assertEquals(false, dao.getEntryById("echo-item-1")?.isLocalDirty)
            assertEquals(false, dao.getEntryStateById("echo-item-1")?.isLocalDirty)
            assertEquals("55", env.settings.settings.first().lastPeerSyncCursor)
            val localHlc = checkNotNull(dao.getLocalSyncFlag(FLAG_LOCAL_HLC))
            assertTrue(compareHlc(localHlc, EDGE2_HLC_NEWER) >= 0)
        }

    @Test
    fun `unrelated digest change after ID-dedup repair requests only remapped pair without sinceSeq 0`() =
        runTest {
            val dao = env.database.dao()
            seedManualList(EDGE2_COL_ID, listOf("alb-1", "alb-local-uuid"))
            env.database.inWriteTx {
                dao.insertEntryIdentifierIgnore(
                    EntryIdentifierEntity("musicbrainz", "mbid-edge2-1", "alb-local-uuid")
                )
            }
            val server = DedupFollowupMockServer()
            val coordinator = buildCoordinator { req -> server.handle(req) }
            configureServer(cursor = "50")

            // Sync 1: repairs remapped pair and records reconciled pair flag
            coordinator.syncAndCooperativePoll(env.settings.settings.first())
            assertEquals(listOf(50L), server.peerSinceSeqs)
            assertEquals(1, server.repairRequests.size)
            assertEquals(
                listOf(SyncMembershipRepairPairDto(EDGE2_COL_ID, "alb-server-uuid")),
                server.repairRequests.single().pairs,
            )
            assertEquals(listOf("alb-1", "alb-local-uuid"), sortedMembershipIds(EDGE2_COL_ID))
            val flagAfterSync1 = checkNotNull(dao.getLocalSyncFlag(FLAG_RECONCILED_MEMBER_PAIR))

            // Sync 2: delta adds alb-2 so server digest shifts; only alb-server-uuid is requested
            server.advanceToPhase2()
            coordinator.syncAndCooperativePoll(env.settings.settings.first())
            assertEquals(listOf(50L, 50L), server.peerSinceSeqs)
            assertEquals(2, server.repairRequests.size)
            assertEquals(
                listOf(SyncMembershipRepairPairDto(EDGE2_COL_ID, "alb-server-uuid")),
                server.repairRequests[1].pairs,
            )
            assertEquals(
                listOf("alb-1", "alb-2", "alb-local-uuid"),
                sortedMembershipIds(EDGE2_COL_ID),
            )
            val flagAfterSync2 = checkNotNull(dao.getLocalSyncFlag(FLAG_RECONCILED_MEMBER_PAIR))
            assertTrue(flagAfterSync2 != flagAfterSync1)

            // Sync 3: uppercase server digest matches stored lowercase pair and skips snapshot
            val snapshotsBeforeSync3 = server.snapshotCalls
            server.uppercasePeerDigest = true
            coordinator.syncAndCooperativePoll(env.settings.settings.first())
            assertEquals(snapshotsBeforeSync3, server.snapshotCalls)
            assertEquals(2, server.repairRequests.size)
        }

    @Test
    fun `missing pairs exceeding MAX_TARGETED_REPAIR_PAIRS bypasses repair and falls back to sinceSeq 0`() =
        runTest {
            seedManualList(EDGE2_COL_ID, emptyList())
            val totalMissing = MAX_TARGETED_REPAIR_PAIRS + 1
            val entryIds = (1..totalMissing).map { idx -> "alb-bulk-$idx" }
            val serverDigest = computeMembershipsDigest(entryIds.map { EDGE2_COL_ID to it })
            val idsJson = entryIds.joinToString(",") { "\"$it\"" }
            var repairCalls = 0
            val peerSinceSeqs = ArrayList<Long>()
            val coordinator = buildCoordinator { req ->
                when {
                    req.url.endsWith("/api/v1/sync/collection-memberships") -> {
                        HttpResponse(
                            statusCode = 200,
                            body =
                                """{"sync_seq":50,"digest":"$serverDigest","collections":[{"collection_id":"$EDGE2_COL_ID","entry_ids":[$idsJson]}]}""",
                        )
                    }
                    req.url.endsWith("/api/v1/sync/collection-memberships/repair") -> {
                        repairCalls++
                        HttpResponse(statusCode = 500, body = "must bypass repair above cap")
                    }
                    else -> {
                        peerSinceSeqs.add(decodePeerReq(req).sinceSeq)
                        HttpResponse(
                            statusCode = 200,
                            body = buildEdge2EmptyPeerSyncJson(syncSeq = 50, digest = serverDigest),
                        )
                    }
                }
            }
            configureServer(cursor = "50")

            coordinator.syncAndCooperativePoll(env.settings.settings.first())

            assertEquals(0, repairCalls)
            assertEquals(listOf(50L, 0L), peerSinceSeqs)
        }

    @Test
    fun `targeted repair HTTP 500 empty JSON and stale sync_seq abort cleanly without pruning or full pull`() =
        runTest {
            seedManualList(EDGE2_COL_ID, listOf("alb-1", "alb-local-extra"))
            val serverDigest =
                computeMembershipsDigest(
                    listOf(EDGE2_COL_ID to "alb-1", EDGE2_COL_ID to "alb-missing")
                )
            val failureResponses =
                listOf(
                    HttpResponse(statusCode = 500, body = "internal error"),
                    HttpResponse(statusCode = 200, body = "{}"),
                    HttpResponse(
                        statusCode = 200,
                        body =
                            """{"server_peer_id":"server","sync_seq":49,"server_hlc":"$EDGE2_HLC_NEWER","sync_timestamp":"$EDGE2_TS_NEWER","entries":[{"id":"alb-missing","kind":"album","title":"Stale Album","created_at":"$EDGE2_TS","hlc":"$EDGE2_HLC_NEWER"}],"collection_entries":[{"collection_id":"$EDGE2_COL_ID","entry_id":"alb-missing","added_at":"$EDGE2_TS","hlc":"$EDGE2_HLC_NEWER"}],"collection_generators":[],"tombstones":[]}""",
                    ),
                )
            var nowMs = EDGE2_BASE_CLOCK_MS
            configureServer(cursor = "50")

            for (failureResp in failureResponses) {
                assertRepairFailureAbortsCleanly(
                    serverDigest = serverDigest,
                    failureResponse = failureResp,
                    nowMs = nowMs,
                )
                nowMs += ANTI_ENTROPY_COOLDOWN_MS + 1_000L
            }
        }

    @Test
    fun `chunked pair repair persists entries remaps across chunks and never auto-draws empty generator`() =
        runTest {
            val dao = env.database.dao()
            seedManualList(EDGE2_COL_ID, listOf("alb-local-remap", "alb-stale-prune"))
            seedManualList(EDGE2_EMPTY_GEN_COL_ID, emptyList())
            env.database.inWriteTx {
                dao.insertEntryIdentifierIgnore(
                    EntryIdentifierEntity("musicbrainz", "mbid-chunk-remap", "alb-local-remap")
                )
                dao.upsertCollectionGenerator(
                    CollectionGeneratorEntity(
                        collectionId = EDGE2_EMPTY_GEN_COL_ID,
                        enabled = true,
                        currentEntryId = null,
                        drawnAt = null,
                        updatedAt = EDGE2_TS,
                        hlc = EDGE2_HLC,
                        isLocalDirty = false,
                    )
                )
            }
            val server = ChunkedPairRepairMockServer()
            val coordinator = buildCoordinator { req -> server.handle(req) }
            configureServer(cursor = "50")

            coordinator.syncAndCooperativePoll(env.settings.settings.first())

            assertEquals(listOf(50L), server.peerSinceSeqs)
            assertEquals(listOf(REPAIR_PAIR_CHUNK_SIZE, 2), server.chunkSizes)
            assertNotNull(dao.getEntryById("alb-chunk-1"))
            assertNotNull(dao.getEntryById("alb-chunk-500"))
            assertTrue(dao.hasCollectionMembership(EDGE2_COL_ID, "alb-chunk-1") > 0)
            assertTrue(dao.hasCollectionMembership(EDGE2_COL_ID, "alb-chunk-500") > 0)
            assertTrue(dao.hasCollectionMembership(EDGE2_COL_ID, "alb-local-remap") > 0)
            assertEquals(0, dao.hasCollectionMembership(EDGE2_COL_ID, "alb-stale-prune"))
            assertTrue(dao.hasCollectionMembership(EDGE2_EMPTY_GEN_COL_ID, "alb-gen-pool-1") > 0)
            val generator = checkNotNull(dao.getCollectionGenerator(EDGE2_EMPTY_GEN_COL_ID))
            assertNull(generator.currentEntryId)
            assertFalse(generator.isLocalDirty)
        }

    @Test
    fun `multi-chunk dangling generator repair defers auto-advance until final chunk`() = runTest {
        val dao = env.database.dao()
        val totalCols = REPAIR_GENERATOR_CHUNK_SIZE + 1
        val expectedPairs = seedManyDanglingGenerators(totalCols)
        val serverDigest = computeMembershipsDigest(expectedPairs)
        val snapshotCollectionsJson =
            (0 until totalCols).joinToString(",") { idx ->
                """{"collection_id":"gen-col-$idx","entry_ids":["gen-valid-$idx"]}"""
            }
        val chunkSizes = ArrayList<Int>()
        val peerSinceSeqs = ArrayList<Long>()
        var chunk2ColId: String? = null
        var chunk2GenStateBeforeChunk2: CollectionGeneratorEntity? = null
        val coordinator = buildCoordinator { req ->
            when {
                req.url.endsWith("/api/v1/sync/collection-memberships") -> {
                    HttpResponse(
                        statusCode = 200,
                        body =
                            """{"sync_seq":50,"digest":"$serverDigest","collections":[$snapshotCollectionsJson]}""",
                    )
                }
                req.url.endsWith("/api/v1/sync/collection-memberships/repair") -> {
                    val repairReq = decodeRepairReq(req)
                    chunkSizes.add(repairReq.generatorCollectionIds.size)
                    if (chunkSizes.size == 2) {
                        val targetId = repairReq.generatorCollectionIds.single()
                        chunk2ColId = targetId
                        chunk2GenStateBeforeChunk2 = dao.getCollectionGenerator(targetId)
                    }
                    HttpResponse(
                        statusCode = 200,
                        body = buildGeneratorRepairResponseJson(repairReq.generatorCollectionIds),
                    )
                }
                else -> {
                    peerSinceSeqs.add(decodePeerReq(req).sinceSeq)
                    HttpResponse(
                        statusCode = 200,
                        body = buildEdge2EmptyPeerSyncJson(syncSeq = 50, digest = serverDigest),
                    )
                }
            }
        }
        configureServer(cursor = "50")

        coordinator.syncAndCooperativePoll(env.settings.settings.first())

        assertEquals(listOf(50L), peerSinceSeqs)
        assertEquals(listOf(REPAIR_GENERATOR_CHUNK_SIZE, 1), chunkSizes)
        val targetColId = checkNotNull(chunk2ColId)
        val expectedValidId = "gen-valid-${targetColId.removePrefix("gen-col-")}"
        val beforeChunk2 = checkNotNull(chunk2GenStateBeforeChunk2)
        assertNull(beforeChunk2.currentEntryId)
        assertFalse(beforeChunk2.isLocalDirty)
        val finalChunk2Gen = checkNotNull(dao.getCollectionGenerator(targetColId))
        assertEquals(expectedValidId, finalChunk2Gen.currentEntryId)
        assertFalse(finalChunk2Gen.isLocalDirty)
    }

    @Test
    fun `backward clock jump bypasses wedged cooldown and formatSyncPageBadge handles delta overflow and null target`() =
        runTest {
            val dao = env.database.dao()
            seedManualList(EDGE2_COL_ID, listOf("alb-1", "alb-extra"))
            val serverDigest = computeMembershipsDigest(listOf(EDGE2_COL_ID to "alb-1"))
            val nowMs = EDGE2_BASE_CLOCK_MS
            env.database.inWriteTx {
                dao.upsertLocalSyncFlag(
                    LocalSyncFlagEntity(
                        FLAG_RECONCILED_MEMBER_COOLDOWN_UNTIL,
                        (nowMs + ANTI_ENTROPY_COOLDOWN_MS + 60_000L).toString(),
                    )
                )
            }
            var snapshotCalls = 0
            val coordinator =
                buildCoordinator(clockMs = { nowMs }) { req ->
                    if (req.url.endsWith("/api/v1/sync/collection-memberships")) {
                        snapshotCalls++
                        HttpResponse(
                            statusCode = 200,
                            body =
                                """{"sync_seq":50,"digest":"$serverDigest","collections":[{"collection_id":"$EDGE2_COL_ID","entry_ids":["alb-1"]}]}""",
                        )
                    } else {
                        HttpResponse(
                            statusCode = 200,
                            body = buildEdge2EmptyPeerSyncJson(syncSeq = 50, digest = serverDigest),
                        )
                    }
                }
            configureServer(cursor = "50")

            coordinator.syncAndCooperativePoll(env.settings.settings.first())
            assertEquals(1, snapshotCalls)
            assertEquals(listOf("alb-1"), sortedMembershipIds(EDGE2_COL_ID))
            assertNull(dao.getLocalSyncFlag(FLAG_RECONCILED_MEMBER_COOLDOWN_UNTIL))

            val deltaOverflow =
                SyncProgressState(
                    isActive = true,
                    phase = SyncPhase.PULLING,
                    currentPage = 2,
                    pullStartSeq = 100L,
                    currentSeq = 112L,
                    targetSeq = 108L,
                )
            assertEquals("Page 2 · 12/12", formatSyncPageBadge(deltaOverflow))
            assertEquals("Page 2", formatSyncPageBadge(deltaOverflow.copy(targetSeq = null)))
        }

    private suspend fun assertRepairFailureAbortsCleanly(
        serverDigest: String,
        failureResponse: HttpResponse,
        nowMs: Long,
    ) {
        val dao = env.database.dao()
        val peerSinceSeqs = ArrayList<Long>()
        val coordinator =
            buildCoordinator(clockMs = { nowMs }) { req ->
                when {
                    req.url.endsWith("/api/v1/sync/collection-memberships") -> {
                        HttpResponse(
                            statusCode = 200,
                            body =
                                """{"sync_seq":50,"digest":"$serverDigest","collections":[{"collection_id":"$EDGE2_COL_ID","entry_ids":["alb-1","alb-missing"]}]}""",
                        )
                    }
                    req.url.endsWith("/api/v1/sync/collection-memberships/repair") -> {
                        failureResponse
                    }
                    else -> {
                        peerSinceSeqs.add(decodePeerReq(req).sinceSeq)
                        HttpResponse(
                            statusCode = 200,
                            body = buildEdge2EmptyPeerSyncJson(syncSeq = 50, digest = serverDigest),
                        )
                    }
                }
            }

        coordinator.syncAndCooperativePoll(env.settings.settings.first())

        assertEquals(listOf(50L), peerSinceSeqs)
        assertEquals(listOf("alb-1", "alb-local-extra"), sortedMembershipIds(EDGE2_COL_ID))
        assertNull(dao.getEntryById("alb-missing"))
        assertNull(dao.getLocalSyncFlag(FLAG_RECONCILED_MEMBER_PAIR))
        assertEquals(
            (nowMs + ANTI_ENTROPY_COOLDOWN_MS).toString(),
            dao.getLocalSyncFlag(FLAG_RECONCILED_MEMBER_COOLDOWN_UNTIL),
        )
    }

    private suspend fun seedManyDanglingGenerators(totalCols: Int): List<Pair<String, String>> {
        env.repository.catalog.ensureSystemSeeded()
        val dao = env.database.dao()
        val expectedPairs = ArrayList<Pair<String, String>>(totalCols)
        env.database.inWriteTx {
            for (idx in 0 until totalCols) {
                val colId = "gen-col-$idx"
                val validId = "gen-valid-$idx"
                val staleId = "gen-stale-$idx"
                expectedPairs.add(colId to validId)
                dao.upsertEntry(
                    EntryEntity(
                        id = colId,
                        kind = "collection",
                        title = "List $idx",
                        createdAt = EDGE2_TS,
                        updatedAt = EDGE2_TS,
                        hlc = EDGE2_HLC,
                    )
                )
                dao.upsertCollectionSpec(CollectionSpecEntity(collectionId = colId, role = "list"))
                for (entryId in listOf(validId, staleId)) {
                    dao.upsertEntry(
                        EntryEntity(
                            id = entryId,
                            kind = "album",
                            title = "Album $entryId",
                            createdAt = EDGE2_TS,
                            updatedAt = EDGE2_TS,
                            hlc = EDGE2_HLC,
                        )
                    )
                    dao.upsertCollectionEntry(
                        CollectionEntryEntity(
                            collectionId = colId,
                            entryId = entryId,
                            addedAt = EDGE2_TS,
                            hlc = EDGE2_HLC,
                        )
                    )
                }
                dao.upsertCollectionGenerator(
                    CollectionGeneratorEntity(
                        collectionId = colId,
                        enabled = true,
                        currentEntryId = staleId,
                        drawnAt = EDGE2_TS,
                        updatedAt = EDGE2_TS,
                        hlc = EDGE2_HLC,
                        isLocalDirty = false,
                    )
                )
            }
        }
        return expectedPairs
    }

    private suspend fun seedManualList(colId: String, albumIds: List<String>) {
        env.repository.catalog.ensureSystemSeeded()
        val dao = env.database.dao()
        env.database.inWriteTx {
            dao.upsertEntry(
                EntryEntity(
                    id = colId,
                    kind = "collection",
                    title = "Edge2 Manual List",
                    createdAt = EDGE2_TS,
                    updatedAt = EDGE2_TS,
                    hlc = EDGE2_HLC,
                )
            )
            dao.upsertCollectionSpec(CollectionSpecEntity(collectionId = colId, role = "list"))
            for (albumId in albumIds) {
                dao.upsertEntry(
                    EntryEntity(
                        id = albumId,
                        kind = "album",
                        title = "Album $albumId",
                        createdAt = EDGE2_TS,
                        updatedAt = EDGE2_TS,
                        hlc = EDGE2_HLC,
                    )
                )
                dao.upsertCollectionEntry(
                    CollectionEntryEntity(
                        collectionId = colId,
                        entryId = albumId,
                        addedAt = EDGE2_TS,
                        hlc = EDGE2_HLC,
                    )
                )
            }
        }
    }

    private suspend fun sortedMembershipIds(colId: String): List<String> {
        val rows = env.database.dao().getCollectionMemberships(colId)
        return rows.map { it.entryId }.sorted()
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
                serverUrl = EDGE2_SERVER_URL,
                bearerToken = EDGE2_TOKEN,
                lastPeerSyncCursor = cursor,
            )
        }
    }
}

private fun decodePeerReq(req: HttpRequest): PeerSyncRequestDto =
    rocheJson.decodeFromString(PeerSyncRequestDto.serializer(), req.body.orEmpty())

private fun decodeRepairReq(req: HttpRequest): SyncMembershipRepairRequestDto =
    rocheJson.decodeFromString(SyncMembershipRepairRequestDto.serializer(), req.body.orEmpty())

private fun buildEdge2EmptyPeerSyncJson(syncSeq: Long, digest: String?): String {
    val digestField = digest?.let { ""","collection_memberships_digest":"$it"""" }.orEmpty()
    return """{"server_peer_id":"server","sync_seq":$syncSeq,"server_hlc":"$EDGE2_HLC","sync_timestamp":"$EDGE2_TS","has_more":false,"reset_required":false,"active_peers":[],"entries":[],"collection_entries":[],"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":[]$digestField}"""
}

private fun buildGeneratorRepairResponseJson(collectionIds: List<String>): String {
    val gensJson =
        collectionIds.joinToString(",") { colId ->
            val idx = colId.removePrefix("gen-col-")
            """{"collection_id":"$colId","enabled":true,"current_entry_id":"gen-valid-$idx","drawn_at":"$EDGE2_TS_NEWER","updated_at":"$EDGE2_TS_NEWER","hlc":"$EDGE2_HLC_NEWER"}"""
        }
    return """{"server_peer_id":"server","sync_seq":50,"server_hlc":"$EDGE2_HLC_NEWER","sync_timestamp":"$EDGE2_TS_NEWER","entries":[],"collection_entries":[],"collection_generators":[$gensJson],"tombstones":[]}"""
}

private class DedupFollowupMockServer {
    private val digestPhase1 =
        computeMembershipsDigest(listOf(EDGE2_COL_ID to "alb-1", EDGE2_COL_ID to "alb-server-uuid"))
    private val digestPhase2 =
        computeMembershipsDigest(
            listOf(
                EDGE2_COL_ID to "alb-1",
                EDGE2_COL_ID to "alb-server-uuid",
                EDGE2_COL_ID to "alb-2",
            )
        )
    private var phase = 1
    private var deliveredAlb2 = false
    var uppercasePeerDigest = false
    var snapshotCalls = 0
    val peerSinceSeqs = ArrayList<Long>()
    val repairRequests = ArrayList<SyncMembershipRepairRequestDto>()

    fun advanceToPhase2() {
        phase = 2
    }

    fun handle(req: HttpRequest): HttpResponse =
        when {
            req.url.endsWith("/api/v1/sync/collection-memberships") -> {
                handleSnapshot()
            }
            req.url.endsWith("/api/v1/sync/collection-memberships/repair") -> {
                repairRequests.add(decodeRepairReq(req))
                val seq = if (phase == 1) 50L else 51L
                HttpResponse(
                    statusCode = 200,
                    body =
                        """{"server_peer_id":"server","sync_seq":$seq,"server_hlc":"$EDGE2_HLC_NEWER","sync_timestamp":"$EDGE2_TS_NEWER","entries":[{"id":"alb-server-uuid","kind":"album","title":"Album alb-local-uuid","identifiers":[{"scheme":"musicbrainz","value":"mbid-edge2-1"}],"created_at":"$EDGE2_TS","hlc":"$EDGE2_HLC_NEWER"}],"collection_entries":[{"collection_id":"$EDGE2_COL_ID","entry_id":"alb-server-uuid","added_at":"$EDGE2_TS","hlc":"$EDGE2_HLC_NEWER"}],"collection_generators":[],"tombstones":[]}""",
                )
            }
            else -> {
                handlePeerSync(req)
            }
        }

    private fun handleSnapshot(): HttpResponse {
        snapshotCalls++
        val digest = if (phase == 1) digestPhase1 else digestPhase2
        val ids =
            if (phase == 1) {
                """"alb-1","alb-server-uuid""""
            } else {
                """"alb-1","alb-server-uuid","alb-2""""
            }
        val seq = if (phase == 1) 50L else 51L
        return HttpResponse(
            statusCode = 200,
            body =
                """{"sync_seq":$seq,"digest":"$digest","collections":[{"collection_id":"$EDGE2_COL_ID","entry_ids":[$ids]}]}""",
        )
    }

    private fun handlePeerSync(req: HttpRequest): HttpResponse {
        peerSinceSeqs.add(decodePeerReq(req).sinceSeq)
        val rawDigest = if (phase == 1) digestPhase1 else digestPhase2
        val wireDigest = if (uppercasePeerDigest) rawDigest.uppercase(Locale.ROOT) else rawDigest
        return if (phase == 2 && !deliveredAlb2) {
            deliveredAlb2 = true
            HttpResponse(
                statusCode = 200,
                body =
                    """{"server_peer_id":"server","sync_seq":51,"server_hlc":"$EDGE2_HLC_NEWER","sync_timestamp":"$EDGE2_TS_NEWER","has_more":false,"reset_required":false,"active_peers":[],"entries":[{"id":"alb-2","kind":"album","title":"Album 2","created_at":"$EDGE2_TS","hlc":"$EDGE2_HLC_NEWER"}],"collection_entries":[{"collection_id":"$EDGE2_COL_ID","entry_id":"alb-2","added_at":"$EDGE2_TS","hlc":"$EDGE2_HLC_NEWER"}],"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":[],"collection_memberships_digest":"$wireDigest"}""",
            )
        } else {
            val seq = if (phase == 1) 50L else 51L
            HttpResponse(
                statusCode = 200,
                body = buildEdge2EmptyPeerSyncJson(syncSeq = seq, digest = wireDigest),
            )
        }
    }
}

private class ChunkedPairRepairMockServer {
    private val chunkEntryIds = (1..REPAIR_PAIR_CHUNK_SIZE).map { idx -> "alb-chunk-$idx" }
    private val mainColIds = chunkEntryIds + "alb-server-remap"
    private val serverDigest =
        computeMembershipsDigest(
            listOf(EDGE2_EMPTY_GEN_COL_ID to "alb-gen-pool-1") +
                mainColIds.map { id -> EDGE2_COL_ID to id }
        )
    private val mainIdsJson = mainColIds.joinToString(",") { "\"$it\"" }
    val chunkSizes = ArrayList<Int>()
    val peerSinceSeqs = ArrayList<Long>()

    fun handle(req: HttpRequest): HttpResponse =
        when {
            req.url.endsWith("/api/v1/sync/collection-memberships") -> {
                HttpResponse(
                    statusCode = 200,
                    body =
                        """{"sync_seq":50,"digest":"$serverDigest","collections":[{"collection_id":"$EDGE2_EMPTY_GEN_COL_ID","entry_ids":["alb-gen-pool-1"]},{"collection_id":"$EDGE2_COL_ID","entry_ids":[$mainIdsJson]}]}""",
                )
            }
            req.url.endsWith("/api/v1/sync/collection-memberships/repair") -> {
                handleRepair(decodeRepairReq(req))
            }
            else -> {
                peerSinceSeqs.add(decodePeerReq(req).sinceSeq)
                HttpResponse(
                    statusCode = 200,
                    body = buildEdge2EmptyPeerSyncJson(syncSeq = 50, digest = serverDigest),
                )
            }
        }

    private fun handleRepair(req: SyncMembershipRepairRequestDto): HttpResponse {
        chunkSizes.add(req.pairs.size)
        val entriesJson =
            req.pairs
                .map { it.entryId }
                .distinct()
                .joinToString(",") { id ->
                    if (id == "alb-server-remap") {
                        """{"id":"$id","kind":"album","title":"Album alb-local-remap","identifiers":[{"scheme":"musicbrainz","value":"mbid-chunk-remap"}],"created_at":"$EDGE2_TS","hlc":"$EDGE2_HLC_NEWER"}"""
                    } else {
                        """{"id":"$id","kind":"album","title":"Album $id","created_at":"$EDGE2_TS","hlc":"$EDGE2_HLC_NEWER"}"""
                    }
                }
        val membershipsJson =
            req.pairs.joinToString(",") { pair ->
                """{"collection_id":"${pair.collectionId}","entry_id":"${pair.entryId}","added_at":"$EDGE2_TS","hlc":"$EDGE2_HLC_NEWER"}"""
            }
        return HttpResponse(
            statusCode = 200,
            body =
                """{"server_peer_id":"server","sync_seq":50,"server_hlc":"$EDGE2_HLC_NEWER","sync_timestamp":"$EDGE2_TS_NEWER","entries":[$entriesJson],"collection_entries":[$membershipsJson],"collection_generators":[],"tombstones":[]}""",
        )
    }
}
