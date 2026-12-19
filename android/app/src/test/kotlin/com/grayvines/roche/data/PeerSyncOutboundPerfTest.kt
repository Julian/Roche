package com.grayvines.roche.data

import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ENTRY
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemStateEntity
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionGeneratorEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ComparisonEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.remote.HttpRequest
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.sync.MembershipDigestCache
import com.grayvines.roche.data.sync.PeerSyncCoordinator
import com.grayvines.roche.data.sync.PeerSyncRequestConfig
import com.grayvines.roche.data.sync.PullResyncResult
import com.grayvines.roche.data.sync.ReconcileContext
import com.grayvines.roche.data.sync.ReconcileHooks
import com.grayvines.roche.data.sync.buildTrackedPeerSyncRequest
import com.grayvines.roche.data.sync.computeMembershipsDigest
import com.grayvines.roche.data.sync.reconcileMembershipsIfNeeded
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import com.grayvines.roche.data.sync.truncateUtf8Bytes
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
import uniffi.roche_core_ffi.syncProtocolLimits

private const val PERF_TS = "2026-12-15T10:00:00Z"
private const val PERF_HLC_1 = "001797200000001-0000-android"
private const val PERF_HLC_2 = "001797200000002-0000-android"
private const val PERF_PEER_ID = "android-perf"
private const val PERF_LIST_ID = "col-perf-list"

class PeerSyncOutboundPerfTest {
    @TempDir lateinit var tempDir: File

    private lateinit var env: TestRocheEnv

    @BeforeEach
    fun setUp() {
        env = TestRocheEnv(tempDir, "peer_sync_outbound_perf.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        env.close()
    }

    @Test
    fun `two-phase content projection truncates utf8 html identically, skips stripped bytes, and honors maxEntries`() =
        runTest {
            val dao = env.database.dao()
            val maxInlineBytes = syncProtocolLimits().maxInlineHtmlBytes.toInt()
            val oversizedEmojiHtml = "<p>" + "🔥".repeat(140_000) + "</p>"
            assertTrue(oversizedEmojiHtml.toByteArray(Charsets.UTF_8).size > maxInlineBytes)

            seedEntryWithContent(
                dao,
                "e-emoji",
                "https://example.com/emoji",
                oversizedEmojiHtml,
                updatedAt = "2026-12-15T11:00:00Z",
            )
            seedEntryWithContent(dao, "e-stripped", "ftp://private.local/doc", "x".repeat(400_000))
            dao.upsertEntry(
                perfEntry("e-list-keep", kind = "collection", url = null, dirty = false)
            )
            dao.upsertCollectionSpec(CollectionSpecEntity("e-list-keep", role = "list"))
            dao.upsertCollectionEntry(
                CollectionEntryEntity(
                    "e-list-keep",
                    "e-stripped",
                    addedAt = PERF_TS,
                    hlc = PERF_HLC_1,
                )
            )
            for (idx in 1..4) {
                seedEntryWithContent(dao, "e-small-$idx", "https://example.com/s/$idx", "<p>ok</p>")
            }

            val metaRows =
                dao.getEntryContentSyncMetaByIds(listOf("e-emoji", "e-stripped")).associateBy {
                    it.entryId
                }
            assertEquals(
                oversizedEmojiHtml.toByteArray(Charsets.UTF_8).size,
                metaRows["e-emoji"]?.contentHtmlBytes,
            )

            // Verify stripInboxPayload entry's 400KB HTML is NOT counted against budget
            val strippedAndSmall =
                buildTrackedPeerSyncRequest(
                    dao = dao,
                    config =
                        PeerSyncRequestConfig(
                            peerId = PERF_PEER_ID,
                            deviceName = "Pixel",
                            sinceSeq = 10L,
                            maxPayloadBytes = 20_000,
                            excludeEntryIds = setOf("e-emoji"),
                        ),
                )
            assertTrue(strippedAndSmall.request.entries.any { it.id == "e-stripped" })
            assertNull(
                strippedAndSmall.request.entries.first { it.id == "e-stripped" }.content,
                "stripped entry must not attach content",
            )
            assertTrue(
                strippedAndSmall.request.entries.size >= 4,
                "stripped HTML bytes must not consume budget for remaining small entries",
            )

            // Verify UTF-8 truncation parity via SUBSTR prefix + truncateUtf8Bytes
            val emojiBatch =
                buildTrackedPeerSyncRequest(
                    dao = dao,
                    config =
                        PeerSyncRequestConfig(
                            peerId = PERF_PEER_ID,
                            deviceName = "Pixel",
                            sinceSeq = 10L,
                            maxEntries = 2,
                        ),
                )
            assertEquals(2, emojiBatch.request.entries.size)
            assertTrue(emojiBatch.byteOverflowEntryIds.isNotEmpty())
            val emojiDto = emojiBatch.request.entries.first { it.id == "e-emoji" }
            val expectedHtml = truncateUtf8Bytes(oversizedEmojiHtml, maxInlineBytes)
            val actualHtml = checkNotNull(emojiDto.content?.contentHtml)
            assertEquals(expectedHtml, actualHtml)
            assertTrue(actualHtml.toByteArray(Charsets.UTF_8).size <= maxInlineBytes)
        }

    @Test
    fun `bulk catalog history check preserves unsynced feed entries with history and empty delta short-circuits`() =
        runTest {
            val dao = env.database.dao()
            seedUnsyncedFeedHistoryFixture(dao)

            val delta =
                buildTrackedPeerSyncRequest(
                    dao = dao,
                    config =
                        PeerSyncRequestConfig(
                            peerId = PERF_PEER_ID,
                            deviceName = "Pixel",
                            sinceSeq = 20L,
                        ),
                )
            val sentIds = delta.request.entries.mapTo(HashSet()) { it.id }
            assertTrue("uf-logged" in sentIds)
            assertTrue("uf-listed" in sentIds)
            assertTrue("uf-compared" in sentIds)
            assertTrue("uf-gen" in sentIds)
            assertFalse("uf-inbox-only" in sentIds)
            assertFalse("feed-private" in sentIds)

            // Acknowledge all dirty rows, then verify empty delta short-circuit
            reconcilePeerSyncResponse(
                dao = dao,
                response =
                    PeerSyncResponseDto(
                        serverPeerId = "server",
                        syncSeq = 21L,
                        serverHlc = PERF_HLC_2,
                        syncTimestamp = PERF_TS,
                    ),
                writeLock = env.database.writeLock,
                localPeerId = PERF_PEER_ID,
                sentBatch = delta,
            )
            assertEquals(0, dao.hasAnyLocalDirtyRowsRaw())

            val idleDelta =
                buildTrackedPeerSyncRequest(
                    dao = dao,
                    config =
                        PeerSyncRequestConfig(
                            peerId = PERF_PEER_ID,
                            deviceName = "Pixel",
                            sinceSeq = 21L,
                        ),
                )
            assertTrue(idleDelta.request.entries.isEmpty())
            assertTrue(idleDelta.request.collectionEntries.isEmpty())
            assertTrue(idleDelta.request.tombstones.isEmpty())
            assertTrue(idleDelta.request.omitUnchangedEcho)
            assertFalse(idleDelta.request.clientHlc.isNullOrBlank())
        }

    @Test
    fun `targeted dirty-clear preserves concurrent newer HLC mutations across composite tables`() =
        runTest {
            val dao = env.database.dao()
            seedCompositeDirtyFixture(dao)

            val tracked =
                buildTrackedPeerSyncRequest(
                    dao = dao,
                    config =
                        PeerSyncRequestConfig(
                            peerId = PERF_PEER_ID,
                            deviceName = "Pixel",
                            sinceSeq = 10L,
                        ),
                )

            // Simulate concurrent local mutations advancing HLC during HTTP round-trip
            dao.upsertCollectionEntry(
                CollectionEntryEntity(
                    collectionId = PERF_LIST_ID,
                    entryId = "e-comp-2",
                    addedAt = PERF_TS,
                    hlc = PERF_HLC_2,
                    isLocalDirty = true,
                )
            )
            dao.upsertTombstone(
                TombstoneEntity(
                    entityType = TOMBSTONE_ENTITY_ENTRY,
                    naturalKey = "tomb-concurrent",
                    deletedAt = PERF_TS,
                    hlc = PERF_HLC_2,
                    isLocalDirty = true,
                )
            )
            dao.upsertBoardItemState(
                BoardItemStateEntity(
                    boardId = "board-comp",
                    externalId = "ext-2",
                    seenAt = PERF_TS,
                    lastSeenInSnapshotAt = PERF_TS,
                    updatedAt = PERF_TS,
                    hlc = PERF_HLC_2,
                    isLocalDirty = true,
                )
            )

            reconcilePeerSyncResponse(
                dao = dao,
                response =
                    PeerSyncResponseDto(
                        serverPeerId = "server",
                        syncSeq = 11L,
                        serverHlc = PERF_HLC_1,
                        syncTimestamp = PERF_TS,
                    ),
                writeLock = env.database.writeLock,
                localPeerId = PERF_PEER_ID,
                sentBatch = tracked,
            )

            // Unchanged rows cleared dirty; concurrently mutated rows stay dirty!
            assertFalse(checkNotNull(dao.getCollectionEntry(PERF_LIST_ID, "e-comp-1")).isLocalDirty)
            assertTrue(checkNotNull(dao.getCollectionEntry(PERF_LIST_ID, "e-comp-2")).isLocalDirty)
            assertFalse(
                checkNotNull(dao.getTombstone(TOMBSTONE_ENTITY_ENTRY, "tomb-clean")).isLocalDirty
            )
            assertTrue(
                checkNotNull(dao.getTombstone(TOMBSTONE_ENTITY_ENTRY, "tomb-concurrent"))
                    .isLocalDirty
            )
            assertFalse(checkNotNull(dao.getBoardItemState("board-comp", "ext-1")).isLocalDirty)
            assertTrue(checkNotNull(dao.getBoardItemState("board-comp", "ext-2")).isLocalDirty)
        }

    @Test
    fun `countItems matches live inbox entries without entry_content join`() = runTest {
        val dao = env.database.dao()
        seedEntryWithContent(dao, "live-1", "https://example.com/1", "<p>body</p>")
        dao.upsertEntry(perfEntry("live-no-content", url = "https://example.com/2"))
        dao.upsertEntryState(
            EntryStateEntity("live-no-content", "unread", updatedAt = PERF_TS, hlc = PERF_HLC_1)
        )
        dao.upsertEntry(perfEntry("deleted-item", url = "https://example.com/3"))
        dao.upsertEntryState(
            EntryStateEntity("deleted-item", "deleted", updatedAt = PERF_TS, hlc = PERF_HLC_1)
        )
        dao.upsertEntry(perfEntry("catalog-book", kind = "book", url = null))

        assertEquals(2, dao.countItems())
    }

    @Test
    fun `anti-entropy digest cache hits on unchanged revisions, invalidates on mutations, and batch-prunes`() =
        runTest {
            val dao = env.database.dao()
            seedManualCollection(dao, PERF_LIST_ID, listOf("m-1", "m-2", "m-stale-1", "m-stale-2"))
            val cache = MembershipDigestCache()
            var serverPairs =
                listOf(
                    PERF_LIST_ID to "m-1",
                    PERF_LIST_ID to "m-2",
                    PERF_LIST_ID to "m-stale-1",
                    PERF_LIST_ID to "m-stale-2",
                )
            var snapshotCalls = 0
            val coordinator =
                buildAntiEntropyCoordinator(cache) { req ->
                    val digest = computeMembershipsDigest(serverPairs)
                    if (req.url.endsWith("/api/v1/sync/collection-memberships")) {
                        snapshotCalls += 1
                        val idsJson = serverPairs.joinToString(",") { """"${it.second}"""" }
                        HttpResponse(
                            statusCode = 200,
                            body =
                                """{"sync_seq":50,"digest":"$digest","collections":[{"collection_id":"$PERF_LIST_ID","entry_ids":[$idsJson]}]}""",
                        )
                    } else {
                        HttpResponse(
                            statusCode = 200,
                            body =
                                """{"server_peer_id":"server","sync_seq":50,"server_hlc":"$PERF_HLC_1","sync_timestamp":"$PERF_TS","has_more":false,"active_peers":[],"collection_memberships_digest":"$digest"}""",
                        )
                    }
                }
            configurePerfServer(cursor = "50")

            // 1st sync: cache miss (populates cache)
            coordinator.syncAndCooperativePoll(env.settings.settings.first())
            assertEquals(1, cache.missCount)
            assertEquals(0, cache.hitCount)
            assertEquals(0, snapshotCalls)

            // 2nd sync with unchanged revisions: cache hit!
            coordinator.syncAndCooperativePoll(env.settings.settings.first())
            assertEquals(1, cache.missCount)
            assertEquals(1, cache.hitCount)

            // Dirty tombstone suppresses snapshot fetch even when 4 table revisions are cached
            // clean
            val dirtyTombKey = collectionEntryNaturalKey(PERF_LIST_ID, "m-1")
            dao.upsertTombstone(
                TombstoneEntity(
                    entityType = TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                    naturalKey = dirtyTombKey,
                    deletedAt = PERF_TS,
                    hlc = PERF_HLC_2,
                    isLocalDirty = true,
                )
            )
            serverPairs = listOf(PERF_LIST_ID to "m-1", PERF_LIST_ID to "m-2")
            val prunedDigest = computeMembershipsDigest(serverPairs)
            reconcileMembershipsIfNeeded(
                ctx =
                    ReconcileContext(
                        dao = dao,
                        writeLock = env.database.writeLock,
                        serverApi =
                            tailnetServerApi {
                                snapshotCalls += 1
                                HttpResponse(statusCode = 500, body = "must not fetch")
                            },
                        settings = env.settings.settings.first(),
                        hooks =
                            ReconcileHooks(
                                onDeltaCatchup = { PullResyncResult(caughtUp = true) },
                                onFullPullResync = { PullResyncResult(caughtUp = true) },
                            ),
                        digestCache = cache,
                    ),
                serverDigest = prunedDigest,
            )
            assertEquals(0, snapshotCalls, "dirty tombstone must suppress anti-entropy fetch")

            // Once dirty tombstone is cleared, anti-entropy fetches snapshot and batch-prunes
            dao.deleteTombstone(TOMBSTONE_ENTITY_COLLECTION_ENTRY, dirtyTombKey)
            coordinator.syncAndCooperativePoll(env.settings.settings.first())
            assertEquals(1, snapshotCalls)
            assertNull(dao.getCollectionEntry(PERF_LIST_ID, "m-stale-1"))
            assertNull(dao.getCollectionEntry(PERF_LIST_ID, "m-stale-2"))
            assertNotNull(dao.getCollectionEntry(PERF_LIST_ID, "m-1"))
            assertNotNull(dao.getCollectionEntry(PERF_LIST_ID, "m-2"))

            // Post-prune cache already holds post-prune digest -> next sync is a cache hit!
            val hitsBeforePostPruneSync = cache.hitCount
            coordinator.syncAndCooperativePoll(env.settings.settings.first())
            assertEquals(hitsBeforePostPruneSync + 1, cache.hitCount)
            assertEquals(1, snapshotCalls)

            // Mutating entries table invalidates cache (forces a miss)
            val missesBeforeMutation = cache.missCount
            dao.upsertEntry(
                perfEntry("m-1", kind = "album", url = null, dirty = false).copy(title = "Renamed")
            )
            coordinator.syncAndCooperativePoll(env.settings.settings.first())
            assertEquals(missesBeforeMutation + 1, cache.missCount)
        }

    private suspend fun configurePerfServer(cursor: String) {
        env.settings.update {
            it.copy(
                peerId = PERF_PEER_ID,
                deviceName = "Pixel",
                serverUrl = "https://roche.tail1234.ts.net",
                bearerToken = "tok-perf",
                lastPeerSyncCursor = cursor,
            )
        }
    }

    private fun buildAntiEntropyCoordinator(
        cache: MembershipDigestCache,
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
            membershipDigestCache = cache,
        )

    private suspend fun seedEntryWithContent(
        dao: RocheDao,
        id: String,
        url: String,
        html: String,
        updatedAt: String = PERF_TS,
    ) {
        dao.upsertEntry(perfEntry(id, url = url, dirty = true).copy(updatedAt = updatedAt))
        dao.upsertEntryState(
            EntryStateEntity(
                entryId = id,
                inboxState = "unread",
                interactionUpdatedAt = updatedAt,
                updatedAt = updatedAt,
                hlc = PERF_HLC_1,
                isLocalDirty = true,
            )
        )
        dao.upsertEntryContent(
            EntryContentEntity(
                entryId = id,
                contentType = "article",
                contentText = "unused text",
                contentHtml = html,
                fallbackFeedTitle = "Fallback",
            )
        )
    }

    private suspend fun seedUnsyncedFeedHistoryFixture(dao: RocheDao) {
        dao.upsertEntry(
            perfEntry(
                "feed-private",
                kind = "publication",
                url = "http://192.168.1.5/rss",
                dirty = true,
            )
        )
        dao.upsertFeedSource(
            FeedSourceEntity(
                collectionId = "feed-private",
                feedUrl = "http://192.168.1.5/rss",
                hlc = PERF_HLC_1,
                isLocalDirty = true,
            )
        )
        dao.upsertEntry(perfEntry(PERF_LIST_ID, kind = "collection", url = null, dirty = true))
        dao.upsertCollectionSpec(CollectionSpecEntity(PERF_LIST_ID, role = "list"))
        val itemIds = listOf("uf-logged", "uf-listed", "uf-compared", "uf-gen", "uf-inbox-only")
        for (id in itemIds) {
            dao.upsertEntry(perfEntry(id, url = "https://example.com/$id", dirty = true))
            dao.upsertEntryState(
                EntryStateEntity(
                    id,
                    "unread",
                    updatedAt = PERF_TS,
                    hlc = PERF_HLC_1,
                    isLocalDirty = true,
                )
            )
            dao.upsertCollectionEntry(
                CollectionEntryEntity(
                    "feed-private",
                    id,
                    addedAt = PERF_TS,
                    hlc = PERF_HLC_1,
                    isLocalDirty = true,
                )
            )
        }
        dao.upsertConsumptionLog(
            ConsumptionLogEntity(
                id = "log-uf",
                entryId = "uf-logged",
                ts = PERF_TS,
                status = "consumed",
                createdAt = PERF_TS,
                hlc = PERF_HLC_1,
                isLocalDirty = true,
            )
        )
        dao.upsertCollectionEntry(
            CollectionEntryEntity(
                PERF_LIST_ID,
                "uf-listed",
                addedAt = PERF_TS,
                hlc = PERF_HLC_1,
                isLocalDirty = true,
            )
        )
        dao.insertComparisonIgnore(
            ComparisonEntity(
                id = "comp-uf",
                ts = PERF_TS,
                scopeCollectionId = null,
                orderingJson = """[["uf-compared"],["uf-listed"]]""",
                createdAt = PERF_TS,
                hlc = PERF_HLC_1,
                isLocalDirty = true,
            )
        )
        dao.upsertCollectionGenerator(
            CollectionGeneratorEntity(
                collectionId = PERF_LIST_ID,
                enabled = true,
                currentEntryId = "uf-gen",
                drawnAt = PERF_TS,
                updatedAt = PERF_TS,
                hlc = PERF_HLC_1,
                isLocalDirty = true,
            )
        )
    }

    private suspend fun seedCompositeDirtyFixture(dao: RocheDao) {
        dao.upsertEntry(perfEntry(PERF_LIST_ID, kind = "collection", url = null, dirty = false))
        dao.upsertCollectionSpec(CollectionSpecEntity(PERF_LIST_ID, role = "list"))
        for (id in listOf("e-comp-1", "e-comp-2")) {
            dao.upsertEntry(perfEntry(id, kind = "album", url = null, dirty = false))
            dao.upsertCollectionEntry(
                CollectionEntryEntity(
                    PERF_LIST_ID,
                    id,
                    addedAt = PERF_TS,
                    hlc = PERF_HLC_1,
                    isLocalDirty = true,
                )
            )
        }
        dao.upsertTombstone(
            TombstoneEntity(
                TOMBSTONE_ENTITY_ENTRY,
                "tomb-clean",
                PERF_TS,
                PERF_HLC_1,
                isLocalDirty = true,
            )
        )
        dao.upsertTombstone(
            TombstoneEntity(
                TOMBSTONE_ENTITY_ENTRY,
                "tomb-concurrent",
                PERF_TS,
                PERF_HLC_1,
                isLocalDirty = true,
            )
        )
        dao.upsertBoard(
            BoardEntity(
                id = "board-comp",
                adapterType = "hacker_news",
                sourceKey = "top",
                sourceUrl = "https://news.ycombinator.com/",
                title = "HN",
                createdAt = PERF_TS,
                updatedAt = PERF_TS,
                hlc = PERF_HLC_1,
                isLocalDirty = false,
            )
        )
        for (extId in listOf("ext-1", "ext-2")) {
            dao.upsertBoardItemState(
                BoardItemStateEntity(
                    boardId = "board-comp",
                    externalId = extId,
                    seenAt = PERF_TS,
                    lastSeenInSnapshotAt = PERF_TS,
                    updatedAt = PERF_TS,
                    hlc = PERF_HLC_1,
                    isLocalDirty = true,
                )
            )
        }
    }

    private suspend fun seedManualCollection(
        dao: RocheDao,
        colId: String,
        memberIds: List<String>,
    ) {
        dao.upsertEntry(perfEntry(colId, kind = "collection", url = null, dirty = false))
        dao.upsertCollectionSpec(CollectionSpecEntity(colId, role = "list"))
        for (id in memberIds) {
            dao.upsertEntry(perfEntry(id, kind = "album", url = null, dirty = false))
            dao.upsertCollectionEntry(
                CollectionEntryEntity(
                    colId,
                    id,
                    addedAt = PERF_TS,
                    hlc = PERF_HLC_1,
                    isLocalDirty = false,
                )
            )
        }
    }

    private fun perfEntry(
        id: String,
        kind: String = "article",
        url: String? = "https://example.com/$id",
        dirty: Boolean = false,
    ): EntryEntity =
        EntryEntity(
            id = id,
            kind = kind,
            title = "Title $id",
            url = url,
            createdAt = PERF_TS,
            updatedAt = PERF_TS,
            hlc = PERF_HLC_1,
            isLocalDirty = dirty,
        )
}
