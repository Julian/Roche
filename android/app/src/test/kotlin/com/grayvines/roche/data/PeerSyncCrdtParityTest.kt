package com.grayvines.roche.data

import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_FEED
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ITEM
import com.grayvines.roche.core.TOMBSTONE_TYPE_BOARD
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.boardNaturalKey
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.deterministicAutoLogId
import com.grayvines.roche.core.deterministicBoardId
import com.grayvines.roche.core.deterministicComparisonId
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.itemNaturalKey
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.decodeComparisonOrdering
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionGeneratorEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncBoardDto
import com.grayvines.roche.data.remote.SyncBoardItemDto
import com.grayvines.roche.data.remote.SyncCollectionEntryDto
import com.grayvines.roche.data.remote.SyncCollectionGeneratorDto
import com.grayvines.roche.data.remote.SyncComparisonDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncEntryStateDto
import com.grayvines.roche.data.remote.SyncTombstoneDto
import com.grayvines.roche.data.sync.foldMergedDuplicateInDao
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import java.time.Instant
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private const val CRDT_T1 = "2026-06-01T10:00:00Z"
private const val CRDT_T2 = "2026-06-01T11:00:00Z"
private const val CRDT_T3 = "2026-06-01T12:00:00Z"
private const val CRDT_HLC_1 = "001780308000000-0000-peer-a"
private const val CRDT_HLC_2 = "001780311600000-0000-peer-b"
private const val CRDT_HLC_3 = "001780315200000-0000-peer-c"

class PeerSyncCrdtParityTest {
    @Test
    fun `entry state interactionUpdatedAt follows HLC LWW and equal-HLC join without newerIso override`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val id = "art-inter-parity"
                val url = "https://example.com/inter-parity"
                dao.upsertEntry(crdtEntry(id, url = url, hlc = CRDT_HLC_1))
                dao.upsertEntryState(
                    EntryStateEntity(id, "unread", null, 0.25, CRDT_T3, CRDT_T3, false, CRDT_HLC_1)
                )

                // Higher HLC with OLDER interactionUpdatedAt must win (no newerIsoTimestamp clamp).
                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "srv",
                            syncTimestamp = CRDT_T3,
                            entries = listOf(stateEntryDto(id, url, 0.75, CRDT_T2, CRDT_HLC_2)),
                        ),
                )
                val afterLww = checkNotNull(dao.getEntryStateById(id))
                assertEquals(Instant.parse(CRDT_T2), parseIsoInstant(afterLww.interactionUpdatedAt))
                assertEquals(0.75, afterLww.progress, 1e-9)
                assertEquals(CRDT_HLC_2, afterLww.hlc)

                // Equal HLC join takes max(interactionUpdatedAt).
                val equalJoinTs = "2026-06-01T11:45:00Z"
                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "srv",
                            syncTimestamp = CRDT_T3,
                            entries = listOf(stateEntryDto(id, url, 0.75, equalJoinTs, CRDT_HLC_2)),
                        ),
                )
                val afterJoin = checkNotNull(dao.getEntryStateById(id))
                assertEquals(
                    Instant.parse(equalJoinTs),
                    parseIsoInstant(afterJoin.interactionUpdatedAt),
                )
            }
        }

    @Test
    fun `deferred entry tombstone preserves state and content on history and guards canonical merge target`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                seedDeferredTombstoneFixtures(dao)
                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "srv",
                            syncTimestamp = CRDT_T3,
                            entries =
                                listOf(
                                    SyncEntryRecordDto(
                                        id = "art-def-dup",
                                        kind = "article",
                                        title = "Deferred Dup",
                                        mergedIntoId = "art-def-canon",
                                        hlc = CRDT_HLC_2,
                                    )
                                ),
                            tombstones =
                                listOf(
                                    crdtTomb(TOMBSTONE_ENTITY_ENTRY, "art-def-keep", CRDT_HLC_3),
                                    crdtTomb(TOMBSTONE_ENTITY_ENTRY, "art-def-dup", CRDT_HLC_3),
                                    crdtTomb(
                                        TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                                        collectionEntryNaturalKey("col-def-list", "art-def-dup"),
                                        CRDT_HLC_3,
                                    ),
                                ),
                        ),
                )

                val keptState = checkNotNull(dao.getEntryStateById("art-def-keep"))
                assertEquals("unread", keptState.inboxState)
                assertEquals(0.6, keptState.progress, 1e-9)
                assertEquals(
                    "<p>Preserved body</p>",
                    dao.getEntryContentById("art-def-keep")?.contentHtml,
                )
                assertNull(dao.getTombstone(TOMBSTONE_ENTITY_ENTRY, "art-def-keep"))
                assertNotNull(dao.getEntryById("art-def-canon"))
                assertNull(dao.getTombstone(TOMBSTONE_ENTITY_ENTRY, "art-def-canon"))
            }
        }

    @Test
    fun `feed and item tombstones preserve causally newer entries, states, and up-next audio content`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val feedUrl = "https://feed-causal.example.com/rss.xml"
                val feedId = deterministicFeedId(feedUrl)
                seedFeedCausalTombstoneFixtures(dao, feedId, feedUrl)
                seedItemCausalTombstoneFixtures(dao)

                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "srv",
                            syncTimestamp = CRDT_T3,
                            tombstones =
                                listOf(
                                    crdtTomb(TOMBSTONE_ENTITY_FEED, feedUrl, CRDT_HLC_2, CRDT_T2),
                                    crdtTomb(
                                        TOMBSTONE_ENTITY_ITEM,
                                        itemNaturalKey(null, "https://example.com/ep-upnext"),
                                        CRDT_HLC_2,
                                        CRDT_T2,
                                    ),
                                    crdtTomb(
                                        TOMBSTONE_ENTITY_ITEM,
                                        itemNaturalKey(null, "https://example.com/item-edited"),
                                        CRDT_HLC_2,
                                        CRDT_T2,
                                    ),
                                ),
                        ),
                )

                assertNull(dao.getFeedSourceById(feedId))
                assertNull(dao.getEntryById("child-stale"))
                assertNotNull(dao.getEntryById("child-newer-state"))
                assertNotNull(dao.getEntryById("child-newer-entry"))
                assertNotNull(dao.getEntryById("ep-upnext"))
                assertNotNull(dao.getCollectionEntry(UP_NEXT_COLLECTION_ID, "ep-upnext"))
                assertEquals(
                    "<p>Audio notes</p>",
                    dao.getEntryContentById("ep-upnext")?.contentHtml,
                )
                assertEquals("none", dao.getEntryStateById("ep-upnext")?.inboxState)
                assertNull(
                    dao.getTombstone(
                        TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                        collectionEntryNaturalKey(UP_NEXT_COLLECTION_ID, "ep-upnext"),
                    )
                )
                assertNotNull(dao.getEntryById("item-edited"))
                assertEquals("unread", dao.getEntryStateById("item-edited")?.inboxState)
                assertNull(
                    dao.getTombstone(
                        TOMBSTONE_ENTITY_ITEM,
                        itemNaturalKey(null, "https://example.com/item-edited"),
                    )
                )
            }
        }

    @Test
    fun `remote duplicate-collection generators merge by max HLC and empty pool clears drawnAt`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val catalog = CatalogStore(dao = dao, writeLock = managed.database.writeLock)
                catalog.ensureSystemSeeded()
                seedGeneratorMergeFixtures(dao)

                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    catalogStore = catalog,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "srv",
                            syncTimestamp = CRDT_T3,
                            collectionGenerators =
                                listOf(
                                    SyncCollectionGeneratorDto(
                                        "col-gen-dup",
                                        true,
                                        "pool-b",
                                        CRDT_T2,
                                        CRDT_T2,
                                        CRDT_HLC_3,
                                    ),
                                    SyncCollectionGeneratorDto(
                                        "col-gen-canon",
                                        true,
                                        "pool-a",
                                        CRDT_T1,
                                        CRDT_T1,
                                        CRDT_HLC_1,
                                    ),
                                    SyncCollectionGeneratorDto(
                                        "col-gen-empty",
                                        true,
                                        null,
                                        CRDT_T2,
                                        CRDT_T2,
                                        CRDT_HLC_2,
                                    ),
                                ),
                        ),
                )

                val merged = checkNotNull(dao.getCollectionGenerator("col-gen-canon"))
                assertEquals("pool-b", merged.currentEntryId)
                assertEquals(CRDT_HLC_3, merged.hlc)
                val emptyGen = checkNotNull(dao.getCollectionGenerator("col-gen-empty"))
                assertNull(emptyGen.currentEntryId)
                assertNull(emptyGen.drawnAt)
            }
        }

    @Test
    fun `board sync rejects SSRF or invalid source configs and canonicalizes UUID tombstones`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val boardId = deterministicBoardId("hacker_news", "top")
                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "srv",
                            syncTimestamp = CRDT_T1,
                            boards =
                                listOf(
                                    hnBoardDto(boardId, sourceUrl = "http://127.0.0.1/news"),
                                    hnBoardDto("bad-adapter", adapterType = "bogus"),
                                ),
                        ),
                )
                assertTrue(dao.getAllBoards().isEmpty())

                dao.upsertBoard(seedArchivedBoardEntity(boardId))
                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "srv",
                            syncTimestamp = CRDT_T3,
                            tombstones =
                                listOf(crdtTomb(TOMBSTONE_TYPE_BOARD, boardId, CRDT_HLC_3)),
                        ),
                )
                assertNull(dao.getBoardById(boardId))
                assertNotNull(
                    dao.getTombstone(TOMBSTONE_TYPE_BOARD, boardNaturalKey("hacker_news", "top"))
                )
                assertNull(dao.getTombstone(TOMBSTONE_TYPE_BOARD, boardId))
            }
        }

    @Test
    fun `board sync unarchive clears stale poll errors and preserves incoming snapshot ranks`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val boardId = deterministicBoardId("hacker_news", "top")
                dao.upsertBoard(seedArchivedBoardEntity(boardId))

                val items =
                    listOf(
                        SyncBoardItemDto(
                            "hn-5",
                            5,
                            "Fifth Story",
                            "https://example.com/5",
                            fetchedAt = CRDT_T2,
                        ),
                        SyncBoardItemDto(
                            "hn-12",
                            12,
                            "Twelfth Story",
                            "https://example.com/12",
                            fetchedAt = CRDT_T2,
                        ),
                    )
                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "srv",
                            syncTimestamp = CRDT_T2,
                            boards =
                                listOf(
                                    hnBoardDto(
                                        id = boardId,
                                        isActive = true,
                                        hlc = CRDT_HLC_2,
                                        snapshotFetchedAt = CRDT_T2,
                                        snapshotHlc = CRDT_HLC_2,
                                        snapshotItems = items,
                                    )
                                ),
                        ),
                )
                val unarchived = checkNotNull(dao.getBoardById(boardId))
                assertTrue(unarchived.isActive)
                assertEquals(CRDT_T1, unarchived.lastPolledAt)
                assertEquals("server", unarchived.lastPolledBy)
                assertNull(unarchived.lastError)
                assertNull(unarchived.lastErrorBy)
                assertEquals(0, unarchived.consecutiveFailures)
                assertEquals(listOf(5, 12), dao.getBoardItemsForBoard(boardId).map { it.rank })
            }
        }

    @Test
    fun `foldMergedDuplicateInDao migrates dup generator, canonicalizes dup auto log, and backfills position`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                seedDuplicateFoldEntriesAndGenerators(dao)
                seedDuplicateFoldMembershipsAndLogs(dao)

                foldMergedDuplicateInDao(dao, "col-fold-dup", "col-fold-canon", CRDT_T3)
                foldMergedDuplicateInDao(dao, "ent-fold-dup", "ent-fold-canon", CRDT_T3)

                assertNull(dao.getCollectionSpecById("col-fold-dup"))
                assertNull(dao.getCollectionGenerator("col-fold-dup"))
                val canonGen = checkNotNull(dao.getCollectionGenerator("col-fold-canon"))
                assertTrue(canonGen.enabled)
                assertEquals("item-fold-1", canonGen.currentEntryId)
                assertEquals(CRDT_HLC_3, canonGen.hlc)

                assertNull(dao.getConsumptionLogById(deterministicAutoLogId("ent-fold-dup")))
                val canonAuto =
                    checkNotNull(
                        dao.getConsumptionLogById(deterministicAutoLogId("ent-fold-canon"))
                    )
                assertEquals("ent-fold-canon", canonAuto.entryId)
                assertEquals("Dup note", canonAuto.notes)
                assertEquals(
                    4.5,
                    dao.getCollectionEntry("col-fold-canon", "ent-fold-canon")?.position,
                )
                assertEquals(
                    CRDT_T1,
                    dao.getCollectionEntry("col-fold-extra", "ent-fold-canon")?.addedAt,
                )
            }
        }

    @Test
    fun `comparison ordering canonicalizes with empty redirects and dynamic collection rejects memberships`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                dao.upsertEntries(
                    listOf(
                        crdtEntry("cmp-a", title = "A"),
                        crdtEntry("cmp-b", title = "B"),
                        crdtEntry("cmp-c", title = "C"),
                        crdtEntry("col-dyn", kind = "collection", title = "Dynamic List"),
                    )
                )
                dao.upsertCollectionSpec(
                    CollectionSpecEntity("col-dyn", "dyn-list", "list", """{"kind":"article"}""")
                )

                val rawOrdering =
                    listOf(
                        listOf(" cmp-a ", "  "),
                        listOf("cmp-a", "cmp-b"),
                        listOf("   "),
                        listOf("cmp-c", "cmp-b"),
                    )
                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "srv",
                            syncTimestamp = CRDT_T2,
                            collectionEntries =
                                listOf(
                                    SyncCollectionEntryDto(
                                        "col-dyn",
                                        "cmp-a",
                                        1.0,
                                        CRDT_T1,
                                        CRDT_HLC_2,
                                    )
                                ),
                            comparisons =
                                listOf(
                                    SyncComparisonDto(
                                        id = "raw-unnormalized-comp",
                                        ts = CRDT_T1,
                                        ordering = rawOrdering,
                                        createdAt = CRDT_T1,
                                        hlc = CRDT_HLC_2,
                                    )
                                ),
                        ),
                )

                assertFalse(dao.hasCollectionMembership("col-dyn", "cmp-a") > 0)
                val saved = dao.getAllComparisonsForTest().single()
                val expected = listOf(listOf("cmp-a"), listOf("cmp-b"), listOf("cmp-c"))
                assertEquals(expected, decodeComparisonOrdering(saved.orderingJson))
                assertEquals(
                    deterministicComparisonId(
                        null,
                        Instant.parse(CRDT_T1).toEpochMilli(),
                        expected,
                    ),
                    saved.id,
                )
            }
        }
}

private fun crdtEntry(
    id: String,
    kind: String = "article",
    title: String = id,
    url: String? = null,
    mergedIntoId: String? = null,
    hlc: String = CRDT_HLC_1,
): EntryEntity =
    EntryEntity(
        id = id,
        kind = kind,
        title = title,
        url = url,
        mergedIntoId = mergedIntoId,
        createdAt = CRDT_T1,
        updatedAt = CRDT_T1,
        hlc = hlc,
    )

private fun stateEntryDto(
    id: String,
    url: String,
    progress: Double,
    interactionUpdatedAt: String,
    hlc: String,
): SyncEntryRecordDto =
    SyncEntryRecordDto(
        id = id,
        kind = "article",
        title = "Inter Parity",
        url = url,
        hlc = hlc,
        state =
            SyncEntryStateDto(
                inboxState = "unread",
                progress = progress,
                interactionUpdatedAt = interactionUpdatedAt,
                hlc = hlc,
            ),
    )

private fun crdtTomb(
    entityType: String,
    naturalKey: String,
    hlc: String,
    deletedAt: String = CRDT_T3,
): SyncTombstoneDto =
    SyncTombstoneDto(
        entityType = entityType,
        naturalKey = naturalKey,
        deletedAt = deletedAt,
        hlc = hlc,
    )

private fun hnBoardDto(
    id: String,
    adapterType: String = "hacker_news",
    sourceUrl: String = "https://news.ycombinator.com/",
    isActive: Boolean = true,
    hlc: String = CRDT_HLC_1,
    snapshotFetchedAt: String? = null,
    snapshotHlc: String = "",
    snapshotItems: List<SyncBoardItemDto>? = null,
): SyncBoardDto =
    SyncBoardDto(
        id = id,
        adapterType = adapterType,
        sourceKey = "top",
        sourceUrl = sourceUrl,
        sourceConfigJson = """{"section":"top"}""",
        title = "Hacker News",
        isActive = isActive,
        snapshotFetchedAt = snapshotFetchedAt,
        snapshotHlc = snapshotHlc,
        updatedAt = CRDT_T2,
        hlc = hlc,
        snapshotItems = snapshotItems,
    )

private fun seedArchivedBoardEntity(boardId: String): BoardEntity =
    BoardEntity(
        id = boardId,
        adapterType = "hacker_news",
        sourceKey = "top",
        sourceUrl = "https://news.ycombinator.com/",
        sourceConfigJson = """{"section":"top"}""",
        title = "Hacker News",
        isActive = false,
        lastPolledAt = CRDT_T1,
        lastPolledBy = "server",
        lastError = "HTTP 503",
        lastErrorBy = "server",
        consecutiveFailures = 4,
        createdAt = CRDT_T1,
        updatedAt = CRDT_T1,
        hlc = CRDT_HLC_1,
    )

private suspend fun seedDeferredTombstoneFixtures(dao: RocheDao) {
    dao.upsertEntries(
        listOf(
            crdtEntry("col-def-list", kind = "collection", title = "Def List"),
            crdtEntry("art-def-keep", title = "Keep With History"),
            crdtEntry("art-def-canon", title = "Deferred Canon"),
            crdtEntry("art-def-dup", title = "Deferred Dup"),
        )
    )
    dao.upsertCollectionSpec(CollectionSpecEntity("col-def-list", "def-list", "list"))
    dao.upsertEntryState(
        EntryStateEntity("art-def-keep", "unread", null, 0.6, null, CRDT_T1, false, CRDT_HLC_1)
    )
    dao.upsertEntryContent(
        EntryContentEntity("art-def-keep", contentHtml = "<p>Preserved body</p>")
    )
    dao.upsertConsumptionLog(
        ConsumptionLogEntity(
            "log-keep-history",
            "art-def-keep",
            CRDT_T1,
            "started",
            null,
            CRDT_T1,
            CRDT_HLC_1,
        )
    )
    dao.upsertCollectionEntry(
        CollectionEntryEntity("col-def-list", "art-def-dup", null, CRDT_T1, CRDT_HLC_1)
    )
}

private suspend fun seedFeedCausalTombstoneFixtures(
    dao: RocheDao,
    feedId: String,
    feedUrl: String,
) {
    dao.upsertEntries(
        listOf(
            crdtEntry(feedId, kind = "collection", title = "Causal Feed", hlc = CRDT_HLC_1),
            crdtEntry(
                "child-stale",
                url = "https://feed-causal.example.com/stale",
                hlc = CRDT_HLC_1,
            ),
            crdtEntry(
                "child-newer-state",
                url = "https://feed-causal.example.com/state",
                hlc = CRDT_HLC_1,
            ),
            crdtEntry(
                "child-newer-entry",
                url = "https://feed-causal.example.com/entry",
                hlc = CRDT_HLC_3,
            ),
        )
    )
    dao.upsertFeedSource(
        FeedSourceEntity(collectionId = feedId, feedUrl = feedUrl, hlc = CRDT_HLC_1)
    )
    dao.upsertCollectionSpec(CollectionSpecEntity(collectionId = feedId, role = "feed"))
    dao.upsertCollectionEntries(
        listOf(
            CollectionEntryEntity(feedId, "child-stale", null, CRDT_T1, CRDT_HLC_1),
            CollectionEntryEntity(feedId, "child-newer-state", null, CRDT_T1, CRDT_HLC_1),
            CollectionEntryEntity(feedId, "child-newer-entry", null, CRDT_T1, CRDT_HLC_1),
        )
    )
    dao.upsertEntryState(
        EntryStateEntity("child-stale", "unread", updatedAt = CRDT_T1, hlc = CRDT_HLC_1)
    )
    dao.upsertEntryState(
        EntryStateEntity("child-newer-state", "unread", updatedAt = CRDT_T3, hlc = CRDT_HLC_3)
    )
    dao.upsertEntryState(
        EntryStateEntity("child-newer-entry", "unread", updatedAt = CRDT_T1, hlc = CRDT_HLC_1)
    )
}

private suspend fun seedItemCausalTombstoneFixtures(dao: RocheDao) {
    dao.upsertEntries(
        listOf(
            crdtEntry(
                "ep-upnext",
                "podcast_episode",
                url = "https://example.com/ep-upnext",
                hlc = CRDT_HLC_1,
            ),
            crdtEntry("item-edited", url = "https://example.com/item-edited", hlc = CRDT_HLC_3),
            crdtEntry(UP_NEXT_COLLECTION_ID, kind = "collection", title = "Up Next"),
        )
    )
    dao.upsertCollectionSpec(CollectionSpecEntity(UP_NEXT_COLLECTION_ID, "up_next", "system"))
    dao.upsertCollectionEntry(
        CollectionEntryEntity(UP_NEXT_COLLECTION_ID, "ep-upnext", 1.0, CRDT_T3, CRDT_HLC_3)
    )
    dao.upsertEntryState(
        EntryStateEntity("ep-upnext", "unread", updatedAt = CRDT_T1, hlc = CRDT_HLC_1)
    )
    dao.upsertEntryContent(
        EntryContentEntity(
            entryId = "ep-upnext",
            contentType = "audio",
            contentHtml = "<p>Audio notes</p>",
            audioUrl = "https://example.com/ep.mp3",
        )
    )
    dao.upsertEntryState(
        EntryStateEntity("item-edited", "unread", updatedAt = CRDT_T1, hlc = CRDT_HLC_1)
    )
}

private suspend fun seedGeneratorMergeFixtures(dao: RocheDao) {
    dao.upsertEntries(
        listOf(
            crdtEntry("col-gen-canon", kind = "collection", title = "Canon Pool"),
            crdtEntry(
                "col-gen-dup",
                kind = "collection",
                title = "Dup Pool",
                mergedIntoId = "col-gen-canon",
            ),
            crdtEntry("col-gen-empty", kind = "collection", title = "Empty Pool"),
            crdtEntry("pool-a", title = "Pool A"),
            crdtEntry("pool-b", title = "Pool B"),
        )
    )
    dao.upsertCollectionSpec(CollectionSpecEntity("col-gen-canon", "canon-pool", "list"))
    dao.upsertCollectionSpec(CollectionSpecEntity("col-gen-empty", "empty-pool", "list"))
    dao.upsertCollectionEntries(
        listOf(
            CollectionEntryEntity("col-gen-canon", "pool-a", null, CRDT_T1, CRDT_HLC_1),
            CollectionEntryEntity("col-gen-canon", "pool-b", null, CRDT_T1, CRDT_HLC_1),
        )
    )
}

private suspend fun seedDuplicateFoldEntriesAndGenerators(dao: RocheDao) {
    dao.upsertEntries(
        listOf(
            crdtEntry("col-fold-canon", kind = "collection", title = "Fold Canon Col"),
            crdtEntry("col-fold-dup", kind = "collection", title = "Fold Dup Col"),
            crdtEntry("col-fold-extra", kind = "collection", title = "Fold Extra Col"),
            crdtEntry("item-fold-1", title = "Fold Item 1"),
            crdtEntry("item-fold-2", title = "Fold Item 2"),
            crdtEntry("ent-fold-canon", title = "Fold Canon Ent"),
            crdtEntry("ent-fold-dup", title = "Fold Dup Ent"),
        )
    )
    dao.upsertCollectionSpec(CollectionSpecEntity("col-fold-canon", "fold-canon", "list"))
    dao.upsertCollectionSpec(CollectionSpecEntity("col-fold-dup", "fold-dup", "list"))
    dao.upsertCollectionSpec(CollectionSpecEntity("col-fold-extra", "fold-extra", "list"))
    dao.upsertCollectionGenerator(
        CollectionGeneratorEntity(
            "col-fold-canon",
            false,
            "item-fold-2",
            CRDT_T1,
            CRDT_T1,
            CRDT_HLC_1,
        )
    )
    dao.upsertCollectionGenerator(
        CollectionGeneratorEntity("col-fold-dup", true, "item-fold-1", CRDT_T2, CRDT_T2, CRDT_HLC_3)
    )
}

private suspend fun seedDuplicateFoldMembershipsAndLogs(dao: RocheDao) {
    dao.upsertConsumptionLog(
        ConsumptionLogEntity(
            id = deterministicAutoLogId("ent-fold-dup"),
            entryId = "ent-fold-dup",
            ts = CRDT_T2,
            status = "consumed",
            notes = "Dup note",
            createdAt = CRDT_T2,
            hlc = CRDT_HLC_2,
        )
    )
    dao.upsertCollectionEntries(
        listOf(
            CollectionEntryEntity("col-fold-canon", "ent-fold-canon", null, CRDT_T2, CRDT_HLC_2),
            CollectionEntryEntity("col-fold-canon", "ent-fold-dup", 4.5, CRDT_T1, CRDT_HLC_1),
            CollectionEntryEntity("col-fold-extra", "ent-fold-dup", 2.0, CRDT_T1, CRDT_HLC_1),
        )
    )
}
