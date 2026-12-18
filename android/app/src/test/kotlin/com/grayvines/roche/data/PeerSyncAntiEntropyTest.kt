package com.grayvines.roche.data

import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.LOCAL_PDF_SCHEME
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.PeerSyncRequestDto
import com.grayvines.roche.data.remote.rocheJson
import com.grayvines.roche.data.sync.PeerSyncCoordinator
import com.grayvines.roche.data.sync.computeMembershipsDigest
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

private const val TEST_TS = "2026-12-10T10:00:00Z"
private const val TEST_HLC = "001796810400000-0000-server"
private const val TEST_ALBUMS_COL_ID = "1001-albums-col"

class PeerSyncAntiEntropyTest {
    @TempDir lateinit var tempDir: File

    private lateinit var env: TestRocheEnv

    @BeforeEach
    fun setUp() {
        env = TestRocheEnv(tempDir, "peer_sync_anti_entropy_test.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        env.close()
    }

    @Test
    fun `computeMembershipsDigest matches Rust cross-stack golden vectors`() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            computeMembershipsDigest(emptyList()),
        )
        assertEquals(
            "ef8a21591a30d190f2fe54f0fb20ced13da3b0a9bf8eb4fbfd8a2a6e08e50b4a",
            computeMembershipsDigest(
                listOf("col-a" to "entry-1", "col-a" to "entry-2", "col-b" to "entry-3")
            ),
        )
    }

    @Test
    fun `matching digest on normal idle sync skips snapshot fetch`() = runTest {
        seedAlbumsList(listOf("alb-1", "alb-2"))
        val expectedDigest =
            computeMembershipsDigest(
                listOf(TEST_ALBUMS_COL_ID to "alb-1", TEST_ALBUMS_COL_ID to "alb-2")
            )
        var snapshotCalls = 0
        val coordinator = buildCoordinator { req ->
            if (req.url.endsWith("/api/v1/sync/collection-memberships")) {
                snapshotCalls++
                HttpResponse(statusCode = 500, body = "should not be called")
            } else {
                HttpResponse(
                    statusCode = 200,
                    body = emptyPeerSyncResponseJson(syncSeq = 50, digest = expectedDigest),
                )
            }
        }
        configureServer(cursor = "50")

        coordinator.syncAndCooperativePoll(env.settings.settings.first())

        assertEquals(0, snapshotCalls)
        assertEquals(2, manualTotalCount(TEST_ALBUMS_COL_ID))
    }

    @Test
    fun `stale extra membership self-heals on normal idle sync and preserves local PDFs`() =
        runTest {
            seedAlbumsList(listOf("alb-1", "alb-2", "alb-stale"))
            // Add a local-only PDF in Want to Read (even with isLocalDirty = true, since
            // local-only PDFs are never pushed to the server).
            seedLocalOnlyPdfInWantToRead(pdfId = "local-pdf-1")

            val serverDigest =
                computeMembershipsDigest(
                    listOf(TEST_ALBUMS_COL_ID to "alb-1", TEST_ALBUMS_COL_ID to "alb-2")
                )
            var snapshotCalls = 0
            val coordinator = buildCoordinator { req ->
                if (req.url.endsWith("/api/v1/sync/collection-memberships")) {
                    snapshotCalls++
                    HttpResponse(
                        statusCode = 200,
                        body =
                            """{"sync_seq":50,"digest":"$serverDigest","collections":[{"collection_id":"$TEST_ALBUMS_COL_ID","entry_ids":["alb-1","alb-2"]}]}""",
                    )
                } else {
                    HttpResponse(
                        statusCode = 200,
                        body = emptyPeerSyncResponseJson(syncSeq = 50, digest = serverDigest),
                    )
                }
            }
            configureServer(cursor = "50")

            coordinator.syncAndCooperativePoll(env.settings.settings.first())

            assertEquals(1, snapshotCalls)
            assertEquals(2, manualTotalCount(TEST_ALBUMS_COL_ID))
            val remainingIds =
                env.database.dao().getCollectionMemberships(TEST_ALBUMS_COL_ID).map { it.entryId }
            assertEquals(listOf("alb-1", "alb-2"), remainingIds.sorted())
            assertTrue(
                env.database
                    .dao()
                    .hasCollectionMembership(WANT_TO_READ_COLLECTION_ID, "local-pdf-1") > 0,
                "local-only PDF membership must never be pruned by anti-entropy reconciliation",
            )
        }

    @Test
    fun `missing server membership triggers single pull-only resync without re-pushing clean rows`() =
        runTest {
            seedAlbumsList(listOf("alb-1"))
            val serverDigest =
                computeMembershipsDigest(
                    listOf(TEST_ALBUMS_COL_ID to "alb-1", TEST_ALBUMS_COL_ID to "alb-2")
                )
            val peerSyncRequests = ArrayList<PeerSyncRequestDto>()
            var snapshotCalls = 0
            val resyncHlc = HlcTimestamp.create(1_796_810_500_000L, 0, "server").encode()
            val coordinator = buildCoordinator { req ->
                when {
                    req.url.endsWith("/api/v1/sync/collection-memberships") -> {
                        snapshotCalls++
                        HttpResponse(
                            statusCode = 200,
                            body =
                                """{"sync_seq":50,"digest":"$serverDigest","collections":[{"collection_id":"$TEST_ALBUMS_COL_ID","entry_ids":["alb-1","alb-2"]}]}""",
                        )
                    }
                    req.url.endsWith("/api/v1/sync/collection-memberships/repair") -> {
                        HttpResponse(statusCode = 404, body = "")
                    }
                    else -> {
                        val parsed =
                            rocheJson.decodeFromString(
                                PeerSyncRequestDto.serializer(),
                                req.body.orEmpty(),
                            )
                        peerSyncRequests.add(parsed)
                        if (parsed.sinceSeq == 0L) {
                            HttpResponse(
                                statusCode = 200,
                                body =
                                    """{"server_peer_id":"server","sync_seq":50,"server_hlc":"$resyncHlc","sync_timestamp":"$TEST_TS","has_more":false,"reset_required":false,"active_peers":[],"entries":[{"id":"alb-2","kind":"album","title":"Album 2","created_at":"$TEST_TS","hlc":"$resyncHlc"}],"collection_entries":[{"collection_id":"$TEST_ALBUMS_COL_ID","entry_id":"alb-2","added_at":"$TEST_TS","hlc":"$resyncHlc"}],"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":[],"collection_memberships_digest":"$serverDigest"}""",
                            )
                        } else {
                            HttpResponse(
                                statusCode = 200,
                                body =
                                    emptyPeerSyncResponseJson(syncSeq = 50, digest = serverDigest),
                            )
                        }
                    }
                }
            }
            configureServer(cursor = "50")

            coordinator.syncAndCooperativePoll(env.settings.settings.first())

            assertEquals(1, snapshotCalls)
            assertEquals(listOf(50L, 0L), peerSyncRequests.map { it.sinceSeq })
            assertTrue(
                peerSyncRequests[1].collectionEntries.isEmpty(),
                "pull-only reconciliation resync must use isResetRetry=true and not re-push clean rows",
            )
            assertEquals(2, manualTotalCount(TEST_ALBUMS_COL_ID))
        }

    @Test
    fun `older server without digest or 404 snapshot endpoint degrades gracefully`() = runTest {
        seedAlbumsList(listOf("alb-1"))
        var snapshotCalls = 0
        val coordinator = buildCoordinator { req ->
            if (req.url.endsWith("/api/v1/sync/collection-memberships")) {
                snapshotCalls++
                HttpResponse(statusCode = 404, body = "")
            } else {
                HttpResponse(
                    statusCode = 200,
                    body = emptyPeerSyncResponseJson(syncSeq = 50, digest = null),
                )
            }
        }
        configureServer(cursor = "50")

        coordinator.syncAndCooperativePoll(env.settings.settings.first())
        assertEquals(0, snapshotCalls)
        assertEquals(1, manualTotalCount(TEST_ALBUMS_COL_ID))

        // Even when digest mismatches, a 404 from snapshot endpoint leaves local state intact
        val mismatchCoordinator = buildCoordinator { req ->
            if (req.url.endsWith("/api/v1/sync/collection-memberships")) {
                snapshotCalls++
                HttpResponse(statusCode = 404, body = "")
            } else {
                HttpResponse(
                    statusCode = 200,
                    body = emptyPeerSyncResponseJson(syncSeq = 50, digest = "0".repeat(64)),
                )
            }
        }
        mismatchCoordinator.syncAndCooperativePoll(env.settings.settings.first())
        assertEquals(1, snapshotCalls)
        assertEquals(1, manualTotalCount(TEST_ALBUMS_COL_ID))
    }

    @Test
    fun `dirty local membership is never pruned during anti-entropy check`() = runTest {
        seedAlbumsList(listOf("alb-1"))
        seedDirtyAlbumMembership(albumId = "alb-local-dirty", hlc = TEST_HLC)
        val serverDigest = computeMembershipsDigest(listOf(TEST_ALBUMS_COL_ID to "alb-1"))
        var snapshotCalls = 0
        val coordinator = buildCoordinator { req ->
            if (req.url.endsWith("/api/v1/sync/collection-memberships")) {
                snapshotCalls++
                HttpResponse(
                    statusCode = 200,
                    body =
                        """{"sync_seq":50,"digest":"$serverDigest","collections":[{"collection_id":"$TEST_ALBUMS_COL_ID","entry_ids":["alb-1"]}]}""",
                )
            } else {
                seedDirtyAlbumMembership(
                    albumId = "alb-local-dirty",
                    hlc = "001796810900000-0000-android",
                )
                HttpResponse(
                    statusCode = 200,
                    body = emptyPeerSyncResponseJson(syncSeq = 50, digest = serverDigest),
                )
            }
        }
        configureServer(cursor = "50")

        coordinator.syncAndCooperativePoll(env.settings.settings.first())

        assertEquals(0, snapshotCalls)
        assertFalse(
            env.database.dao().getCollectionEntry(TEST_ALBUMS_COL_ID, "alb-local-dirty") == null,
            "dirty local membership must not be deleted",
        )
    }

    private suspend fun seedDirtyAlbumMembership(albumId: String, hlc: String) {
        val dao = env.database.dao()
        env.database.inWriteTx {
            dao.upsertEntry(
                EntryEntity(
                    id = albumId,
                    kind = "album",
                    title = "Local Dirty Album",
                    createdAt = TEST_TS,
                    updatedAt = TEST_TS,
                    hlc = hlc,
                    isLocalDirty = false,
                )
            )
            dao.upsertCollectionEntry(
                CollectionEntryEntity(
                    collectionId = TEST_ALBUMS_COL_ID,
                    entryId = albumId,
                    addedAt = TEST_TS,
                    hlc = hlc,
                    isLocalDirty = true,
                )
            )
        }
    }

    private suspend fun seedAlbumsList(albumIds: List<String>) {
        env.repository.catalog.ensureSystemSeeded()
        val dao = env.database.dao()
        env.database.inWriteTx {
            dao.upsertEntry(
                EntryEntity(
                    id = TEST_ALBUMS_COL_ID,
                    kind = "collection",
                    title = "1001 Albums",
                    createdAt = TEST_TS,
                    updatedAt = TEST_TS,
                    hlc = TEST_HLC,
                    isLocalDirty = false,
                )
            )
            dao.upsertCollectionSpec(
                CollectionSpecEntity(
                    collectionId = TEST_ALBUMS_COL_ID,
                    slug = "1001-albums",
                    role = "list",
                )
            )
            for (albumId in albumIds) {
                dao.upsertEntry(
                    EntryEntity(
                        id = albumId,
                        kind = "album",
                        title = "Album $albumId",
                        createdAt = TEST_TS,
                        updatedAt = TEST_TS,
                        hlc = TEST_HLC,
                        isLocalDirty = false,
                    )
                )
                dao.upsertCollectionEntry(
                    CollectionEntryEntity(
                        collectionId = TEST_ALBUMS_COL_ID,
                        entryId = albumId,
                        addedAt = TEST_TS,
                        hlc = TEST_HLC,
                        isLocalDirty = false,
                    )
                )
            }
            // Also seed Starred clean so system collections don't interfere
            dao.deleteCollectionEntry(STARRED_COLLECTION_ID, "nonexistent")
        }
    }

    private suspend fun seedLocalOnlyPdfInWantToRead(pdfId: String) {
        val dao = env.database.dao()
        env.database.inWriteTx {
            dao.upsertEntry(
                EntryEntity(
                    id = pdfId,
                    kind = "article",
                    title = "Local PDF",
                    url = "${LOCAL_PDF_SCHEME}$pdfId.pdf",
                    createdAt = TEST_TS,
                    updatedAt = TEST_TS,
                    hlc = TEST_HLC,
                    isLocalDirty = true,
                )
            )
            dao.upsertCollectionEntry(
                CollectionEntryEntity(
                    collectionId = WANT_TO_READ_COLLECTION_ID,
                    entryId = pdfId,
                    addedAt = TEST_TS,
                    hlc = TEST_HLC,
                    isLocalDirty = true,
                )
            )
        }
    }

    private suspend fun manualTotalCount(collectionId: String): Int {
        val row =
            env.database.dao().getManualCollectionAggregates().firstOrNull {
                it.collectionId == collectionId
            }
        return row?.totalCount ?: 0
    }

    private fun buildCoordinator(
        handler: suspend (com.grayvines.roche.data.remote.HttpRequest) -> HttpResponse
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

    private suspend fun configureServer(cursor: String) {
        env.settings.update {
            it.copy(
                serverUrl = "https://roche.tailnet.ts.net",
                bearerToken = "test-device-token",
                lastPeerSyncCursor = cursor,
            )
        }
    }

    private fun emptyPeerSyncResponseJson(syncSeq: Long, digest: String?): String {
        val digestField = digest?.let { ""","collection_memberships_digest":"$it"""" }.orEmpty()
        return """{"server_peer_id":"server","sync_seq":$syncSeq,"server_hlc":"$TEST_HLC","sync_timestamp":"$TEST_TS","has_more":false,"reset_required":false,"active_peers":[],"entries":[],"collection_entries":[],"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":[]$digestField}"""
    }
}
