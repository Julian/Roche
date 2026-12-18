package com.grayvines.roche

import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.METADATA_KEY_EDITED_HLC
import com.grayvines.roche.core.SCHEME_DOI
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ITEM
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.canonicalizeUrlMatchKey
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.deterministicBoardId
import com.grayvines.roche.core.itemNaturalKey
import com.grayvines.roche.data.ManagedTestDatabase
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.local.BoardItemStateEntity
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionGeneratorEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ComparisonEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncBoardDto
import com.grayvines.roche.data.remote.SyncBoardItemDto
import com.grayvines.roche.data.remote.SyncBoardItemStateDto
import com.grayvines.roche.data.remote.SyncCollectionEntryDto
import com.grayvines.roche.data.remote.SyncCollectionGeneratorDto
import com.grayvines.roche.data.remote.SyncCollectionSpecDto
import com.grayvines.roche.data.remote.SyncComparisonDto
import com.grayvines.roche.data.remote.SyncConsumptionLogDto
import com.grayvines.roche.data.remote.SyncEntryContentDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncEntryStateDto
import com.grayvines.roche.data.remote.SyncFeedSourceDto
import com.grayvines.roche.data.remote.SyncTombstoneDto
import com.grayvines.roche.data.sync.PeerSyncRequestConfig
import com.grayvines.roche.data.sync.SyncEntityKind
import com.grayvines.roche.data.sync.SyncRoundCallResult
import com.grayvines.roche.data.sync.SyncTransactionContext
import com.grayvines.roche.data.sync.buildRetriedTrackedRequest
import com.grayvines.roche.data.sync.buildSinglePeerSyncResult
import com.grayvines.roche.data.sync.buildTrackedPeerSyncRequest
import com.grayvines.roche.data.sync.loadTargetedInboxEntriesByUrls
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import com.grayvines.roche.data.sync.stripEntriesFor413Retry
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryIdentifierDto
import com.grayvines.roche.model.EntryKind
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private const val TEST_NOW_ISO = "2026-12-10T12:00:00Z"
private const val TEST_HLC_BASE_MS = 1_796_904_000_000L
private const val TEST_PEER_ID = "android-batch-test"
private const val TEST_SERVER_ID = "server"

class PeerSyncBatchingAndPerfTest {

    @Test
    fun `reapplying identical PeerSyncResponseDto skips unchanged writes and table_revisions bumps`() =
        runTest {
            ManagedTestDatabase().use { db ->
                val dao = db.database.dao()
                val writeLock = db.database.writeLock
                val hlc = makeHlc(offsetMs = 1_000L)
                val response = buildFullCategorySyncResponse(hlc)

                reconcilePeerSyncResponse(
                    dao = dao,
                    response = response,
                    writeLock = writeLock,
                    localPeerId = TEST_PEER_ID,
                )
                val stampAfterFirst = dao.getRepositoryStamp()

                reconcilePeerSyncResponse(
                    dao = dao,
                    response = response,
                    writeLock = writeLock,
                    localPeerId = TEST_PEER_ID,
                )
                val stampAfterSecond = dao.getRepositoryStamp()

                assertEquals(stampAfterFirst, stampAfterSecond)
                val entry = checkNotNull(dao.getEntryById("work-art-1"))
                assertEquals(
                    canonicalizeUrlMatchKey("https://example.com/posts/batch-1"),
                    entry.urlMatchKey,
                )
                val ftsHits = dao.searchEntryFtsSnippets("Batchable*")
                assertTrue(ftsHits.any { it.entryId == "work-art-1" })
                val contentFtsHits = dao.searchContentFtsSnippets("Idempotent*")
                assertTrue(contentFtsHits.any { it.entryId == "work-art-1" })
            }
        }

    @Test
    fun `batch reconciliation preserves within-page dedup, mergedIntoId chains, and item tombstones`() =
        runTest {
            ManagedTestDatabase().use { db ->
                val dao = db.database.dao()
                val writeLock = db.database.writeLock
                val oldHlc = makeHlc(offsetMs = 1_000L)
                val newHlc = makeHlc(offsetMs = 5_000L)
                val tombHlc = makeHlc(offsetMs = 9_000L)
                val doomedUrl = "https://example.com/doomed-item"

                seedRedirectChainAndDoomedItem(dao, oldHlc, doomedUrl)

                val response =
                    buildParitySyncResponse(
                        oldHlc = oldHlc,
                        newHlc = newHlc,
                        tombHlc = tombHlc,
                        doomedUrl = doomedUrl,
                    )
                val remap =
                    reconcilePeerSyncResponse(
                        dao = dao,
                        response = response,
                        writeLock = writeLock,
                        localPeerId = TEST_PEER_ID,
                    )

                assertEquals("within-page-1", remap["within-page-2"])
                assertEquals("canon-target", remap["dup-hop-2"])
                assertNull(dao.getEntryById("within-page-2"))
                val mergedWithinPage = checkNotNull(dao.getEntryById("within-page-1"))
                assertEquals("Within-Page Updated Title", mergedWithinPage.title)
                val mergedContent = checkNotNull(dao.getEntryContentById("within-page-1"))
                assertTrue(mergedContent.contentHtml.orEmpty().contains("Longer body paragraph"))
                assertEquals("dismissed", dao.getEntryStateById("within-page-1")?.inboxState)

                val canon = checkNotNull(dao.getEntryById("canon-target"))
                assertEquals("Canonical Updated via 2-Hop Chain", canon.title)
                assertNull(dao.getEntryById("doomed-item"))
                assertNull(dao.getEntryStateById("doomed-item"))

                val boardId = deterministicBoardId("hacker_news", "top")
                assertNotNull(dao.getBoardById(boardId))
                assertEquals(1, dao.countBoardItems(boardId))
                assertEquals(
                    TEST_NOW_ISO,
                    dao.getBoardItemState(boardId, "hn-101")?.seenAt,
                )
            }
        }

    @Test
    fun `onEntityStage fires in order for non-empty categories and skips empty ones`() = runTest {
        ManagedTestDatabase().use { db ->
            val dao = db.database.dao()
            val writeLock = db.database.writeLock
            val hlc = makeHlc(offsetMs = 1_000L)

            val allStages = ArrayList<SyncEntityKind>()
            reconcilePeerSyncResponse(
                dao = dao,
                response = buildFullCategorySyncResponse(hlc),
                writeLock = writeLock,
                localPeerId = TEST_PEER_ID,
                onEntityStage = allStages::add,
            )
            assertEquals(
                listOf(
                    SyncEntityKind.DELETIONS,
                    SyncEntityKind.FEEDS,
                    SyncEntityKind.COLLECTIONS,
                    SyncEntityKind.ITEMS,
                    SyncEntityKind.MEMBERSHIPS,
                    SyncEntityKind.DIARY,
                    SyncEntityKind.RANKINGS,
                    SyncEntityKind.BOARDS,
                ),
                allStages,
            )

            val partialStages = ArrayList<SyncEntityKind>()
            reconcilePeerSyncResponse(
                dao = dao,
                response =
                    PeerSyncResponseDto(
                        serverPeerId = TEST_SERVER_ID,
                        syncSeq = 2L,
                        serverHlc = makeHlc(offsetMs = 2_000L),
                        syncTimestamp = TEST_NOW_ISO,
                        entries =
                            listOf(
                                SyncEntryRecordDto(
                                    id = "partial-item-1",
                                    kind = EntryKind.ARTICLE.wireValue,
                                    title = "Partial Item",
                                    url = "https://example.com/partial",
                                    createdAt = TEST_NOW_ISO,
                                    updatedAt = TEST_NOW_ISO,
                                    hlc = makeHlc(offsetMs = 2_000L),
                                )
                            ),
                        comparisons =
                            listOf(
                                SyncComparisonDto(
                                    id = "partial-comp-1",
                                    ts = TEST_NOW_ISO,
                                    ordering =
                                        listOf(listOf("work-art-1"), listOf("partial-item-1")),
                                    createdAt = TEST_NOW_ISO,
                                    hlc = makeHlc(offsetMs = 2_000L),
                                )
                            ),
                    ),
                writeLock = writeLock,
                localPeerId = TEST_PEER_ID,
                onEntityStage = partialStages::add,
            )
            assertEquals(listOf(SyncEntityKind.ITEMS, SyncEntityKind.RANKINGS), partialStages)

            val generatorOnlyStages = ArrayList<SyncEntityKind>()
            reconcilePeerSyncResponse(
                dao = dao,
                response =
                    PeerSyncResponseDto(
                        serverPeerId = TEST_SERVER_ID,
                        syncSeq = 3L,
                        serverHlc = makeHlc(offsetMs = 3_000L),
                        syncTimestamp = TEST_NOW_ISO,
                        collectionGenerators =
                            listOf(
                                SyncCollectionGeneratorDto(
                                    collectionId = "col-list-1",
                                    enabled = true,
                                    currentEntryId = "work-art-1",
                                    drawnAt = TEST_NOW_ISO,
                                    updatedAt = TEST_NOW_ISO,
                                    hlc = makeHlc(offsetMs = 3_000L),
                                )
                            ),
                    ),
                writeLock = writeLock,
                localPeerId = TEST_PEER_ID,
                onEntityStage = generatorOnlyStages::add,
            )
            assertEquals(listOf(SyncEntityKind.MEMBERSHIPS), generatorOnlyStages)

            val emptyStages = ArrayList<SyncEntityKind>()
            reconcilePeerSyncResponse(
                dao = dao,
                response =
                    PeerSyncResponseDto(
                        serverPeerId = TEST_SERVER_ID,
                        syncSeq = 4L,
                        serverHlc = makeHlc(offsetMs = 4_000L),
                        syncTimestamp = TEST_NOW_ISO,
                    ),
                writeLock = writeLock,
                localPeerId = TEST_PEER_ID,
                onEntityStage = emptyStages::add,
            )
            assertTrue(emptyStages.isEmpty())
        }
    }

    @Test
    fun `PeerSyncOut initial full sync tracks sentEntryIds for clean rows yet only acks dirty rows with CAS`() =
        runTest {
            ManagedTestDatabase().use { db ->
                val dao = db.database.dao()
                val writeLock = db.database.writeLock
                val sentHlc = makeHlc(offsetMs = 1_000L, node = TEST_PEER_ID)
                val newerHlc = makeHlc(offsetMs = 9_000L, node = TEST_PEER_ID)
                val cleanBoardId = deterministicBoardId("hacker_news", "top")
                val dirtyBoardId = deterministicBoardId("hacker_news", "best")

                seedCleanAndDirtyOutgoingFixture(dao, sentHlc, cleanBoardId, dirtyBoardId)

                val batch =
                    buildTrackedPeerSyncRequest(
                        dao = dao,
                        config =
                            PeerSyncRequestConfig(
                                peerId = TEST_PEER_ID,
                                deviceName = "Pixel",
                                sinceSeq = 0L,
                            ),
                    )

                assertTrue("entry-clean" in batch.sentEntryIds)
                assertTrue("entry-dirty-ack" in batch.sentEntryIds)
                assertTrue("entry-dirty-cas" in batch.sentEntryIds)
                assertFalse("entry-clean" in batch.sentEntryHlcById)
                assertEquals(sentHlc, batch.sentEntryHlcById["entry-dirty-ack"])
                assertEquals(sentHlc, batch.sentEntryHlcById["entry-dirty-cas"])
                assertFalse("entry-clean" in batch.sentStateHlcById)
                assertEquals(sentHlc, batch.sentStateHlcById["entry-dirty-ack"])
                assertFalse("feed-clean" in batch.sentFeedSourceVersionById)
                assertTrue("feed-dirty" in batch.sentFeedSourceVersionById)
                assertFalse("col-clean" to "entry-clean" in batch.sentMembershipHlcByKey)
                assertTrue("col-clean" to "entry-dirty-ack" in batch.sentMembershipHlcByKey)
                assertFalse("col-clean" in batch.sentGeneratorHlcById)
                assertTrue("col-dirty" in batch.sentGeneratorHlcById)
                assertFalse("log-clean" in batch.sentLogHlcById)
                assertTrue("log-dirty" in batch.sentLogHlcById)
                assertFalse("comp-clean" in batch.sentComparisonHlcById)
                assertTrue("comp-dirty" in batch.sentComparisonHlcById)
                val cleanTombKey =
                    TOMBSTONE_ENTITY_ITEM to "manual\u0000https://example.com/t-clean"
                val dirtyTombKey =
                    TOMBSTONE_ENTITY_ITEM to "manual\u0000https://example.com/t-dirty"
                assertFalse(cleanTombKey in batch.sentTombstoneHlcByKey)
                assertTrue(dirtyTombKey in batch.sentTombstoneHlcByKey)
                assertFalse(cleanBoardId in batch.sentBoardVersionById)
                assertFalse(cleanBoardId in batch.sentBoardSnapshotHlcById)
                assertTrue(cleanBoardId in batch.sentBoardSnapshotIds)
                assertTrue(dirtyBoardId in batch.sentBoardVersionById)
                assertTrue(dirtyBoardId in batch.sentBoardSnapshotHlcById)
                assertTrue(dirtyBoardId in batch.sentBoardSnapshotIds)
                assertFalse(cleanBoardId to "item-clean" in batch.sentBoardItemStateHlcByKey)
                assertTrue(dirtyBoardId to "item-dirty" in batch.sentBoardItemStateHlcByKey)

                // Simulate a concurrent local edit on entry-dirty-cas and dirtyBoardId before ack.
                val concurrentEntry =
                    checkNotNull(dao.getEntryById("entry-dirty-cas"))
                        .copy(title = "Edited Mid-Flight", hlc = newerHlc, isLocalDirty = true)
                dao.upsertEntry(concurrentEntry)
                val concurrentBoard =
                    checkNotNull(dao.getBoardById(dirtyBoardId))
                        .copy(
                            title = "Edited Board Mid-Flight",
                            hlc = newerHlc,
                            isLocalDirty = true,
                        )
                dao.upsertBoard(concurrentBoard)

                reconcilePeerSyncResponse(
                    dao = dao,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = TEST_SERVER_ID,
                            syncSeq = 10L,
                            serverHlc = sentHlc,
                            syncTimestamp = TEST_NOW_ISO,
                        ),
                    writeLock = writeLock,
                    localPeerId = TEST_PEER_ID,
                    sentBatch = batch,
                )

                assertFalse(checkNotNull(dao.getEntryById("entry-dirty-ack")).isLocalDirty)
                assertTrue(checkNotNull(dao.getEntryById("entry-dirty-cas")).isLocalDirty)
                assertFalse(checkNotNull(dao.getEntryStateById("entry-dirty-ack")).isLocalDirty)
                assertFalse(checkNotNull(dao.getFeedSourceById("feed-dirty")).isLocalDirty)
                assertFalse(
                    checkNotNull(dao.getCollectionEntry("col-clean", "entry-dirty-ack"))
                        .isLocalDirty
                )
                assertFalse(checkNotNull(dao.getCollectionGenerator("col-dirty")).isLocalDirty)
                assertFalse(checkNotNull(dao.getConsumptionLogById("log-dirty")).isLocalDirty)
                assertFalse(checkNotNull(dao.getComparisonById("comp-dirty")).isLocalDirty)
                assertFalse(
                    checkNotNull(
                            dao.getTombstone(
                                TOMBSTONE_ENTITY_ITEM,
                                "manual\u0000https://example.com/t-dirty",
                            )
                        )
                        .isLocalDirty
                )
                val postDirtyBoard = checkNotNull(dao.getBoardById(dirtyBoardId))
                assertTrue(postDirtyBoard.isLocalDirty)
                assertFalse(postDirtyBoard.isSnapshotDirty)
                assertFalse(
                    checkNotNull(dao.getBoardItemState(dirtyBoardId, "item-dirty")).isLocalDirty
                )
            }
        }

    @Test
    fun `batch work-entry reconcile chunks more than 500 entries and skips writes on replay`() =
        runTest {
            ManagedTestDatabase().use { db ->
                val dao = db.database.dao()
                val writeLock = db.database.writeLock
                val hlc = makeHlc(offsetMs = 2_000L)
                val count = 520
                val incomingEntries =
                    (1..count).map { idx ->
                        val url = "https://example.com/bulk/article-$idx"
                        SyncEntryRecordDto(
                            id = "bulk-work-$idx",
                            kind = EntryKind.ARTICLE.wireValue,
                            title = "Bulk Article $idx",
                            url = url,
                            summary = "Summary for article $idx",
                            identifiers = listOf(EntryIdentifierDto("url", url)),
                            createdAt = TEST_NOW_ISO,
                            updatedAt = TEST_NOW_ISO,
                            hlc = hlc,
                            content =
                                SyncEntryContentDto(
                                    contentType = "article",
                                    contentHtml = "<p>Body $idx</p>",
                                ),
                            state =
                                SyncEntryStateDto(
                                    inboxState = "unread",
                                    progress = 0.1,
                                    interactionUpdatedAt = TEST_NOW_ISO,
                                    hlc = hlc,
                                ),
                        )
                    }
                val response =
                    PeerSyncResponseDto(
                        serverPeerId = TEST_SERVER_ID,
                        syncSeq = 20L,
                        serverHlc = hlc,
                        syncTimestamp = TEST_NOW_ISO,
                        entries = incomingEntries,
                    )

                reconcilePeerSyncResponse(
                    dao = dao,
                    response = response,
                    writeLock = writeLock,
                    localPeerId = TEST_PEER_ID,
                )
                assertEquals(
                    canonicalizeUrlMatchKey("https://example.com/bulk/article-520"),
                    dao.getEntryById("bulk-work-520")?.urlMatchKey,
                )
                assertEquals("<p>Body 1</p>", dao.getEntryContentById("bulk-work-1")?.contentHtml)
                assertEquals("unread", dao.getEntryStateById("bulk-work-520")?.inboxState)

                val stampBeforeReplay = dao.getRepositoryStamp()
                reconcilePeerSyncResponse(
                    dao = dao,
                    response = response,
                    writeLock = writeLock,
                    localPeerId = TEST_PEER_ID,
                )
                assertEquals(stampBeforeReplay, dao.getRepositoryStamp())
            }
        }

    @Test
    fun `initial full sync 413 retry defers clean board snapshots, comparisons, and memberships for drain`() =
        runTest {
            ManagedTestDatabase().use { db ->
                val dao = db.database.dao()
                val writeLock = db.database.writeLock
                val sentHlc = makeHlc(offsetMs = 1_000L, node = TEST_PEER_ID)
                val cleanBoardId = deterministicBoardId("hacker_news", "top")
                seedCleanFullSync413Fixture(dao, sentHlc, cleanBoardId)

                val originalTracked =
                    buildTrackedPeerSyncRequest(
                        dao = dao,
                        config =
                            PeerSyncRequestConfig(
                                peerId = TEST_PEER_ID,
                                deviceName = "Pixel",
                                sinceSeq = 0L,
                            ),
                    )
                assertTrue(originalTracked.markDeferredRowsDirty)
                assertTrue(cleanBoardId in originalTracked.sentBoardSnapshotIds)
                assertFalse(cleanBoardId in originalTracked.sentBoardSnapshotHlcById)
                assertTrue(originalTracked.request.comparisons.any { it.id == "comp-413-clean" })
                assertFalse("comp-413-clean" in originalTracked.sentComparisonHlcById)
                assertTrue(
                    originalTracked.request.collectionEntries.any {
                        it.collectionId == "col-413-clean" && it.entryId == "e-413-1"
                    }
                )
                assertFalse("col-413-clean" to "e-413-1" in originalTracked.sentMembershipHlcByKey)

                val retried = stripEntriesFor413Retry(originalTracked.request)
                val effectiveTracked = buildRetriedTrackedRequest(originalTracked, retried)
                val emptyResponse =
                    PeerSyncResponseDto(
                        serverPeerId = TEST_SERVER_ID,
                        syncSeq = 12L,
                        serverHlc = sentHlc,
                        syncTimestamp = TEST_NOW_ISO,
                    )
                val roundResult =
                    buildSinglePeerSyncResult(
                        originalTracked = originalTracked,
                        effectiveTracked = effectiveTracked,
                        roundCall =
                            SyncRoundCallResult(
                                response = emptyResponse,
                                retriedRequestAfter413 = retried,
                            ),
                    )

                assertTrue(cleanBoardId in effectiveTracked.deferredOverflow.boardSnapshotIds)
                assertTrue("comp-413-clean" in effectiveTracked.deferredOverflow.comparisonIds)
                assertTrue(
                    "col-413-clean" to "e-413-1" in effectiveTracked.deferredOverflow.membershipKeys
                )
                assertTrue("col-413-clean" in effectiveTracked.deferredOverflow.generatorIds)
                assertTrue("log-413-clean" in effectiveTracked.deferredOverflow.logIds)
                assertTrue(cleanBoardId in roundResult.droppedBoardSnapshotIdsOn413)
                assertTrue(roundResult.sentBoardSnapshotIds.isEmpty())
                assertTrue(cleanBoardId in roundResult.deferredBoardSnapshotIds)
                assertTrue(roundResult.hasMoreDeferredOverflow)

                reconcilePeerSyncResponse(
                    dao = dao,
                    response = emptyResponse,
                    writeLock = writeLock,
                    localPeerId = TEST_PEER_ID,
                    sentBatch = effectiveTracked,
                )

                assertTrue(checkNotNull(dao.getBoardById(cleanBoardId)).isSnapshotDirty)
                assertTrue(checkNotNull(dao.getComparisonById("comp-413-clean")).isLocalDirty)
                assertTrue(
                    checkNotNull(dao.getCollectionEntry("col-413-clean", "e-413-1")).isLocalDirty
                )
                assertTrue(checkNotNull(dao.getCollectionGenerator("col-413-clean")).isLocalDirty)
                assertTrue(checkNotNull(dao.getConsumptionLogById("log-413-clean")).isLocalDirty)
                assertTrue(checkNotNull(dao.getEntryById("e-413-1")).isLocalDirty)

                val followUp =
                    buildTrackedPeerSyncRequest(
                        dao = dao,
                        config =
                            PeerSyncRequestConfig(
                                peerId = TEST_PEER_ID,
                                deviceName = "Pixel",
                                sinceSeq = 12L,
                                forcedEntryIds = roundResult.byteOverflowEntryIds,
                            ),
                    )
                assertTrue(cleanBoardId in followUp.sentBoardSnapshotIds)
                assertEquals(
                    1,
                    followUp.request.boards.single { it.id == cleanBoardId }.snapshotItems?.size,
                )
                assertTrue(followUp.request.comparisons.any { it.id == "comp-413-clean" })
                assertTrue(
                    followUp.request.collectionEntries.any {
                        it.collectionId == "col-413-clean" && it.entryId == "e-413-1"
                    }
                )
                assertTrue(
                    followUp.request.collectionGenerators.any { it.collectionId == "col-413-clean" }
                )
                assertTrue(followUp.request.consumptionLog.any { it.id == "log-413-clean" })
            }
        }

    @Test
    fun `targeted inbox URL lookup and tombstones handle variants, URL aliases, null urlMatchKey, and feed detach`() =
        runTest {
            ManagedTestDatabase().use { db ->
                val dao = db.database.dao()
                val writeLock = db.database.writeLock
                val oldHlc = makeHlc(offsetMs = 1_000L)
                val tombHlc = makeHlc(offsetMs = 5_000L)
                seedTargetedTombstoneLookupFixture(dao, oldHlc, tombHlc)

                assertNull(dao.getEntryById("null-key-entry")?.urlMatchKey)

                val variantLookup =
                    loadTargetedInboxEntriesByUrls(
                        dao = dao,
                        canonUrls =
                            setOf(
                                canonicalizeSyncUrl(
                                    "http://www.EXAMPLE.COM/variant-story?utm_source=hn&utm_medium=rss"
                                ),
                                canonicalizeSyncUrl("https://example.com/aliased-link"),
                                canonicalizeSyncUrl(
                                    "http://www.example.com/null-match-key/?utm_source=feed"
                                ),
                            ),
                    )
                assertTrue("variant-entry" in variantLookup.entriesById)
                assertTrue("alias-entry" in variantLookup.entriesById)
                assertTrue("null-key-entry" in variantLookup.entriesById)
                assertEquals(
                    "alias-entry",
                    variantLookup.urlIdentOwnerByCanonUrl[
                            canonicalizeSyncUrl("https://example.com/aliased-link")],
                )

                // Reusing a SyncTransactionContext scans NULL-urlMatchKey entries at most once
                // across repeated targeted URL lookups in the same sync page transaction.
                var nullMatchKeyScans = 0
                val countingDao =
                    object : RocheDao by dao {
                        override suspend fun getInboxStateEntriesWithNullUrlMatchKey():
                            List<EntryEntity> {
                            nullMatchKeyScans += 1
                            return dao.getInboxStateEntriesWithNullUrlMatchKey()
                        }
                    }
                val txCtx =
                    SyncTransactionContext(
                        dao = countingDao,
                        serverNode = TEST_SERVER_ID,
                        localPeerId = TEST_PEER_ID,
                        nowIso = TEST_NOW_ISO,
                        nowMs = 1_795_000_000_000L,
                    )
                val firstTxLookup =
                    loadTargetedInboxEntriesByUrls(
                        dao = countingDao,
                        canonUrls =
                            setOf(canonicalizeSyncUrl("https://example.com/null-match-key")),
                        txCtx = txCtx,
                    )
                val secondTxLookup =
                    loadTargetedInboxEntriesByUrls(
                        dao = countingDao,
                        canonUrls =
                            setOf(
                                canonicalizeSyncUrl(
                                    "http://www.example.com/null-match-key/?utm_source=feed"
                                )
                            ),
                        txCtx = txCtx,
                    )
                assertTrue("null-key-entry" in firstTxLookup.entriesById)
                assertTrue("null-key-entry" in secondTxLookup.entriesById)
                assertEquals(1, nullMatchKeyScans)

                reconcilePeerSyncResponse(
                    dao = dao,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = TEST_SERVER_ID,
                            syncSeq = 30L,
                            serverHlc = tombHlc,
                            syncTimestamp = TEST_NOW_ISO,
                            tombstones =
                                listOf(
                                    SyncTombstoneDto(
                                        entityType = TOMBSTONE_ENTITY_ITEM,
                                        naturalKey =
                                            itemNaturalKey(
                                                null,
                                                "https://EXAMPLE.COM/variant-story/",
                                            ),
                                        deletedAt = TEST_NOW_ISO,
                                        hlc = tombHlc,
                                    ),
                                    SyncTombstoneDto(
                                        entityType = TOMBSTONE_ENTITY_ITEM,
                                        naturalKey =
                                            itemNaturalKey(
                                                null,
                                                "https://example.com/aliased-link",
                                            ),
                                        deletedAt = TEST_NOW_ISO,
                                        hlc = tombHlc,
                                    ),
                                    SyncTombstoneDto(
                                        entityType = TOMBSTONE_ENTITY_ITEM,
                                        naturalKey =
                                            itemNaturalKey(
                                                null,
                                                "https://example.com/null-match-key",
                                            ),
                                        deletedAt = TEST_NOW_ISO,
                                        hlc = tombHlc,
                                    ),
                                ),
                        ),
                    writeLock = writeLock,
                    localPeerId = TEST_PEER_ID,
                )
                assertNull(dao.getEntryById("variant-entry"))
                assertNull(dao.getEntryById("alias-entry"))
                assertNull(dao.getEntryById("null-key-entry"))

                // Delta page with ONLY a collection_entry tombstone detaching a feed item must
                // still enforce the pre-existing local manual item tombstone.
                reconcilePeerSyncResponse(
                    dao = dao,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = TEST_SERVER_ID,
                            syncSeq = 31L,
                            serverHlc = tombHlc,
                            syncTimestamp = TEST_NOW_ISO,
                            tombstones =
                                listOf(
                                    SyncTombstoneDto(
                                        entityType = TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                                        naturalKey =
                                            collectionEntryNaturalKey(
                                                "feed-detach",
                                                "detached-item",
                                            ),
                                        deletedAt = TEST_NOW_ISO,
                                        hlc = tombHlc,
                                    )
                                ),
                        ),
                    writeLock = writeLock,
                    localPeerId = TEST_PEER_ID,
                )
                assertNull(dao.getCollectionEntry("feed-detach", "detached-item"))
                assertNull(dao.getEntryById("detached-item"))
                assertNull(dao.getEntryStateById("detached-item"))
            }
        }

    @Test
    fun `same-page INCOMING_EDIT frees doi and url identifiers for another entry while preserving aliases`() =
        runTest {
            ManagedTestDatabase().use { db ->
                val dao = db.database.dao()
                val writeLock = db.database.writeLock
                val oldHlc = makeHlc(offsetMs = 1_000L)
                val editHlc = makeHlc(offsetMs = 6_000L)
                val freedDoi = "10.1234/freed-doi"
                val freedUrl = "https://example.com/freed-url"
                val keptAliasUrl = "https://example.com/kept-alias"
                val newUrlA = "https://example.com/new-url-a"

                dao.upsertEntry(
                    EntryEntity(
                        id = "entry-a",
                        kind = EntryKind.ARTICLE.wireValue,
                        title = "Original Entry A",
                        url = freedUrl,
                        createdAt = TEST_NOW_ISO,
                        updatedAt = TEST_NOW_ISO,
                        hlc = oldHlc,
                    )
                )
                dao.insertEntryIdentifiersIgnore(
                    listOf(
                        EntryIdentifierEntity(SCHEME_DOI, freedDoi, "entry-a"),
                        EntryIdentifierEntity("url", freedUrl, "entry-a"),
                        EntryIdentifierEntity("url", keptAliasUrl, "entry-a"),
                    )
                )

                val remap =
                    reconcilePeerSyncResponse(
                        dao = dao,
                        response =
                            PeerSyncResponseDto(
                                serverPeerId = TEST_SERVER_ID,
                                syncSeq = 40L,
                                serverHlc = editHlc,
                                syncTimestamp = TEST_NOW_ISO,
                                entries =
                                    listOf(
                                        SyncEntryRecordDto(
                                            id = "entry-a",
                                            kind = EntryKind.ARTICLE.wireValue,
                                            title = "Edited Entry A",
                                            url = newUrlA,
                                            metadata =
                                                buildJsonObject {
                                                    put(METADATA_KEY_EDITED_HLC, editHlc)
                                                },
                                            identifiers = emptyList(),
                                            createdAt = TEST_NOW_ISO,
                                            updatedAt = TEST_NOW_ISO,
                                            hlc = editHlc,
                                        ),
                                        SyncEntryRecordDto(
                                            id = "entry-b",
                                            kind = EntryKind.ARTICLE.wireValue,
                                            title = "Entry B Claiming Freed Idents",
                                            url = freedUrl,
                                            identifiers =
                                                listOf(
                                                    EntryIdentifierDto(SCHEME_DOI, freedDoi),
                                                    EntryIdentifierDto("url", freedUrl),
                                                ),
                                            createdAt = TEST_NOW_ISO,
                                            updatedAt = TEST_NOW_ISO,
                                            hlc = editHlc,
                                        ),
                                    ),
                            ),
                        writeLock = writeLock,
                        localPeerId = TEST_PEER_ID,
                    )

                assertNull(remap["entry-b"])
                assertNotNull(dao.getEntryById("entry-b"))
                assertEquals("entry-b", dao.getEntryIdByIdentifier(SCHEME_DOI, freedDoi))
                assertEquals("entry-b", dao.getEntryIdByIdentifier("url", freedUrl))
                assertEquals("entry-a", dao.getEntryIdByIdentifier("url", newUrlA))
                assertEquals("entry-a", dao.getEntryIdByIdentifier("url", keptAliasUrl))
                assertTrue(dao.getIdentifiersForEntry("entry-a").none { it.scheme == SCHEME_DOI })
            }
        }

    @Test
    fun `PeerSyncInBoards applies boardItemStates for pre-existing local board absent from response boards`() =
        runTest {
            ManagedTestDatabase().use { db ->
                val dao = db.database.dao()
                val writeLock = db.database.writeLock
                val oldHlc = makeHlc(offsetMs = 1_000L)
                val newHlc = makeHlc(offsetMs = 7_000L)
                val boardId = deterministicBoardId("hacker_news", "ask")
                seedPreExistingLocalBoardFixture(dao, boardId, oldHlc)

                val statesOnlyResponse =
                    PeerSyncResponseDto(
                        serverPeerId = TEST_SERVER_ID,
                        syncSeq = 50L,
                        serverHlc = newHlc,
                        syncTimestamp = TEST_NOW_ISO,
                        boards = emptyList(),
                        boardItemStates =
                            listOf(
                                SyncBoardItemStateDto(
                                    boardId = boardId,
                                    externalId = "ask-42",
                                    seenAt = TEST_NOW_ISO,
                                    dismissedAt = TEST_NOW_ISO,
                                    lastSeenInSnapshotAt = TEST_NOW_ISO,
                                    updatedAt = TEST_NOW_ISO,
                                    hlc = newHlc,
                                ),
                                SyncBoardItemStateDto(
                                    boardId = boardId,
                                    externalId = "ask-99",
                                    seenAt = TEST_NOW_ISO,
                                    lastSeenInSnapshotAt = TEST_NOW_ISO,
                                    updatedAt = TEST_NOW_ISO,
                                    hlc = newHlc,
                                ),
                                SyncBoardItemStateDto(
                                    boardId = "unknown-board-id",
                                    externalId = "ghost-1",
                                    seenAt = TEST_NOW_ISO,
                                    lastSeenInSnapshotAt = TEST_NOW_ISO,
                                    updatedAt = TEST_NOW_ISO,
                                    hlc = newHlc,
                                ),
                            ),
                    )
                val stages = ArrayList<SyncEntityKind>()
                reconcilePeerSyncResponse(
                    dao = dao,
                    response = statesOnlyResponse,
                    writeLock = writeLock,
                    localPeerId = TEST_PEER_ID,
                    onEntityStage = stages::add,
                )

                assertEquals(listOf(SyncEntityKind.BOARDS), stages)
                val updated = checkNotNull(dao.getBoardItemState(boardId, "ask-42"))
                assertEquals(TEST_NOW_ISO, updated.seenAt)
                assertEquals(TEST_NOW_ISO, updated.dismissedAt)
                assertEquals(newHlc, updated.hlc)
                val inserted = checkNotNull(dao.getBoardItemState(boardId, "ask-99"))
                assertEquals(TEST_NOW_ISO, inserted.seenAt)
                assertNull(dao.getBoardItemState("unknown-board-id", "ghost-1"))

                val stampAfterFirst = dao.getRepositoryStamp()
                reconcilePeerSyncResponse(
                    dao = dao,
                    response = statesOnlyResponse,
                    writeLock = writeLock,
                    localPeerId = TEST_PEER_ID,
                )
                assertEquals(stampAfterFirst, dao.getRepositoryStamp())
            }
        }
}

private fun makeHlc(offsetMs: Long, node: String = TEST_SERVER_ID): String =
    HlcTimestamp.create(TEST_HLC_BASE_MS + offsetMs, 0, node).encode()

private fun buildFullCategorySyncResponse(hlc: String): PeerSyncResponseDto {
    val boardId = deterministicBoardId("hacker_news", "top")
    return PeerSyncResponseDto(
        serverPeerId = TEST_SERVER_ID,
        syncSeq = 1L,
        serverHlc = hlc,
        syncTimestamp = TEST_NOW_ISO,
        tombstones =
            listOf(
                SyncTombstoneDto(
                    entityType = TOMBSTONE_ENTITY_ITEM,
                    naturalKey = itemNaturalKey(null, "https://example.com/nonexistent-tomb"),
                    deletedAt = TEST_NOW_ISO,
                    hlc = hlc,
                )
            ),
        entries =
            listOf(
                SyncEntryRecordDto(
                    id = "feed-1",
                    kind = EntryKind.PUBLICATION.wireValue,
                    title = "Example Blog",
                    url = "https://example.com/",
                    createdAt = TEST_NOW_ISO,
                    updatedAt = TEST_NOW_ISO,
                    hlc = hlc,
                    feedSource =
                        SyncFeedSourceDto(
                            feedUrl = "https://example.com/rss.xml",
                            siteUrl = "https://example.com/",
                            feedTitle = "Example Blog",
                            hlc = hlc,
                        ),
                ),
                SyncEntryRecordDto(
                    id = "col-list-1",
                    kind = EntryKind.COLLECTION.wireValue,
                    title = "Reading List",
                    createdAt = TEST_NOW_ISO,
                    updatedAt = TEST_NOW_ISO,
                    hlc = hlc,
                    collectionSpec =
                        SyncCollectionSpecDto(
                            slug = "reading-list",
                            role = CollectionRole.LIST.wireValue,
                            color = "#336699",
                        ),
                ),
                SyncEntryRecordDto(
                    id = "work-art-1",
                    kind = EntryKind.ARTICLE.wireValue,
                    title = "Batchable Sync Article",
                    url = "https://example.com/posts/batch-1",
                    summary = "Batch summary",
                    identifiers =
                        listOf(EntryIdentifierDto("url", "https://example.com/posts/batch-1")),
                    createdAt = TEST_NOW_ISO,
                    updatedAt = TEST_NOW_ISO,
                    hlc = hlc,
                    content =
                        SyncEntryContentDto(
                            contentType = "article",
                            contentHtml = "<p>Idempotent batch content body.</p>",
                        ),
                    state =
                        SyncEntryStateDto(
                            inboxState = "unread",
                            progress = 0.25,
                            interactionUpdatedAt = TEST_NOW_ISO,
                            hlc = hlc,
                        ),
                ),
                SyncEntryRecordDto(
                    id = "work-art-2",
                    kind = EntryKind.ARTICLE.wireValue,
                    title = "Second Article",
                    url = "https://example.com/posts/batch-2",
                    createdAt = TEST_NOW_ISO,
                    updatedAt = TEST_NOW_ISO,
                    hlc = hlc,
                ),
            ),
        collectionEntries =
            listOf(
                SyncCollectionEntryDto(
                    collectionId = "col-list-1",
                    entryId = "work-art-1",
                    position = 1.0,
                    addedAt = TEST_NOW_ISO,
                    hlc = hlc,
                )
            ),
        collectionGenerators =
            listOf(
                SyncCollectionGeneratorDto(
                    collectionId = "col-list-1",
                    enabled = true,
                    currentEntryId = "work-art-1",
                    drawnAt = TEST_NOW_ISO,
                    updatedAt = TEST_NOW_ISO,
                    hlc = hlc,
                )
            ),
        consumptionLog =
            listOf(
                SyncConsumptionLogDto(
                    id = "log-batch-1",
                    entryId = "work-art-2",
                    ts = TEST_NOW_ISO,
                    status = ConsumptionStatus.CONSUMED.wireValue,
                    notes = "Great read",
                    createdAt = TEST_NOW_ISO,
                    hlc = hlc,
                )
            ),
        comparisons =
            listOf(
                SyncComparisonDto(
                    id = "comp-batch-1",
                    ts = TEST_NOW_ISO,
                    ordering = listOf(listOf("work-art-1"), listOf("work-art-2")),
                    createdAt = TEST_NOW_ISO,
                    hlc = hlc,
                )
            ),
        boards =
            listOf(
                SyncBoardDto(
                    id = boardId,
                    adapterType = "hacker_news",
                    sourceKey = "top",
                    sourceUrl = "https://news.ycombinator.com/",
                    title = "HN Top",
                    snapshotFetchedAt = TEST_NOW_ISO,
                    snapshotHlc = hlc,
                    createdAt = TEST_NOW_ISO,
                    updatedAt = TEST_NOW_ISO,
                    hlc = hlc,
                    snapshotItems =
                        listOf(
                            SyncBoardItemDto(
                                externalId = "hn-1",
                                rank = 1,
                                title = "Story One",
                                url = "https://example.com/story-1",
                                fetchedAt = TEST_NOW_ISO,
                            )
                        ),
                )
            ),
        boardItemStates =
            listOf(
                SyncBoardItemStateDto(
                    boardId = boardId,
                    externalId = "hn-1",
                    seenAt = TEST_NOW_ISO,
                    lastSeenInSnapshotAt = TEST_NOW_ISO,
                    updatedAt = TEST_NOW_ISO,
                    hlc = hlc,
                )
            ),
    )
}

private suspend fun seedRedirectChainAndDoomedItem(
    dao: RocheDao,
    oldHlc: String,
    doomedUrl: String,
) {
    dao.upsertEntries(
        listOf(
            EntryEntity(
                id = "canon-target",
                kind = EntryKind.BOOK.wireValue,
                title = "Canonical Original",
                createdAt = TEST_NOW_ISO,
                updatedAt = TEST_NOW_ISO,
                hlc = oldHlc,
            ),
            EntryEntity(
                id = "dup-hop-1",
                kind = EntryKind.BOOK.wireValue,
                title = "Dup Hop 1",
                mergedIntoId = "canon-target",
                createdAt = TEST_NOW_ISO,
                updatedAt = TEST_NOW_ISO,
                hlc = oldHlc,
            ),
            EntryEntity(
                id = "dup-hop-2",
                kind = EntryKind.BOOK.wireValue,
                title = "Dup Hop 2",
                mergedIntoId = "dup-hop-1",
                createdAt = TEST_NOW_ISO,
                updatedAt = TEST_NOW_ISO,
                hlc = oldHlc,
            ),
            EntryEntity(
                id = "doomed-item",
                kind = EntryKind.ARTICLE.wireValue,
                title = "Doomed Article",
                url = doomedUrl,
                createdAt = TEST_NOW_ISO,
                updatedAt = TEST_NOW_ISO,
                hlc = oldHlc,
            ),
        )
    )
    dao.upsertEntryState(
        EntryStateEntity(
            entryId = "doomed-item",
            inboxState = "unread",
            updatedAt = TEST_NOW_ISO,
            hlc = oldHlc,
        )
    )
}

private fun buildParitySyncResponse(
    oldHlc: String,
    newHlc: String,
    tombHlc: String,
    doomedUrl: String,
): PeerSyncResponseDto {
    val boardId = deterministicBoardId("hacker_news", "top")
    return PeerSyncResponseDto(
        serverPeerId = TEST_SERVER_ID,
        syncSeq = 5L,
        serverHlc = tombHlc,
        syncTimestamp = TEST_NOW_ISO,
        tombstones =
            listOf(
                SyncTombstoneDto(
                    entityType = TOMBSTONE_ENTITY_ITEM,
                    naturalKey = itemNaturalKey(null, doomedUrl),
                    deletedAt = TEST_NOW_ISO,
                    hlc = tombHlc,
                )
            ),
        entries =
            listOf(
                SyncEntryRecordDto(
                    id = "within-page-1",
                    kind = EntryKind.ARTICLE.wireValue,
                    title = "Within-Page Initial",
                    url = "https://example.com/same-story",
                    identifiers =
                        listOf(EntryIdentifierDto("url", "https://example.com/same-story")),
                    createdAt = TEST_NOW_ISO,
                    updatedAt = TEST_NOW_ISO,
                    hlc = oldHlc,
                    content =
                        SyncEntryContentDto(
                            contentType = "article",
                            contentHtml = "<p>Short</p>",
                        ),
                    state =
                        SyncEntryStateDto(
                            inboxState = "unread",
                            interactionUpdatedAt = TEST_NOW_ISO,
                            hlc = oldHlc,
                        ),
                ),
                SyncEntryRecordDto(
                    id = "within-page-2",
                    kind = EntryKind.ARTICLE.wireValue,
                    title = "Within-Page Updated Title",
                    url = "https://example.com/same-story",
                    identifiers =
                        listOf(EntryIdentifierDto("url", "https://example.com/same-story")),
                    createdAt = TEST_NOW_ISO,
                    updatedAt = TEST_NOW_ISO,
                    hlc = newHlc,
                    content =
                        SyncEntryContentDto(
                            contentType = "article",
                            contentHtml = "<p>Longer body paragraph for richer merge check.</p>",
                        ),
                    state =
                        SyncEntryStateDto(
                            inboxState = "dismissed",
                            interactionUpdatedAt = TEST_NOW_ISO,
                            hlc = newHlc,
                        ),
                ),
                SyncEntryRecordDto(
                    id = "dup-hop-2",
                    kind = EntryKind.BOOK.wireValue,
                    title = "Canonical Updated via 2-Hop Chain",
                    createdAt = TEST_NOW_ISO,
                    updatedAt = TEST_NOW_ISO,
                    hlc = newHlc,
                ),
            ),
        boards =
            listOf(
                SyncBoardDto(
                    id = boardId,
                    adapterType = "hacker_news",
                    sourceKey = "top",
                    sourceUrl = "https://news.ycombinator.com/",
                    title = "HN Top",
                    snapshotFetchedAt = TEST_NOW_ISO,
                    snapshotHlc = newHlc,
                    createdAt = TEST_NOW_ISO,
                    updatedAt = TEST_NOW_ISO,
                    hlc = newHlc,
                    snapshotItems =
                        listOf(
                            SyncBoardItemDto(
                                externalId = "hn-101",
                                rank = 1,
                                title = "Parity Story",
                                url = "https://example.com/parity-story",
                                fetchedAt = TEST_NOW_ISO,
                            )
                        ),
                )
            ),
        boardItemStates =
            listOf(
                SyncBoardItemStateDto(
                    boardId = boardId,
                    externalId = "hn-101",
                    seenAt = TEST_NOW_ISO,
                    lastSeenInSnapshotAt = TEST_NOW_ISO,
                    updatedAt = TEST_NOW_ISO,
                    hlc = newHlc,
                )
            ),
    )
}

private suspend fun seedCleanAndDirtyOutgoingFixture(
    dao: RocheDao,
    sentHlc: String,
    cleanBoardId: String,
    dirtyBoardId: String,
) {
    dao.upsertEntries(
        listOf(
            EntryEntity(
                id = "entry-clean",
                kind = EntryKind.ARTICLE.wireValue,
                title = "Clean Entry",
                url = "https://example.com/clean",
                createdAt = TEST_NOW_ISO,
                updatedAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = false,
            ),
            EntryEntity(
                id = "entry-dirty-ack",
                kind = EntryKind.ARTICLE.wireValue,
                title = "Dirty Ack Entry",
                url = "https://example.com/dirty-ack",
                createdAt = TEST_NOW_ISO,
                updatedAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = true,
            ),
            EntryEntity(
                id = "entry-dirty-cas",
                kind = EntryKind.ARTICLE.wireValue,
                title = "Dirty CAS Entry",
                url = "https://example.com/dirty-cas",
                createdAt = TEST_NOW_ISO,
                updatedAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = true,
            ),
            EntryEntity(
                id = "feed-clean",
                kind = EntryKind.PUBLICATION.wireValue,
                title = "Clean Feed",
                url = "https://example.com/clean-feed",
                createdAt = TEST_NOW_ISO,
                updatedAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = false,
            ),
            EntryEntity(
                id = "feed-dirty",
                kind = EntryKind.PUBLICATION.wireValue,
                title = "Dirty Feed",
                url = "https://example.com/dirty-feed",
                createdAt = TEST_NOW_ISO,
                updatedAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = true,
            ),
            EntryEntity(
                id = "col-clean",
                kind = EntryKind.COLLECTION.wireValue,
                title = "Clean List",
                createdAt = TEST_NOW_ISO,
                updatedAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = false,
            ),
            EntryEntity(
                id = "col-dirty",
                kind = EntryKind.COLLECTION.wireValue,
                title = "Dirty List",
                createdAt = TEST_NOW_ISO,
                updatedAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = true,
            ),
        )
    )
    dao.upsertEntryContent(EntryContentEntity(entryId = "entry-clean", contentHtml = "<p>c</p>"))
    dao.insertEntryStatesIgnore(
        listOf(
            EntryStateEntity(
                entryId = "entry-clean",
                inboxState = "unread",
                updatedAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = false,
            ),
            EntryStateEntity(
                entryId = "entry-dirty-ack",
                inboxState = "unread",
                updatedAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = true,
            ),
        )
    )
    dao.upsertFeedSources(
        listOf(
            FeedSourceEntity(
                collectionId = "feed-clean",
                feedUrl = "https://example.com/clean.xml",
                feedTitle = "Clean Feed",
                hlc = sentHlc,
                isLocalDirty = false,
            ),
            FeedSourceEntity(
                collectionId = "feed-dirty",
                feedUrl = "https://example.com/dirty.xml",
                feedTitle = "Dirty Feed",
                hlc = sentHlc,
                isLocalDirty = true,
            ),
        )
    )
    dao.insertCollectionSpecsIgnore(
        listOf(
            CollectionSpecEntity(collectionId = "feed-clean", role = "feed"),
            CollectionSpecEntity(collectionId = "feed-dirty", role = "feed"),
            CollectionSpecEntity(collectionId = "col-clean", slug = "clean-list", role = "list"),
            CollectionSpecEntity(collectionId = "col-dirty", slug = "dirty-list", role = "list"),
        )
    )
    dao.upsertCollectionEntries(
        listOf(
            CollectionEntryEntity(
                collectionId = "col-clean",
                entryId = "entry-clean",
                addedAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = false,
            ),
            CollectionEntryEntity(
                collectionId = "col-clean",
                entryId = "entry-dirty-ack",
                addedAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = true,
            ),
            CollectionEntryEntity(
                collectionId = "col-dirty",
                entryId = "entry-dirty-cas",
                addedAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = false,
            ),
        )
    )
    dao.upsertCollectionGenerators(
        listOf(
            CollectionGeneratorEntity(
                collectionId = "col-clean",
                enabled = true,
                currentEntryId = "entry-clean",
                drawnAt = TEST_NOW_ISO,
                updatedAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = false,
            ),
            CollectionGeneratorEntity(
                collectionId = "col-dirty",
                enabled = true,
                currentEntryId = "entry-dirty-cas",
                drawnAt = TEST_NOW_ISO,
                updatedAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = true,
            ),
        )
    )
    dao.insertConsumptionLogsIgnoreBatch(
        listOf(
            ConsumptionLogEntity(
                id = "log-clean",
                entryId = "entry-clean",
                ts = TEST_NOW_ISO,
                status = ConsumptionStatus.CONSUMED.wireValue,
                createdAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = false,
            ),
            ConsumptionLogEntity(
                id = "log-dirty",
                entryId = "entry-dirty-ack",
                ts = TEST_NOW_ISO,
                status = ConsumptionStatus.CONSUMED.wireValue,
                createdAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = true,
            ),
        )
    )
    dao.insertComparisonsIgnore(
        listOf(
            ComparisonEntity(
                id = "comp-clean",
                ts = TEST_NOW_ISO,
                orderingJson = """[["entry-clean"],["entry-dirty-ack"]]""",
                createdAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = false,
            ),
            ComparisonEntity(
                id = "comp-dirty",
                ts = TEST_NOW_ISO,
                orderingJson = """[["entry-dirty-ack"],["entry-dirty-cas"]]""",
                createdAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = true,
            ),
        )
    )
    dao.upsertTombstones(
        listOf(
            TombstoneEntity(
                entityType = TOMBSTONE_ENTITY_ITEM,
                naturalKey = "manual\u0000https://example.com/t-clean",
                deletedAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = false,
            ),
            TombstoneEntity(
                entityType = TOMBSTONE_ENTITY_ITEM,
                naturalKey = "manual\u0000https://example.com/t-dirty",
                deletedAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = true,
            ),
        )
    )
    dao.insertBoardsIgnore(
        listOf(
            BoardEntity(
                id = cleanBoardId,
                adapterType = "hacker_news",
                sourceKey = "top",
                sourceUrl = "https://news.ycombinator.com/",
                title = "Clean Board",
                snapshotFetchedAt = TEST_NOW_ISO,
                snapshotHlc = sentHlc,
                createdAt = TEST_NOW_ISO,
                updatedAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = false,
                isSnapshotDirty = false,
            ),
            BoardEntity(
                id = dirtyBoardId,
                adapterType = "hacker_news",
                sourceKey = "best",
                sourceUrl = "https://news.ycombinator.com/best",
                title = "Dirty Board",
                snapshotFetchedAt = TEST_NOW_ISO,
                snapshotHlc = sentHlc,
                createdAt = TEST_NOW_ISO,
                updatedAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = true,
                isSnapshotDirty = true,
            ),
        )
    )
    dao.insertBoardItems(
        listOf(
            BoardItemEntity(
                boardId = cleanBoardId,
                externalId = "item-clean",
                rank = 1,
                title = "Clean Story",
                url = "https://example.com/b-clean",
                fetchedAt = TEST_NOW_ISO,
            ),
            BoardItemEntity(
                boardId = dirtyBoardId,
                externalId = "item-dirty",
                rank = 1,
                title = "Dirty Story",
                url = "https://example.com/b-dirty",
                fetchedAt = TEST_NOW_ISO,
            ),
        )
    )
    dao.upsertBoardItemStates(
        listOf(
            BoardItemStateEntity(
                boardId = cleanBoardId,
                externalId = "item-clean",
                seenAt = TEST_NOW_ISO,
                lastSeenInSnapshotAt = TEST_NOW_ISO,
                updatedAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = false,
            ),
            BoardItemStateEntity(
                boardId = dirtyBoardId,
                externalId = "item-dirty",
                seenAt = TEST_NOW_ISO,
                lastSeenInSnapshotAt = TEST_NOW_ISO,
                updatedAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = true,
            ),
        )
    )
}

private suspend fun seedCleanFullSync413Fixture(
    dao: RocheDao,
    sentHlc: String,
    cleanBoardId: String,
) {
    dao.upsertEntries(
        listOf(
            EntryEntity(
                id = "e-413-1",
                kind = EntryKind.ARTICLE.wireValue,
                title = "Clean 413 Entry 1",
                url = "https://example.com/413-1",
                createdAt = TEST_NOW_ISO,
                updatedAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = false,
            ),
            EntryEntity(
                id = "e-413-2",
                kind = EntryKind.ARTICLE.wireValue,
                title = "Clean 413 Entry 2",
                url = "https://example.com/413-2",
                createdAt = TEST_NOW_ISO,
                updatedAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = false,
            ),
            EntryEntity(
                id = "col-413-clean",
                kind = EntryKind.COLLECTION.wireValue,
                title = "Clean 413 List",
                createdAt = TEST_NOW_ISO,
                updatedAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = false,
            ),
        )
    )
    dao.insertCollectionSpecsIgnore(
        listOf(
            CollectionSpecEntity(
                collectionId = "col-413-clean",
                slug = "clean-413-list",
                role = CollectionRole.LIST.wireValue,
            )
        )
    )
    dao.upsertCollectionEntries(
        listOf(
            CollectionEntryEntity(
                collectionId = "col-413-clean",
                entryId = "e-413-1",
                addedAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = false,
            )
        )
    )
    dao.upsertCollectionGenerators(
        listOf(
            CollectionGeneratorEntity(
                collectionId = "col-413-clean",
                enabled = true,
                currentEntryId = "e-413-1",
                drawnAt = TEST_NOW_ISO,
                updatedAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = false,
            )
        )
    )
    dao.insertConsumptionLogsIgnoreBatch(
        listOf(
            ConsumptionLogEntity(
                id = "log-413-clean",
                entryId = "e-413-1",
                ts = TEST_NOW_ISO,
                status = ConsumptionStatus.CONSUMED.wireValue,
                createdAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = false,
            )
        )
    )
    dao.insertComparisonsIgnore(
        listOf(
            ComparisonEntity(
                id = "comp-413-clean",
                ts = TEST_NOW_ISO,
                orderingJson = """[["e-413-1"],["e-413-2"]]""",
                createdAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = false,
            )
        )
    )
    dao.insertBoardsIgnore(
        listOf(
            BoardEntity(
                id = cleanBoardId,
                adapterType = "hacker_news",
                sourceKey = "top",
                sourceUrl = "https://news.ycombinator.com/",
                title = "Clean 413 Board",
                snapshotFetchedAt = TEST_NOW_ISO,
                snapshotHlc = sentHlc,
                createdAt = TEST_NOW_ISO,
                updatedAt = TEST_NOW_ISO,
                hlc = sentHlc,
                isLocalDirty = false,
                isSnapshotDirty = false,
            )
        )
    )
    dao.insertBoardItems(
        listOf(
            BoardItemEntity(
                boardId = cleanBoardId,
                externalId = "story-413-1",
                rank = 1,
                title = "Clean 413 Story",
                url = "https://example.com/413-story",
                fetchedAt = TEST_NOW_ISO,
            )
        )
    )
}

private suspend fun seedTargetedTombstoneLookupFixture(
    dao: RocheDao,
    oldHlc: String,
    tombHlc: String,
) {
    dao.upsertEntries(
        listOf(
            EntryEntity(
                id = "variant-entry",
                kind = EntryKind.ARTICLE.wireValue,
                title = "Variant Story",
                url = "https://EXAMPLE.COM/variant-story/",
                createdAt = TEST_NOW_ISO,
                updatedAt = TEST_NOW_ISO,
                hlc = oldHlc,
            ),
            EntryEntity(
                id = "alias-entry",
                kind = EntryKind.ARTICLE.wireValue,
                title = "Alias Story",
                url = "https://other.example.com/canonical",
                createdAt = TEST_NOW_ISO,
                updatedAt = TEST_NOW_ISO,
                hlc = oldHlc,
            ),
            EntryEntity(
                id = "feed-detach",
                kind = EntryKind.PUBLICATION.wireValue,
                title = "Detach Feed",
                url = "https://feeds.example.com/",
                createdAt = TEST_NOW_ISO,
                updatedAt = TEST_NOW_ISO,
                hlc = oldHlc,
            ),
            EntryEntity(
                id = "detached-item",
                kind = EntryKind.ARTICLE.wireValue,
                title = "Detached Feed Item",
                url = "https://example.com/detached-item",
                createdAt = TEST_NOW_ISO,
                updatedAt = TEST_NOW_ISO,
                hlc = oldHlc,
            ),
        )
    )
    dao.insertEntryIgnore(
        EntryEntity(
            id = "null-key-entry",
            kind = EntryKind.ARTICLE.wireValue,
            title = "Null Match Key Story",
            url = "https://example.com/null-match-key",
            createdAt = TEST_NOW_ISO,
            updatedAt = TEST_NOW_ISO,
            hlc = oldHlc,
            urlMatchKey = null,
        )
    )
    dao.insertEntryStatesIgnore(
        listOf(
            EntryStateEntity(
                entryId = "variant-entry",
                inboxState = "unread",
                updatedAt = TEST_NOW_ISO,
                hlc = oldHlc,
            ),
            EntryStateEntity(
                entryId = "alias-entry",
                inboxState = "unread",
                updatedAt = TEST_NOW_ISO,
                hlc = oldHlc,
            ),
            EntryStateEntity(
                entryId = "null-key-entry",
                inboxState = "unread",
                updatedAt = TEST_NOW_ISO,
                hlc = oldHlc,
            ),
            EntryStateEntity(
                entryId = "detached-item",
                inboxState = "unread",
                updatedAt = TEST_NOW_ISO,
                hlc = oldHlc,
            ),
        )
    )
    dao.insertEntryIdentifiersIgnore(
        listOf(
            EntryIdentifierEntity(
                scheme = "url",
                value = canonicalizeSyncUrl("https://example.com/aliased-link"),
                entryId = "alias-entry",
            )
        )
    )
    dao.upsertFeedSources(
        listOf(
            FeedSourceEntity(
                collectionId = "feed-detach",
                feedUrl = "https://feeds.example.com/detach.xml",
                feedTitle = "Detach Feed",
                hlc = oldHlc,
            )
        )
    )
    dao.insertCollectionSpecsIgnore(
        listOf(
            CollectionSpecEntity(
                collectionId = "feed-detach",
                role = CollectionRole.FEED.wireValue,
            )
        )
    )
    dao.upsertCollectionEntries(
        listOf(
            CollectionEntryEntity(
                collectionId = "feed-detach",
                entryId = "detached-item",
                addedAt = TEST_NOW_ISO,
                hlc = oldHlc,
            )
        )
    )
    dao.upsertTombstones(
        listOf(
            TombstoneEntity(
                entityType = TOMBSTONE_ENTITY_ITEM,
                naturalKey = itemNaturalKey(null, "https://example.com/detached-item"),
                deletedAt = TEST_NOW_ISO,
                hlc = tombHlc,
                isLocalDirty = false,
            )
        )
    )
}

private suspend fun seedPreExistingLocalBoardFixture(
    dao: RocheDao,
    boardId: String,
    oldHlc: String,
) {
    dao.insertBoardsIgnore(
        listOf(
            BoardEntity(
                id = boardId,
                adapterType = "hacker_news",
                sourceKey = "ask",
                sourceUrl = "https://news.ycombinator.com/ask",
                title = "HN Ask",
                snapshotFetchedAt = TEST_NOW_ISO,
                snapshotHlc = oldHlc,
                createdAt = TEST_NOW_ISO,
                updatedAt = TEST_NOW_ISO,
                hlc = oldHlc,
                isLocalDirty = false,
                isSnapshotDirty = false,
            )
        )
    )
    dao.insertBoardItems(
        listOf(
            BoardItemEntity(
                boardId = boardId,
                externalId = "ask-42",
                rank = 1,
                title = "Ask Story 42",
                url = "https://example.com/ask-42",
                fetchedAt = TEST_NOW_ISO,
            ),
            BoardItemEntity(
                boardId = boardId,
                externalId = "ask-99",
                rank = 2,
                title = "Ask Story 99",
                url = "https://example.com/ask-99",
                fetchedAt = TEST_NOW_ISO,
            ),
        )
    )
    dao.upsertBoardItemStates(
        listOf(
            BoardItemStateEntity(
                boardId = boardId,
                externalId = "ask-42",
                seenAt = null,
                dismissedAt = null,
                lastSeenInSnapshotAt = TEST_NOW_ISO,
                updatedAt = TEST_NOW_ISO,
                hlc = oldHlc,
                isLocalDirty = false,
            )
        )
    )
}
