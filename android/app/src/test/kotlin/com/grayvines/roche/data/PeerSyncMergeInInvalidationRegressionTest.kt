package com.grayvines.roche.data

import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ITEM
import com.grayvines.roche.core.itemNaturalKey
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ComparisonEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncCollectionEntryDto
import com.grayvines.roche.data.remote.SyncCollectionSpecDto
import com.grayvines.roche.data.remote.SyncEntryContentDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncEntryStateDto
import com.grayvines.roche.data.remote.SyncFeedSourceDto
import com.grayvines.roche.data.remote.SyncTombstoneDto
import com.grayvines.roche.data.sync.PeerSyncInSessionCache
import com.grayvines.roche.data.sync.SyncTransactionContext
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import java.io.File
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

class PeerSyncMergeInInvalidationRegressionTest {
    @TempDir lateinit var tempDir: File

    private lateinit var env: TestRocheEnv

    @BeforeEach
    fun setUp() {
        env = TestRocheEnv(tempDir, "peer_sync_invalidation_regression.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        env.close()
    }

    @Test
    fun `deleting scoped collection invalidates ComparisonOrderingRefIndex so item tombstones cascade-delete`() =
        runTest {
            val dao = env.database.dao()
            val oldHlc = HlcTimestamp.create(1_795_700_000_000L, 0, "server").encode()
            val tombHlc = HlcTimestamp.create(1_795_700_010_000L, 0, "server").encode()

            dao.upsertEntry(baseEntry("col-1", "Scoped List", oldHlc, kind = "collection"))
            dao.upsertCollectionSpec(CollectionSpecEntity("col-1", "scoped-list", "list", null))
            val probeUrl = "https://example.com/scoped-probe"
            val urlA = "https://example.com/scoped-a"
            val urlB = "https://example.com/scoped-b"
            seedInboxItem("item-probe", probeUrl, oldHlc)
            seedInboxItem("item-a", urlA, oldHlc)
            seedInboxItem("item-b", urlB, oldHlc)
            dao.insertComparisonIgnore(
                ComparisonEntity(
                    id = "comp-scoped-1",
                    ts = TEST_TS,
                    scopeCollectionId = "col-1",
                    orderingJson = """[["item-a"],["item-b"]]""",
                    createdAt = TEST_TS,
                    hlc = oldHlc,
                )
            )

            // Order: item-probe loads ComparisonOrderingRefIndex (caching scope col-1),
            // then entry tombstone deletes col-1 (FK-cascading comp-scoped-1 and invalidating the
            // index), then item-a and item-b tombstones must cascade-delete cleanly.
            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = env.database.writeLock,
                response =
                    pageResponse(
                        syncSeq = 1L,
                        hlc = tombHlc,
                        tombstones =
                            listOf(
                                SyncTombstoneDto(
                                    TOMBSTONE_ENTITY_ITEM,
                                    itemNaturalKey(null, probeUrl),
                                    TEST_TS,
                                    tombHlc,
                                ),
                                SyncTombstoneDto(TOMBSTONE_ENTITY_ENTRY, "col-1", TEST_TS, tombHlc),
                                SyncTombstoneDto(
                                    TOMBSTONE_ENTITY_ITEM,
                                    itemNaturalKey(null, urlA),
                                    TEST_TS,
                                    tombHlc,
                                ),
                                SyncTombstoneDto(
                                    TOMBSTONE_ENTITY_ITEM,
                                    itemNaturalKey(null, urlB),
                                    TEST_TS,
                                    tombHlc,
                                ),
                            ),
                    ),
            )

            assertNull(dao.getEntryById("col-1"))
            assertNull(dao.getComparisonById("comp-scoped-1"))
            assertNull(dao.getEntryById("item-probe"))
            assertNull(dao.getEntryById("item-a"))
            assertNull(dao.getEntryById("item-b"))
        }

    @Test
    fun `deleting manual list enforces existing manual item tombstone on freed item in same page`() =
        runTest {
            val dao = env.database.dao()
            val oldHlc = HlcTimestamp.create(1_795_700_020_000L, 0, "server").encode()
            val tombHlc = HlcTimestamp.create(1_795_700_030_000L, 0, "server").encode()
            val freedUrl = "https://example.com/freed-by-list-delete"

            dao.upsertEntry(baseEntry("col-freer", "Temp List", oldHlc, kind = "collection"))
            dao.upsertCollectionSpec(CollectionSpecEntity("col-freer", "temp-list", "list", null))
            seedInboxItem("item-freed", freedUrl, oldHlc)
            dao.upsertCollectionEntry(
                CollectionEntryEntity(
                    collectionId = "col-freer",
                    entryId = "item-freed",
                    position = null,
                    addedAt = TEST_TS,
                    hlc = oldHlc,
                    isLocalDirty = false,
                )
            )
            dao.upsertTombstone(
                TombstoneEntity(
                    TOMBSTONE_ENTITY_ITEM,
                    itemNaturalKey(null, freedUrl),
                    TEST_TS,
                    tombHlc,
                    false,
                )
            )

            // Page only deletes col-freer; enforceLinkedItemTombstones must run targeted URL
            // lookup for TOMBSTONE_ENTITY_ENTRY and delete the now-unprotected manual inbox item.
            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = env.database.writeLock,
                response =
                    pageResponse(
                        syncSeq = 1L,
                        hlc = tombHlc,
                        tombstones =
                            listOf(
                                SyncTombstoneDto(
                                    TOMBSTONE_ENTITY_ENTRY,
                                    "col-freer",
                                    TEST_TS,
                                    tombHlc,
                                )
                            ),
                    ),
            )

            assertNull(dao.getEntryById("col-freer"))
            assertNull(dao.getEntryById("item-freed"))
        }

    @Test
    fun `buffered tombstone upsert-then-delete in same transaction deletes row cleanly`() =
        runTest {
            val dao = env.database.dao()
            val hlc1 = HlcTimestamp.create(1_795_700_040_000L, 0, "server").encode()
            val hlc2 = HlcTimestamp.create(1_795_700_045_000L, 0, "server").encode()
            val freshKey = itemNaturalKey(null, "https://example.com/upsert-then-delete-fresh")
            val existingKey =
                itemNaturalKey(null, "https://example.com/upsert-then-delete-existing")

            dao.upsertTombstone(
                TombstoneEntity(TOMBSTONE_ENTITY_ITEM, existingKey, TEST_TS, hlc1, false)
            )

            env.database.writeLock.withWriteTx(dao) {
                val txCtx =
                    SyncTransactionContext(
                        dao = dao,
                        serverNode = "server",
                        localPeerId = "android-test",
                        nowIso = TEST_TS,
                        nowMs = 1_795_700_045_000L,
                        bufferTombstoneDeletes = true,
                    )
                txCtx.upsertCleanTombstone(TOMBSTONE_ENTITY_ITEM, freshKey, TEST_TS, hlc1)
                txCtx.deleteTombstone(TOMBSTONE_ENTITY_ITEM, freshKey)

                txCtx.upsertCleanTombstone(TOMBSTONE_ENTITY_ITEM, existingKey, TEST_TS, hlc2)
                txCtx.deleteTombstone(TOMBSTONE_ENTITY_ITEM, existingKey)

                assertTrue(freshKey !in txCtx.tombstonesFor(TOMBSTONE_ENTITY_ITEM))
                assertTrue(existingKey !in txCtx.tombstonesFor(TOMBSTONE_ENTITY_ITEM))
                txCtx.flushPendingTombstones()
            }

            assertNull(dao.getTombstone(TOMBSTONE_ENTITY_ITEM, freshKey))
            assertNull(dao.getTombstone(TOMBSTONE_ENTITY_ITEM, existingKey))
        }

    @Test
    fun `feed URL migration invalidates PeerSyncInSessionCache so migrated item tombstones apply`() =
        runTest {
            val dao = env.database.dao()
            val t1 = HlcTimestamp.create(1_795_700_050_000L, 0, "server").encode()
            val t2 = HlcTimestamp.create(1_795_700_060_000L, 0, "server").encode()
            val t3 = HlcTimestamp.create(1_795_700_070_000L, 0, "server").encode()
            val oldFeedUrl = "https://old-feed.example.com/rss"
            val newFeedUrl = "https://new-feed.example.com/rss"
            val postUrl = "https://old-feed.example.com/post-1"

            dao.upsertFeed(
                FeedRow(id = "feed-1", title = "Blog", url = oldFeedUrl),
                hlcOverride = t1,
            )
            dao.upsertTombstone(
                TombstoneEntity(
                    TOMBSTONE_ENTITY_ITEM,
                    itemNaturalKey(oldFeedUrl, postUrl),
                    TEST_TS,
                    t2,
                    false,
                )
            )

            val sessionCache = PeerSyncInSessionCache()
            // Page 1 warms sessionCache on the old feed tombstone key
            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = env.database.writeLock,
                sessionCache = sessionCache,
                response =
                    pageResponse(
                        syncSeq = 1L,
                        hlc = t2,
                        entries = listOf(inboxArticle("e-warm", "https://example.com/warm", t2)),
                    ),
            )
            assertEquals(1, sessionCache.itemTombstoneIndexBuildCount)

            // Page 2 migrates feed-1 URL to newFeedUrl -> copies item tombstones & invalidates
            // cache
            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = env.database.writeLock,
                sessionCache = sessionCache,
                response =
                    pageResponse(
                        syncSeq = 2L,
                        hlc = t3,
                        entries =
                            listOf(
                                SyncEntryRecordDto(
                                    id = "feed-1",
                                    kind = "collection",
                                    title = "Blog",
                                    url = newFeedUrl,
                                    createdAt = TEST_TS,
                                    updatedAt = TEST_TS,
                                    hlc = t3,
                                    feedSource =
                                        SyncFeedSourceDto(
                                            feedUrl = newFeedUrl,
                                            sourceType = "rss",
                                            hlc = t3,
                                        ),
                                )
                            ),
                    ),
            )

            assertNotNull(
                dao.getTombstone(TOMBSTONE_ENTITY_ITEM, itemNaturalKey(newFeedUrl, postUrl))
            )

            // Page 3 carries an older-HLC inbox item linked to migrated feed-1 -> must be
            // suppressed via rebuilt tombstone index!
            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = env.database.writeLock,
                sessionCache = sessionCache,
                response =
                    pageResponse(
                        syncSeq = 3L,
                        hlc = t3,
                        entries = listOf(inboxArticle("post-suppressed", postUrl, t1)),
                        collectionEntries =
                            listOf(
                                SyncCollectionEntryDto(
                                    collectionId = "feed-1",
                                    entryId = "post-suppressed",
                                    addedAt = TEST_TS,
                                    hlc = t1,
                                )
                            ),
                    ),
            )

            assertTrue(sessionCache.itemTombstoneIndexBuildCount >= 2)
            assertNull(dao.getEntryById("post-suppressed"))
        }

    @Test
    fun `LiveTagIndex is not polluted when incoming tag collides with dynamic or newer-HLC non-tag collection`() =
        runTest {
            val dao = env.database.dao()
            val t1 = HlcTimestamp.create(1_795_700_080_000L, 0, "server").encode()
            val t2 = HlcTimestamp.create(1_795_700_090_000L, 0, "server").encode()
            val t3 = HlcTimestamp.create(1_795_700_100_000L, 0, "server").encode()

            // Existing newer-HLC manual list + existing older-HLC dynamic collection
            dao.upsertEntry(baseEntry("col-list-newer", "Favorites", t3, kind = "collection"))
            dao.upsertCollectionSpec(
                CollectionSpecEntity("col-list-newer", "favorites", "list", null)
            )
            dao.upsertEntry(baseEntry("col-dyn", "Dynamic Articles", t1, kind = "collection"))
            dao.upsertCollectionSpec(
                CollectionSpecEntity(
                    "col-dyn",
                    "dynamic-articles",
                    "list",
                    """{"kind":"article"}""",
                )
            )

            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = env.database.writeLock,
                response =
                    pageResponse(
                        syncSeq = 1L,
                        hlc = t3,
                        entries =
                            listOf(
                                tagSpecRecord("col-list-newer", "Favorites", "tag:favorites", t2),
                                tagSpecRecord("col-dyn", "Dynamic Articles", "tag:dynamic", t3),
                                tagSpecRecord("tag-real-fav", "Favorites", "tag:favorites", t3),
                                tagSpecRecord(
                                    "tag-real-dyn",
                                    "Dynamic Articles",
                                    "tag:dynamic",
                                    t3,
                                ),
                            ),
                    ),
            )

            // Non-tag collections stay untouched and real tags were NOT misrouted onto them
            assertEquals("list", dao.getCollectionSpecById("col-list-newer")?.role)
            assertEquals("""{"kind":"article"}""", dao.getCollectionSpecById("col-dyn")?.ruleJson)
            assertEquals("tag", dao.getCollectionSpecById("tag-real-fav")?.role)
            assertEquals("tag", dao.getCollectionSpecById("tag-real-dyn")?.role)

            val txCtx =
                SyncTransactionContext(
                    dao = dao,
                    serverNode = "server",
                    localPeerId = "android-test",
                    nowIso = TEST_TS,
                    nowMs = 1_795_700_100_000L,
                )
            assertFalse(txCtx.isLiveTag("col-list-newer"))
            assertFalse(txCtx.isLiveTag("col-dyn"))
            assertTrue(txCtx.isLiveTag("tag-real-fav"))
            assertTrue(txCtx.isLiveTag("tag-real-dyn"))
        }

    private suspend fun seedInboxItem(id: String, url: String, hlc: String) {
        val dao = env.database.dao()
        dao.upsertEntry(baseEntry(id, "Item $id", hlc, url = url))
        dao.upsertEntryState(
            EntryStateEntity(id, inboxState = "unread", updatedAt = TEST_TS, hlc = hlc)
        )
        dao.upsertEntryContent(EntryContentEntity(entryId = id, contentHtml = "<p>Body</p>"))
    }

    private fun baseEntry(
        id: String,
        title: String,
        hlc: String,
        kind: String = "article",
        url: String? = null,
    ): EntryEntity =
        EntryEntity(
            id = id,
            kind = kind,
            title = title,
            url = url,
            createdAt = TEST_TS,
            updatedAt = TEST_TS,
            hlc = hlc,
        )

    private fun inboxArticle(id: String, url: String, hlc: String): SyncEntryRecordDto =
        SyncEntryRecordDto(
            id = id,
            kind = "article",
            title = "Title $id",
            url = url,
            createdAt = TEST_TS,
            updatedAt = TEST_TS,
            hlc = hlc,
            state =
                SyncEntryStateDto(
                    inboxState = "unread",
                    interactionUpdatedAt = TEST_TS,
                    hlc = hlc,
                ),
            content = SyncEntryContentDto(contentHtml = "<p>Summary</p>"),
        )

    private fun tagSpecRecord(
        id: String,
        title: String,
        slug: String,
        hlc: String,
    ): SyncEntryRecordDto =
        SyncEntryRecordDto(
            id = id,
            kind = "collection",
            title = title,
            createdAt = TEST_TS,
            updatedAt = TEST_TS,
            hlc = hlc,
            collectionSpec = SyncCollectionSpecDto(slug = slug, role = "tag"),
        )

    private fun pageResponse(
        syncSeq: Long,
        hlc: String,
        entries: List<SyncEntryRecordDto> = emptyList(),
        collectionEntries: List<SyncCollectionEntryDto> = emptyList(),
        tombstones: List<SyncTombstoneDto> = emptyList(),
    ): PeerSyncResponseDto =
        PeerSyncResponseDto(
            serverPeerId = "server",
            syncSeq = syncSeq,
            serverHlc = hlc,
            syncTimestamp = TEST_TS,
            hasMore = false,
            entries = entries,
            collectionEntries = collectionEntries,
            tombstones = tombstones,
        )

    private companion object {
        private const val TEST_TS = "2026-12-17T11:30:00Z"
    }
}
