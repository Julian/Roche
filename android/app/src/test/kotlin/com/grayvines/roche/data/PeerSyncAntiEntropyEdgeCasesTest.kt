package com.grayvines.roche.data

import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ENTRY
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionGeneratorEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.remote.HttpRequest
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.PeerSyncRequestDto
import com.grayvines.roche.data.remote.rocheJson
import com.grayvines.roche.data.sync.FLAG_RECONCILED_MEMBER_PAIR
import com.grayvines.roche.data.sync.PeerSyncCoordinator
import com.grayvines.roche.data.sync.computeMembershipsDigest
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

private const val EDGE_TS = "2026-12-10T10:00:00Z"
private const val EDGE_HLC = "001796810400000-0000-server"
private const val EDGE_COL_ID = "1001-albums-edge"

class PeerSyncAntiEntropyEdgeCasesTest {
    @TempDir lateinit var tempDir: File

    private lateinit var env: TestRocheEnv

    @BeforeEach
    fun setUp() {
        env = TestRocheEnv(tempDir, "peer_sync_anti_entropy_edge_test.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        env.close()
    }

    @Test
    fun `truncated, tampered, and stale snapshots never delete local memberships`() = runTest {
        seedManualList(listOf("alb-1", "alb-2"))
        val badDigest = "a".repeat(64)
        val badPayloads =
            listOf(
                """{}""",
                """{"sync_seq":50}""",
                """{"sync_seq":50,"digest":"$badDigest","collections":[]}""",
                """{"sync_seq":10,"digest":"${computeMembershipsDigest(emptyList())}","collections":[]}""",
            )
        configureServer(cursor = "50")
        for (payload in badPayloads) {
            val coordinator = buildCoordinator { req ->
                if (req.url.endsWith("/api/v1/sync/collection-memberships")) {
                    HttpResponse(statusCode = 200, body = payload)
                } else {
                    HttpResponse(
                        statusCode = 200,
                        body = emptyPeerSyncJson(syncSeq = 50, digest = badDigest),
                    )
                }
            }
            coordinator.syncAndCooperativePoll(env.settings.settings.first())
            assertEquals(2, manualTotalCount(EDGE_COL_ID))
        }
    }

    @Test
    fun `local PDFs and UP_NEXT system entries are excluded from digest while catalog credentialed URLs match server`() =
        runTest {
            seedManualList(listOf("alb-1"))
            seedCredentialedAndUpNextRows()
            val expectedDigest =
                computeMembershipsDigest(
                    listOf(EDGE_COL_ID to "alb-1", WANT_TO_READ_COLLECTION_ID to "cred-item")
                )
            var snapshotCalls = 0
            val coordinator = buildCoordinator { req ->
                if (req.url.endsWith("/api/v1/sync/collection-memberships")) {
                    snapshotCalls++
                    HttpResponse(statusCode = 500, body = "must not fetch")
                } else {
                    HttpResponse(
                        statusCode = 200,
                        body = emptyPeerSyncJson(syncSeq = 50, digest = expectedDigest),
                    )
                }
            }
            configureServer(cursor = "50")

            coordinator.syncAndCooperativePoll(env.settings.settings.first())

            assertEquals(0, snapshotCalls)
            val dao = env.database.dao()
            assertTrue(dao.hasCollectionMembership(WANT_TO_READ_COLLECTION_ID, "cred-item") > 0)
            assertTrue(
                dao.hasCollectionMembership(WANT_TO_READ_COLLECTION_ID, "local-pdf-item") > 0
            )
            assertTrue(dao.hasCollectionMembership(UP_NEXT_COLLECTION_ID, "upnext-item") > 0)
        }

    @Test
    fun `backup restore reset_required skips anti-entropy and preserves post-backup memberships`() =
        runTest {
            seedManualList(listOf("alb-1", "alb-post-backup"))
            val backupDigest = computeMembershipsDigest(listOf(EDGE_COL_ID to "alb-1"))
            var snapshotCalls = 0
            var syncRound = 0
            val coordinator = buildCoordinator { req ->
                if (req.url.endsWith("/api/v1/sync/collection-memberships")) {
                    snapshotCalls++
                    HttpResponse(statusCode = 500, body = "must not reconcile on reset cycle")
                } else {
                    syncRound++
                    if (syncRound == 1) {
                        HttpResponse(
                            statusCode = 200,
                            body =
                                """{"server_peer_id":"server","sync_seq":20,"server_hlc":"$EDGE_HLC","sync_timestamp":"$EDGE_TS","has_more":false,"reset_required":true,"active_peers":[],"entries":[],"collection_entries":[],"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":[]}""",
                        )
                    } else {
                        HttpResponse(
                            statusCode = 200,
                            body = emptyPeerSyncJson(syncSeq = 20, digest = backupDigest),
                        )
                    }
                }
            }
            configureServer(cursor = "80")

            coordinator.syncAndCooperativePoll(env.settings.settings.first())

            assertEquals(0, snapshotCalls)
            assertEquals(2, manualTotalCount(EDGE_COL_ID))
        }

    @Test
    fun `remapped duplicate UUID preserves local membership and does not loop on next sync`() =
        runTest {
            seedManualList(listOf("alb-local-uuid"))
            env.database.inWriteTx {
                env.database
                    .dao()
                    .insertEntryIdentifierIgnore(
                        EntryIdentifierEntity("musicbrainz", "mbid-123", "alb-local-uuid")
                    )
            }
            val serverDigest = computeMembershipsDigest(listOf(EDGE_COL_ID to "alb-server-uuid"))
            val nextHlc = HlcTimestamp.create(1_796_810_600_000L, 0, "server").encode()
            var snapshotCalls = 0
            val coordinator = buildCoordinator { req ->
                when {
                    req.url.endsWith("/api/v1/sync/collection-memberships") -> {
                        snapshotCalls++
                        HttpResponse(
                            statusCode = 200,
                            body =
                                """{"sync_seq":50,"digest":"$serverDigest","collections":[{"collection_id":"$EDGE_COL_ID","entry_ids":["alb-server-uuid"]}]}""",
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
                        if (parsed.sinceSeq == 0L) {
                            HttpResponse(
                                statusCode = 200,
                                body =
                                    """{"server_peer_id":"server","sync_seq":50,"server_hlc":"$nextHlc","sync_timestamp":"$EDGE_TS","has_more":false,"reset_required":false,"active_peers":[],"entries":[{"id":"alb-server-uuid","kind":"album","title":"Album alb-local-uuid","identifiers":[{"scheme":"musicbrainz","value":"mbid-123"}],"created_at":"$EDGE_TS","hlc":"$nextHlc"}],"collection_entries":[{"collection_id":"$EDGE_COL_ID","entry_id":"alb-server-uuid","added_at":"$EDGE_TS","hlc":"$nextHlc"}],"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":[],"collection_memberships_digest":"$serverDigest"}""",
                            )
                        } else {
                            HttpResponse(
                                statusCode = 200,
                                body = emptyPeerSyncJson(syncSeq = 50, digest = serverDigest),
                            )
                        }
                    }
                }
            }
            configureServer(cursor = "50")

            coordinator.syncAndCooperativePoll(env.settings.settings.first())
            assertEquals(1, snapshotCalls)
            assertEquals(1, manualTotalCount(EDGE_COL_ID))
            assertTrue(
                env.database.dao().hasCollectionMembership(EDGE_COL_ID, "alb-local-uuid") > 0
            )
            assertTrue(env.database.dao().getLocalSyncFlag(FLAG_RECONCILED_MEMBER_PAIR) != null)

            // Second normal sync with unchanged digests must NOT refetch snapshot or resync
            coordinator.syncAndCooperativePoll(env.settings.settings.first())
            assertEquals(1, snapshotCalls)
            assertEquals(1, manualTotalCount(EDGE_COL_ID))
        }

    @Test
    fun `pruning dangling generator currentEntryId clears draw, bumps stamp, and refreshes generator`() =
        runTest {
            seedManualList(listOf("alb-1", "alb-stale"))
            env.database.inWriteTx {
                env.database
                    .dao()
                    .upsertCollectionGenerator(
                        CollectionGeneratorEntity(
                            collectionId = EDGE_COL_ID,
                            enabled = true,
                            currentEntryId = "alb-stale",
                            drawnAt = EDGE_TS,
                            updatedAt = EDGE_TS,
                            hlc = EDGE_HLC,
                            isLocalDirty = false,
                        )
                    )
            }
            val stampBefore = env.database.dao().getCatalogStamp().membersStamp
            val serverDigest = computeMembershipsDigest(listOf(EDGE_COL_ID to "alb-1"))
            val nextHlc = HlcTimestamp.create(1_796_810_700_000L, 0, "server").encode()
            val seenSinceSeqs = ArrayList<Long>()
            val coordinator = buildCoordinator { req ->
                when {
                    req.url.endsWith("/api/v1/sync/collection-memberships") -> {
                        HttpResponse(
                            statusCode = 200,
                            body =
                                """{"sync_seq":50,"digest":"$serverDigest","collections":[{"collection_id":"$EDGE_COL_ID","entry_ids":["alb-1"]}]}""",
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
                        seenSinceSeqs.add(parsed.sinceSeq)
                        if (parsed.sinceSeq == 0L) {
                            HttpResponse(
                                statusCode = 200,
                                body =
                                    """{"server_peer_id":"server","sync_seq":50,"server_hlc":"$nextHlc","sync_timestamp":"$EDGE_TS","has_more":false,"reset_required":false,"active_peers":[],"entries":[],"collection_entries":[],"collection_generators":[{"collection_id":"$EDGE_COL_ID","enabled":true,"current_entry_id":"alb-1","drawn_at":"$EDGE_TS","updated_at":"$EDGE_TS","hlc":"$nextHlc"}],"consumption_log":[],"comparisons":[],"tombstones":[],"collection_memberships_digest":"$serverDigest"}""",
                            )
                        } else {
                            HttpResponse(
                                statusCode = 200,
                                body = emptyPeerSyncJson(syncSeq = 50, digest = serverDigest),
                            )
                        }
                    }
                }
            }
            configureServer(cursor = "50")

            coordinator.syncAndCooperativePoll(env.settings.settings.first())

            assertEquals(1, manualTotalCount(EDGE_COL_ID))
            assertTrue(env.database.dao().getCatalogStamp().membersStamp > stampBefore)
            assertEquals(listOf(50L, 0L), seenSinceSeqs)
            assertEquals(
                "alb-1",
                env.database.dao().getCollectionGenerator(EDGE_COL_ID)?.currentEntryId,
            )
            assertNull(env.database.dao().getLocalSyncFlag(FLAG_RECONCILED_MEMBER_PAIR))
        }

    @Test
    fun `concurrent server addition at cursor plus one uses incremental delta instead of full pull`() =
        runTest {
            seedManualList(listOf("alb-1", "alb-stale"))
            val digestAt50 = computeMembershipsDigest(listOf(EDGE_COL_ID to "alb-1"))
            val digestAt51 =
                computeMembershipsDigest(listOf(EDGE_COL_ID to "alb-1", EDGE_COL_ID to "alb-new"))
            val nextHlc = HlcTimestamp.create(1_796_810_800_000L, 0, "server").encode()
            val seenSinceSeqs = ArrayList<Long>()
            var peerCalls = 0
            val coordinator = buildCoordinator { req ->
                if (req.url.endsWith("/api/v1/sync/collection-memberships")) {
                    HttpResponse(
                        statusCode = 200,
                        body =
                            """{"sync_seq":51,"digest":"$digestAt51","collections":[{"collection_id":"$EDGE_COL_ID","entry_ids":["alb-1","alb-new"]}]}""",
                    )
                } else {
                    val parsed =
                        rocheJson.decodeFromString(
                            PeerSyncRequestDto.serializer(),
                            req.body.orEmpty(),
                        )
                    seenSinceSeqs.add(parsed.sinceSeq)
                    peerCalls++
                    if (peerCalls == 1) {
                        HttpResponse(
                            statusCode = 200,
                            body = emptyPeerSyncJson(syncSeq = 50, digest = digestAt50),
                        )
                    } else {
                        HttpResponse(
                            statusCode = 200,
                            body =
                                """{"server_peer_id":"server","sync_seq":51,"server_hlc":"$nextHlc","sync_timestamp":"$EDGE_TS","has_more":false,"reset_required":false,"active_peers":[],"entries":[{"id":"alb-new","kind":"album","title":"Album New","created_at":"$EDGE_TS","hlc":"$nextHlc"}],"collection_entries":[{"collection_id":"$EDGE_COL_ID","entry_id":"alb-new","added_at":"$EDGE_TS","hlc":"$nextHlc"}],"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":[],"collection_memberships_digest":"$digestAt51"}""",
                        )
                    }
                }
            }
            configureServer(cursor = "50")

            coordinator.syncAndCooperativePoll(env.settings.settings.first())

            assertEquals(listOf(50L, 50L), seenSinceSeqs)
            val remaining =
                env.database.dao().getCollectionMemberships(EDGE_COL_ID).map { it.entryId }.sorted()
            assertEquals(listOf("alb-1", "alb-new"), remaining)
        }

    @Test
    fun `concurrent dirty entry tombstone during sync skips anti-entropy cleanly`() = runTest {
        seedManualList(listOf("alb-1"))
        val serverDigest =
            computeMembershipsDigest(listOf(EDGE_COL_ID to "alb-1", EDGE_COL_ID to "alb-deleted"))
        var snapshotCalls = 0
        val coordinator = buildCoordinator { req ->
            if (req.url.endsWith("/api/v1/sync/collection-memberships")) {
                snapshotCalls++
                HttpResponse(
                    statusCode = 500,
                    body = "must skip while dirty entry tombstone exists",
                )
            } else {
                env.database.inWriteTx {
                    env.database
                        .dao()
                        .upsertTombstone(
                            TombstoneEntity(
                                entityType = TOMBSTONE_ENTITY_ENTRY,
                                naturalKey = "alb-deleted",
                                deletedAt = EDGE_TS,
                                hlc = "001796810900000-0000-android",
                                isLocalDirty = true,
                            )
                        )
                }
                HttpResponse(
                    statusCode = 200,
                    body = emptyPeerSyncJson(syncSeq = 50, digest = serverDigest),
                )
            }
        }
        configureServer(cursor = "50")

        coordinator.syncAndCooperativePoll(env.settings.settings.first())

        assertEquals(0, snapshotCalls)
        assertEquals(1, manualTotalCount(EDGE_COL_ID))
    }

    @Test
    fun `server advancing past snapshotSeq during pull resync aborts prune and keeps new row`() =
        runTest {
            seedManualList(listOf("alb-1"))
            val digestAt50 =
                computeMembershipsDigest(listOf(EDGE_COL_ID to "alb-1", EDGE_COL_ID to "alb-2"))
            val digestAt51 =
                computeMembershipsDigest(
                    listOf(
                        EDGE_COL_ID to "alb-1",
                        EDGE_COL_ID to "alb-2",
                        EDGE_COL_ID to "alb-3",
                    )
                )
            val nextHlc = HlcTimestamp.create(1_796_810_950_000L, 0, "server").encode()
            val coordinator = buildCoordinator { req ->
                when {
                    req.url.endsWith("/api/v1/sync/collection-memberships") -> {
                        HttpResponse(
                            statusCode = 200,
                            body =
                                """{"sync_seq":50,"digest":"$digestAt50","collections":[{"collection_id":"$EDGE_COL_ID","entry_ids":["alb-1","alb-2"]}]}""",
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
                        if (parsed.sinceSeq == 0L) {
                            HttpResponse(
                                statusCode = 200,
                                body =
                                    """{"server_peer_id":"server","sync_seq":51,"server_hlc":"$nextHlc","sync_timestamp":"$EDGE_TS","has_more":false,"reset_required":false,"active_peers":[],"entries":[{"id":"alb-2","kind":"album","title":"Album 2","created_at":"$EDGE_TS","hlc":"$nextHlc"},{"id":"alb-3","kind":"album","title":"Album 3","created_at":"$EDGE_TS","hlc":"$nextHlc"}],"collection_entries":[{"collection_id":"$EDGE_COL_ID","entry_id":"alb-2","added_at":"$EDGE_TS","hlc":"$nextHlc"},{"collection_id":"$EDGE_COL_ID","entry_id":"alb-3","added_at":"$EDGE_TS","hlc":"$nextHlc"}],"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":[],"collection_memberships_digest":"$digestAt51"}""",
                            )
                        } else {
                            HttpResponse(
                                statusCode = 200,
                                body = emptyPeerSyncJson(syncSeq = 50, digest = digestAt50),
                            )
                        }
                    }
                }
            }
            configureServer(cursor = "50")

            coordinator.syncAndCooperativePoll(env.settings.settings.first())

            val remaining =
                env.database.dao().getCollectionMemberships(EDGE_COL_ID).map { it.entryId }.sorted()
            assertEquals(listOf("alb-1", "alb-2", "alb-3"), remaining)
            assertEquals("51", env.settings.settings.first().lastPeerSyncCursor)
        }

    @Test
    fun `existing local mergedIntoId redirect matching server snapshot ID preserves canonical row`() =
        runTest {
            seedManualList(listOf("alb-local-canon"))
            env.database.inWriteTx {
                env.database
                    .dao()
                    .upsertEntry(
                        EntryEntity(
                            id = "alb-server-dup",
                            kind = "album",
                            title = "Album Duplicate",
                            mergedIntoId = "alb-local-canon",
                            createdAt = EDGE_TS,
                            updatedAt = EDGE_TS,
                            hlc = EDGE_HLC,
                            isLocalDirty = false,
                        )
                    )
            }
            val serverDigest = computeMembershipsDigest(listOf(EDGE_COL_ID to "alb-server-dup"))
            var snapshotCalls = 0
            val coordinator = buildCoordinator { req ->
                if (req.url.endsWith("/api/v1/sync/collection-memberships")) {
                    snapshotCalls++
                    HttpResponse(
                        statusCode = 200,
                        body =
                            """{"sync_seq":50,"digest":"$serverDigest","collections":[{"collection_id":"$EDGE_COL_ID","entry_ids":["alb-server-dup"]}]}""",
                    )
                } else {
                    HttpResponse(
                        statusCode = 200,
                        body = emptyPeerSyncJson(syncSeq = 50, digest = serverDigest),
                    )
                }
            }
            configureServer(cursor = "50")

            coordinator.syncAndCooperativePoll(env.settings.settings.first())

            assertEquals(1, snapshotCalls)
            assertEquals(1, manualTotalCount(EDGE_COL_ID))
            assertTrue(
                env.database.dao().hasCollectionMembership(EDGE_COL_ID, "alb-local-canon") > 0
            )
            assertTrue(env.database.dao().getLocalSyncFlag(FLAG_RECONCILED_MEMBER_PAIR) != null)
        }

    private suspend fun seedManualList(albumIds: List<String>) {
        env.repository.catalog.ensureSystemSeeded()
        val dao = env.database.dao()
        env.database.inWriteTx {
            dao.upsertEntry(
                EntryEntity(
                    id = EDGE_COL_ID,
                    kind = "collection",
                    title = "1001 Albums",
                    createdAt = EDGE_TS,
                    updatedAt = EDGE_TS,
                    hlc = EDGE_HLC,
                    isLocalDirty = false,
                )
            )
            dao.upsertCollectionSpec(
                CollectionSpecEntity(collectionId = EDGE_COL_ID, slug = "1001-edge", role = "list")
            )
            for (albumId in albumIds) {
                dao.upsertEntry(
                    EntryEntity(
                        id = albumId,
                        kind = "album",
                        title = "Album $albumId",
                        createdAt = EDGE_TS,
                        updatedAt = EDGE_TS,
                        hlc = EDGE_HLC,
                        isLocalDirty = false,
                    )
                )
                dao.upsertCollectionEntry(
                    CollectionEntryEntity(
                        collectionId = EDGE_COL_ID,
                        entryId = albumId,
                        addedAt = EDGE_TS,
                        hlc = EDGE_HLC,
                        isLocalDirty = false,
                    )
                )
            }
        }
    }

    private suspend fun seedCredentialedAndUpNextRows() {
        val dao = env.database.dao()
        env.database.inWriteTx {
            dao.upsertEntry(
                EntryEntity(
                    id = "cred-item",
                    kind = "article",
                    title = "Credentialed Article",
                    url = "https://user:pass@private.example.com/article",
                    createdAt = EDGE_TS,
                    updatedAt = EDGE_TS,
                    hlc = EDGE_HLC,
                    isLocalDirty = false,
                )
            )
            dao.upsertCollectionEntry(
                CollectionEntryEntity(
                    collectionId = WANT_TO_READ_COLLECTION_ID,
                    entryId = "cred-item",
                    addedAt = EDGE_TS,
                    hlc = EDGE_HLC,
                    isLocalDirty = false,
                )
            )
            dao.upsertEntry(
                EntryEntity(
                    id = "local-pdf-item",
                    kind = "paper",
                    title = "Local PDF Paper",
                    url = "localpdf://local-pdf-item",
                    createdAt = EDGE_TS,
                    updatedAt = EDGE_TS,
                    hlc = EDGE_HLC,
                    isLocalDirty = false,
                )
            )
            dao.upsertCollectionEntry(
                CollectionEntryEntity(
                    collectionId = WANT_TO_READ_COLLECTION_ID,
                    entryId = "local-pdf-item",
                    addedAt = EDGE_TS,
                    hlc = EDGE_HLC,
                    isLocalDirty = false,
                )
            )
            dao.upsertEntry(
                EntryEntity(
                    id = "upnext-item",
                    kind = "article",
                    title = "Up Next Item",
                    url = "https://example.com/upnext",
                    createdAt = EDGE_TS,
                    updatedAt = EDGE_TS,
                    hlc = EDGE_HLC,
                    isLocalDirty = false,
                )
            )
            dao.upsertCollectionEntry(
                CollectionEntryEntity(
                    collectionId = UP_NEXT_COLLECTION_ID,
                    entryId = "upnext-item",
                    addedAt = EDGE_TS,
                    hlc = EDGE_HLC,
                    isLocalDirty = false,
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

    private suspend fun configureServer(cursor: String) {
        env.settings.update {
            it.copy(
                serverUrl = "https://roche.tailnet.ts.net",
                bearerToken = "test-device-token",
                lastPeerSyncCursor = cursor,
            )
        }
    }

    private fun emptyPeerSyncJson(syncSeq: Long, digest: String?): String {
        val digestField = digest?.let { ""","collection_memberships_digest":"$it"""" }.orEmpty()
        return """{"server_peer_id":"server","sync_seq":$syncSeq,"server_hlc":"$EDGE_HLC","sync_timestamp":"$EDGE_TS","has_more":false,"reset_required":false,"active_peers":[],"entries":[],"collection_entries":[],"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":[]$digestField}"""
    }
}
