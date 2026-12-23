package com.grayvines.roche.data

import com.grayvines.roche.core.FLAG_LOCAL_HLC
import com.grayvines.roche.core.HlcClock
import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ITEM
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.canonicalizeUrlMatchKey
import com.grayvines.roche.core.canonicalizeUrlMatchKeysBatch
import com.grayvines.roche.core.deterministicItemId
import com.grayvines.roche.core.itemNaturalKey
import com.grayvines.roche.data.catalog.decodeComparisonOrdering
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionGeneratorEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ComparisonEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.LocalSyncFlagEntity
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncCollectionSpecDto
import com.grayvines.roche.data.remote.SyncComparisonDto
import com.grayvines.roche.data.remote.SyncEntryContentDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncEntryStateDto
import com.grayvines.roche.data.remote.SyncTombstoneDto
import com.grayvines.roche.data.sync.PeerSyncInSessionCache
import com.grayvines.roche.data.sync.SyncTransactionContext
import com.grayvines.roche.data.sync.loadTargetedInboxEntriesByUrls
import com.grayvines.roche.data.sync.normalizeEntriesUrlMatchKeysBatch
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import uniffi.roche_core_ffi.crdtCanonicalizeComparisonOrderingsBatch

class PeerSyncMergeInPerfAndPipelineTest {
    @TempDir lateinit var tempDir: File

    private lateinit var env: TestRocheEnv

    @BeforeEach
    fun setUp() {
        env = TestRocheEnv(tempDir, "peer_sync_merge_perf.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        env.close()
    }

    @Test
    fun `PersistedHlcClock witnessInTx batch matches sequential HlcClock across empty malformed equal and future HLCs`() =
        runTest {
            val dao = env.database.dao()
            val nowMs = 1_795_500_000_000L
            val nodeId = "android-batch-1"
            val initialHlc = HlcTimestamp.create(nowMs - 5_000L, 2, "android-batch-1").encode()

            // Case 1: Empty / blank / malformed only -> ticks identically to HlcClock.tick
            dao.upsertLocalSyncFlag(LocalSyncFlagEntity(FLAG_LOCAL_HLC, initialHlc))
            val expectedEmptyTick = HlcClock(nodeId, initialHlc).tick(nowMs).encode()
            val actualEmptyTick =
                env.database.writeLock.withWriteTx(dao) {
                    PersistedHlcClock.witnessInTx(
                        dao = dao,
                        nodeId = nodeId,
                        remoteHlcValues = listOf(null, "", "   ", "not-an-hlc"),
                        nowMs = nowMs,
                    )
                }
            assertEquals(expectedEmptyTick, actualEmptyTick)
            assertEquals(expectedEmptyTick, dao.getLocalSyncFlag(FLAG_LOCAL_HLC))

            // Case 2: Mixed past, equal-ms high-counter, malformed, and far-future HLCs
            // witness_batch selects the single max drift-clamped HLC and witnesses once (no counter
            // runaway across thousands of older historical records).
            dao.upsertLocalSyncFlag(LocalSyncFlagEntity(FLAG_LOCAL_HLC, initialHlc))
            val aheadMs = nowMs + 5_000L
            val remoteList = buildList {
                add(null)
                add("bad-token")
                add(HlcTimestamp.create(aheadMs, 5, "server").encode())
                add(HlcTimestamp.create(aheadMs, 0, "peer-a").encode())
                add(HlcTimestamp.create(nowMs, 9, "peer-b").encode())
                for (idx in 1..2_000) {
                    add(HlcTimestamp.create(aheadMs - idx.toLong(), 99, "hist").encode())
                }
            }
            val expectedSingleWitness =
                HlcClock(nodeId, initialHlc)
                    .witness(HlcTimestamp.create(aheadMs, 5, "server"), nowMs)
                    .encode()

            val actualBatch =
                env.database.writeLock.withWriteTx(dao) {
                    PersistedHlcClock.witnessInTx(
                        dao = dao,
                        nodeId = nodeId,
                        remoteHlcValues = remoteList,
                        nowMs = nowMs,
                    )
                }
            assertEquals(expectedSingleWitness, actualBatch)
            assertEquals(expectedSingleWitness, dao.getLocalSyncFlag(FLAG_LOCAL_HLC))
        }

    @Test
    fun `PeerSyncInSessionCache reuses item tombstone index across pages and invalidates on insert or delete`() =
        runTest {
            val dao = env.database.dao()
            val t1 = HlcTimestamp.create(1_795_500_001_000L, 0, "server").encode()
            val t2 = HlcTimestamp.create(1_795_500_002_000L, 0, "server").encode()
            val t3 = HlcTimestamp.create(1_795_500_003_000L, 0, "server").encode()
            val t4 = HlcTimestamp.create(1_795_500_004_000L, 0, "server").encode()
            val urlA = "https://example.com/tomb-a"
            val urlB = "https://example.com/tomb-b"
            dao.upsertTombstone(
                TombstoneEntity(
                    entityType = TOMBSTONE_ENTITY_ITEM,
                    naturalKey = itemNaturalKey(null, urlA),
                    deletedAt = TEST_TS,
                    hlc = t2,
                    isLocalDirty = false,
                )
            )
            val sessionCache = PeerSyncInSessionCache()

            // Page 1: builds item tombstone index once
            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = env.database.writeLock,
                sessionCache = sessionCache,
                response =
                    pageResponse(
                        syncSeq = 1L,
                        hlc = t1,
                        entries = listOf(inboxArticle("e-1", "https://example.com/live-1", t1)),
                    ),
            )
            assertEquals(1, sessionCache.itemTombstoneIndexBuildCount)

            // Page 2: item tombstones unchanged -> 0 rebuilds!
            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = env.database.writeLock,
                sessionCache = sessionCache,
                response =
                    pageResponse(
                        syncSeq = 2L,
                        hlc = t1,
                        entries = listOf(inboxArticle("e-2", "https://example.com/live-2", t1)),
                    ),
            )
            assertEquals(1, sessionCache.itemTombstoneIndexBuildCount)

            // Page 3: incoming item tombstone for urlB invalidates cache and rebuilds once
            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = env.database.writeLock,
                sessionCache = sessionCache,
                response =
                    pageResponse(
                        syncSeq = 3L,
                        hlc = t3,
                        tombstones =
                            listOf(
                                SyncTombstoneDto(
                                    entityType = TOMBSTONE_ENTITY_ITEM,
                                    naturalKey = itemNaturalKey(null, urlB),
                                    deletedAt = TEST_TS,
                                    hlc = t3,
                                )
                            ),
                        entries = listOf(inboxArticle("e-3", "https://example.com/live-3", t3)),
                    ),
            )
            assertEquals(2, sessionCache.itemTombstoneIndexBuildCount)

            // Page 4: item matching urlB (older HLC) is suppressed using cached index (still 2
            // builds)
            val suppressedId = deterministicItemId(null, urlB)
            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = env.database.writeLock,
                sessionCache = sessionCache,
                response =
                    pageResponse(
                        syncSeq = 4L,
                        hlc = t3,
                        entries = listOf(inboxArticle(suppressedId, urlB, t1)),
                    ),
            )
            assertEquals(2, sessionCache.itemTombstoneIndexBuildCount)
            assertNull(dao.getEntryById(suppressedId))

            // Page 5: newer-HLC entry resurrects urlB -> deletes stale tombstone & invalidates
            // cache
            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = env.database.writeLock,
                sessionCache = sessionCache,
                response =
                    pageResponse(
                        syncSeq = 5L,
                        hlc = t4,
                        entries = listOf(inboxArticle(suppressedId, urlB, t4)),
                    ),
            )
            assertNotNull(dao.getEntryById(suppressedId))
            assertNull(dao.getTombstone(TOMBSTONE_ENTITY_ITEM, itemNaturalKey(null, urlB)))
            assertEquals(3, sessionCache.itemTombstoneIndexBuildCount)
            // Next page sees the updated keyset and hits cache with 0 rebuilds
            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = env.database.writeLock,
                sessionCache = sessionCache,
                response =
                    pageResponse(
                        syncSeq = 6L,
                        hlc = t4,
                        entries = listOf(inboxArticle("e-6", "https://example.com/live-6", t4)),
                    ),
            )
            assertEquals(3, sessionCache.itemTombstoneIndexBuildCount)
        }

    @Test
    fun `batch comparison ordering canonicalization and batch URL match key indexing match single-item semantics`() =
        runTest {
            val dao = env.database.dao()
            val hlc = HlcTimestamp.create(1_795_500_010_000L, 0, "server").encode()

            // Seed canonical + merged duplicate + peer items
            dao.upsertEntry(baseEntry("canon-1", "Canonical", hlc))
            dao.upsertEntry(baseEntry("dup-1", "Duplicate", hlc, mergedIntoId = "canon-1"))
            dao.upsertEntry(baseEntry("peer-a", "Peer A", hlc))
            dao.upsertEntry(baseEntry("peer-b", "Peer B", hlc))

            val incomingComparisons =
                listOf(
                    SyncComparisonDto(
                        id = "comp-1",
                        ts = TEST_TS,
                        ordering = listOf(listOf("dup-1"), listOf("peer-a")),
                        hlc = hlc,
                    ),
                    SyncComparisonDto(
                        id = "comp-2",
                        ts = "2026-12-17T10:01:00Z",
                        ordering = listOf(listOf("peer-b", "dup-1"), listOf("canon-1")),
                        hlc = hlc,
                    ),
                )
            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = env.database.writeLock,
                response =
                    pageResponse(
                        syncSeq = 1L,
                        hlc = hlc,
                        comparisons = incomingComparisons,
                    ),
            )

            val rawOrderings = incomingComparisons.map { it.ordering }
            val redirects = mapOf("dup-1" to "canon-1")
            assertEquals(
                listOf(
                    listOf(listOf("canon-1"), listOf("peer-a")),
                    listOf(listOf("peer-b", "canon-1")),
                ),
                crdtCanonicalizeComparisonOrderingsBatch(rawOrderings, redirects),
            )

            val stored = dao.getGlobalComparisons()
            assertEquals(2, stored.size)
            val decodedOrderings = stored.mapNotNull { decodeComparisonOrdering(it.orderingJson) }
            assertTrue(listOf(listOf("canon-1"), listOf("peer-a")) in decodedOrderings)
            assertTrue(listOf(listOf("canon-1", "peer-b")) in decodedOrderings)

            // Batch URL match keys match single-item canonicalizeUrlMatchKey on legacy null-key
            // rows
            val testUrls =
                listOf(
                    "https://youtu.be/dQw4w9WgXcQ?si=123",
                    "https://arxiv.org/pdf/2301.07041v2.pdf",
                    "http://www.Example.COM/post/?utm_source=rss#frag",
                    "localpdf://doc-99",
                )
            assertEquals(
                testUrls.map(::canonicalizeUrlMatchKey),
                canonicalizeUrlMatchKeysBatch(testUrls),
            )

            val legacyEntry =
                baseEntry(
                    id = "legacy-yt",
                    title = "Legacy YouTube",
                    hlc = hlc,
                    url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ&feature=share",
                    urlMatchKey = null,
                )
            dao.upsertEntry(legacyEntry)
            dao.upsertEntryState(
                EntryStateEntity(
                    entryId = "legacy-yt",
                    inboxState = "unread",
                    updatedAt = TEST_TS,
                    hlc = hlc,
                )
            )
            val lookup =
                loadTargetedInboxEntriesByUrls(
                    dao = dao,
                    canonUrls = setOf("https://youtu.be/dQw4w9WgXcQ"),
                )
            assertTrue("legacy-yt" in lookup.entriesById)

            val normalized = normalizeEntriesUrlMatchKeysBatch(listOf(legacyEntry))
            assertEquals(
                canonicalizeUrlMatchKey(checkNotNull(legacyEntry.url)),
                normalized.single().urlMatchKey,
            )
        }

    @Test
    fun `SyncTransactionContext buffers batch tombstone deletes and cancels pending delete on re-upsert`() =
        runTest {
            val dao = env.database.dao()
            val hlc1 = HlcTimestamp.create(1_795_500_020_000L, 0, "server").encode()
            val hlc2 = HlcTimestamp.create(1_795_500_021_000L, 0, "server").encode()
            val keyKeep = itemNaturalKey(null, "https://example.com/reupsert")
            val keyDrop = itemNaturalKey(null, "https://example.com/delete-me")
            val entryDrop = "entry-delete-me"

            dao.upsertTombstones(
                listOf(
                    TombstoneEntity(TOMBSTONE_ENTITY_ITEM, keyKeep, TEST_TS, hlc1, false),
                    TombstoneEntity(TOMBSTONE_ENTITY_ITEM, keyDrop, TEST_TS, hlc1, false),
                    TombstoneEntity(TOMBSTONE_ENTITY_ENTRY, entryDrop, TEST_TS, hlc1, false),
                )
            )

            env.database.writeLock.withWriteTx(dao) {
                val txCtx =
                    SyncTransactionContext(
                        dao = dao,
                        serverNode = "server",
                        localPeerId = "android-test",
                        nowIso = TEST_TS,
                        nowMs = 1_795_500_021_000L,
                        bufferTombstoneDeletes = true,
                    )
                // Delete all three from in-memory cache immediately
                txCtx.deleteTombstone(TOMBSTONE_ENTITY_ITEM, keyKeep)
                txCtx.deleteTombstone(TOMBSTONE_ENTITY_ITEM, keyDrop)
                txCtx.deleteTombstone(TOMBSTONE_ENTITY_ENTRY, entryDrop)
                assertTrue(keyKeep !in txCtx.tombstonesFor(TOMBSTONE_ENTITY_ITEM))
                assertTrue(keyDrop !in txCtx.tombstonesFor(TOMBSTONE_ENTITY_ITEM))
                assertTrue(entryDrop !in txCtx.tombstonesFor(TOMBSTONE_ENTITY_ENTRY))

                // Re-upsert keyKeep in the same transaction -> must cancel pending delete!
                txCtx.upsertCleanTombstone(TOMBSTONE_ENTITY_ITEM, keyKeep, TEST_TS, hlc2)
                assertEquals(hlc2, txCtx.tombstonesFor(TOMBSTONE_ENTITY_ITEM)[keyKeep]?.hlc)

                txCtx.flushPendingTombstones()
            }

            assertEquals(hlc2, dao.getTombstone(TOMBSTONE_ENTITY_ITEM, keyKeep)?.hlc)
            assertNull(dao.getTombstone(TOMBSTONE_ENTITY_ITEM, keyDrop))
            assertNull(dao.getTombstone(TOMBSTONE_ENTITY_ENTRY, entryDrop))
        }

    @Test
    fun `applyItemTombstone bulk catalog history check protects compared logged generator and list items`() =
        runTest {
            val dao = env.database.dao()
            val oldHlc = HlcTimestamp.create(1_795_500_030_000L, 0, "server").encode()
            val tombHlc = HlcTimestamp.create(1_795_500_031_000L, 0, "server").encode()

            // Seed manual list and generator collection
            dao.upsertEntry(baseEntry("col-list-1", "Reading List", oldHlc, kind = "collection"))
            dao.upsertCollectionSpec(CollectionSpecEntity("col-list-1", role = "list"))
            dao.upsertEntry(
                baseEntry(WANT_TO_READ_COLLECTION_ID, "Want", oldHlc, kind = "collection")
            )
            dao.upsertCollectionSpec(
                CollectionSpecEntity(
                    WANT_TO_READ_COLLECTION_ID,
                    slug = "want:to_read",
                    role = "want",
                )
            )

            val plainUrl = "https://example.com/plain"
            val compUrl = "https://example.com/compared"
            val logUrl = "https://example.com/logged"
            val genUrl = "https://example.com/generator"
            val wantOnlyUrl = "https://example.com/want-only"
            val listUrl = "https://example.com/in-list"

            val plainId = deterministicItemId(null, plainUrl)
            val compId = deterministicItemId(null, compUrl)
            val logId = deterministicItemId(null, logUrl)
            val genId = deterministicItemId(null, genUrl)
            val wantOnlyId = deterministicItemId(null, wantOnlyUrl)
            val listId = deterministicItemId(null, listUrl)

            listOf(
                    plainId to plainUrl,
                    compId to compUrl,
                    logId to logUrl,
                    genId to genUrl,
                    wantOnlyId to wantOnlyUrl,
                    listId to listUrl,
                )
                .forEach { (id, url) ->
                    dao.upsertEntry(baseEntry(id, "Item $id", oldHlc, url = url))
                    dao.upsertEntryContent(
                        EntryContentEntity(
                            entryId = id,
                            contentType = "article",
                            contentHtml = "<p>body</p>",
                        )
                    )
                    dao.upsertEntryState(
                        EntryStateEntity(
                            entryId = id,
                            inboxState = "unread",
                            updatedAt = TEST_TS,
                            hlc = oldHlc,
                        )
                    )
                }

            // Attach distinct catalog history markers
            dao.insertComparisonIgnore(
                ComparisonEntity(
                    id = "comp-protect",
                    ts = TEST_TS,
                    scopeCollectionId = null,
                    orderingJson = """[["$compId"],["other-item"]]""",
                    createdAt = TEST_TS,
                    hlc = oldHlc,
                )
            )
            dao.upsertConsumptionLog(
                ConsumptionLogEntity(
                    id = "log-protect",
                    entryId = logId,
                    ts = TEST_TS,
                    status = "consumed",
                    createdAt = TEST_TS,
                    hlc = oldHlc,
                )
            )
            dao.upsertCollectionGenerator(
                CollectionGeneratorEntity(
                    collectionId = "col-list-1",
                    enabled = true,
                    currentEntryId = genId,
                    drawnAt = TEST_TS,
                    updatedAt = TEST_TS,
                    hlc = oldHlc,
                )
            )
            dao.upsertCollectionEntry(
                CollectionEntryEntity(
                    collectionId = WANT_TO_READ_COLLECTION_ID,
                    entryId = wantOnlyId,
                    addedAt = TEST_TS,
                    hlc = oldHlc,
                )
            )
            dao.upsertCollectionEntry(
                CollectionEntryEntity(
                    collectionId = "col-list-1",
                    entryId = listId,
                    addedAt = TEST_TS,
                    hlc = oldHlc,
                )
            )

            val tombstones =
                listOf(plainUrl, compUrl, logUrl, genUrl, wantOnlyUrl, listUrl).map { url ->
                    SyncTombstoneDto(
                        entityType = TOMBSTONE_ENTITY_ITEM,
                        naturalKey = itemNaturalKey(null, url),
                        deletedAt = TEST_TS,
                        hlc = tombHlc,
                    )
                }
            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = env.database.writeLock,
                response = pageResponse(syncSeq = 1L, hlc = tombHlc, tombstones = tombstones),
            )

            // Plain and want-only (detached) items are fully cascade-deleted
            assertNull(dao.getEntryById(plainId))
            assertNull(dao.getEntryById(wantOnlyId))

            // Catalog-protected items (compared, logged, generator draw) are preserved with content
            // stripped
            for (protectedId in listOf(compId, logId, genId)) {
                assertNotNull(dao.getEntryById(protectedId), "Expected $protectedId preserved")
                assertEquals("none", dao.getEntryStateById(protectedId)?.inboxState)
                assertNull(dao.getEntryContentById(protectedId))
            }

            // Manual list item stays readable with content preserved
            assertNotNull(dao.getEntryById(listId))
            assertEquals("none", dao.getEntryStateById(listId)?.inboxState)
            assertNotNull(dao.getEntryContentById(listId))
        }

    @Test
    fun `lazy resolveTagTargetId deduplicates incoming tags by existing slug and title within a page`() =
        runTest {
            val dao = env.database.dao()
            val hlc = HlcTimestamp.create(1_795_500_040_000L, 0, "server").encode()
            dao.upsertEntry(baseEntry("existing-tag-id", "Systems", hlc, kind = "collection"))
            dao.upsertCollectionSpec(
                CollectionSpecEntity(
                    collectionId = "existing-tag-id",
                    slug = "tag:systems",
                    role = "tag",
                )
            )

            val remap =
                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = env.database.writeLock,
                    response =
                        pageResponse(
                            syncSeq = 1L,
                            hlc = hlc,
                            entries =
                                listOf(
                                    SyncEntryRecordDto(
                                        id = "remote-tag-dup",
                                        kind = "collection",
                                        title = "Systems",
                                        hlc = hlc,
                                        collectionSpec = SyncCollectionSpecDto(role = "tag"),
                                    ),
                                    SyncEntryRecordDto(
                                        id = "new-tag-1",
                                        kind = "collection",
                                        title = "Compilers",
                                        hlc = hlc,
                                        collectionSpec = SyncCollectionSpecDto(role = "tag"),
                                    ),
                                    SyncEntryRecordDto(
                                        id = "new-tag-2",
                                        kind = "collection",
                                        title = "compilers",
                                        hlc = hlc,
                                        collectionSpec = SyncCollectionSpecDto(role = "tag"),
                                    ),
                                ),
                        ),
                )

            assertEquals("existing-tag-id", remap["remote-tag-dup"])
            assertEquals("new-tag-1", remap["new-tag-2"])
            val tagSpecs = dao.getAllCollectionSpecs().filter { it.role == "tag" }
            assertEquals(2, tagSpecs.size)
        }

    private fun pageResponse(
        syncSeq: Long,
        hlc: String,
        entries: List<SyncEntryRecordDto> = emptyList(),
        comparisons: List<SyncComparisonDto> = emptyList(),
        tombstones: List<SyncTombstoneDto> = emptyList(),
    ): PeerSyncResponseDto =
        PeerSyncResponseDto(
            serverPeerId = "server",
            syncSeq = syncSeq,
            serverHlc = hlc,
            syncTimestamp = TEST_TS,
            hasMore = false,
            entries = entries,
            comparisons = comparisons,
            tombstones = tombstones,
        )

    private fun inboxArticle(id: String, url: String, hlc: String): SyncEntryRecordDto =
        SyncEntryRecordDto(
            id = id,
            kind = "article",
            title = "Article $id",
            url = url,
            createdAt = TEST_TS,
            updatedAt = TEST_TS,
            hlc = hlc,
            content = SyncEntryContentDto(contentType = "article", contentHtml = "<p>$id</p>"),
            state = SyncEntryStateDto(inboxState = "unread", hlc = hlc),
        )

    private fun baseEntry(
        id: String,
        title: String,
        hlc: String,
        kind: String = "article",
        url: String? = null,
        mergedIntoId: String? = null,
        urlMatchKey: String? = url?.let(::canonicalizeUrlMatchKey),
    ): EntryEntity =
        EntryEntity(
            id = id,
            kind = kind,
            title = title,
            url = url,
            mergedIntoId = mergedIntoId,
            createdAt = TEST_TS,
            updatedAt = TEST_TS,
            hlc = hlc,
            urlMatchKey = urlMatchKey,
        )

    private companion object {
        private const val TEST_TS = "2026-12-17T10:00:00Z"
    }
}
