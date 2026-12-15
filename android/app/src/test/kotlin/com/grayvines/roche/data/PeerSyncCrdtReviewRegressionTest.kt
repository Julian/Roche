package com.grayvines.roche.data

import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.TOMBSTONE_ENTITY_FEED
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ITEM
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.deterministicItemId
import com.grayvines.roche.core.itemNaturalKey
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.deleteFeedPreservingHistory
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncFeedSourceDto
import com.grayvines.roche.data.remote.SyncTombstoneDto
import com.grayvines.roche.data.sync.foldMergedDuplicateInDao
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private const val REV_T1 = "2026-06-01T10:00:00Z"
private const val REV_T2 = "2026-06-01T11:00:00Z"
private const val REV_T3 = "2026-06-01T12:00:00Z"
private const val REV_HLC_1 = "001780308000000-0000-peer-a"
private const val REV_HLC_1_5 = "001780309800000-0000-peer-d"
private const val REV_HLC_2 = "001780311600000-0000-peer-b"
private const val REV_HLC_3 = "001780315200000-0000-peer-c"

class PeerSyncCrdtReviewRegressionTest {
    @Test
    fun `synced feed tombstone preserves starred, want-to-read, and multi-feed shared items`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val catalog = CatalogStore(dao = dao, writeLock = managed.database.writeLock)
                catalog.ensureSystemSeeded()
                val f1Url = "https://feed-f1.example.com/rss.xml"
                val f2Url = "https://feed-f2.example.com/rss.xml"
                val f1Id = deterministicFeedId(f1Url)
                val f2Id = deterministicFeedId(f2Url)
                seedSharedAndSavedFeedItems(dao, f1Id, f1Url, f2Id, f2Url)

                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    catalogStore = catalog,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "srv",
                            syncTimestamp = REV_T2,
                            tombstones =
                                listOf(
                                    SyncTombstoneDto(
                                        entityType = TOMBSTONE_ENTITY_FEED,
                                        naturalKey = f1Url,
                                        deletedAt = REV_T2,
                                        hlc = REV_HLC_2,
                                    )
                                ),
                        ),
                )

                assertNull(dao.getFeedSourceById(f1Id))
                assertNotNull(dao.getFeedSourceById(f2Id))
                assertNull(dao.getEntryById("item-evict"))
                assertNotNull(dao.getEntryById("item-starred"))
                assertNotNull(dao.getCollectionEntry(STARRED_COLLECTION_ID, "item-starred"))
                assertNotNull(dao.getEntryById("item-wtr"))
                assertNotNull(dao.getCollectionEntry(WANT_TO_READ_COLLECTION_ID, "item-wtr"))
                assertNotNull(dao.getEntryById("item-custom-want"))
                assertNotNull(dao.getCollectionEntry("col-want-custom", "item-custom-want"))
                assertNotNull(dao.getEntryById("item-shared"))
                assertEquals("unread", dao.getEntryStateById("item-shared")?.inboxState)
                assertNotNull(dao.getCollectionEntry(f2Id, "item-shared"))
            }
        }

    @Test
    fun `local-only feed deletion evicts higher-HLC children and deletes feed row`() = runTest {
        ManagedTestDatabase().use { managed ->
            val dao = managed.database.dao()
            val lanUrl = "http://192.168.1.10/rss.xml"
            val feedId = deterministicFeedId(lanUrl)
            seedFeedRow(dao, feedId, lanUrl, "LAN Feed", REV_HLC_1, REV_HLC_1)
            dao.upsertEntry(
                revEntry("lan-child", url = "http://192.168.1.10/post-1", hlc = REV_HLC_3)
            )
            dao.upsertEntryState(
                EntryStateEntity("lan-child", "unread", updatedAt = REV_T3, hlc = REV_HLC_3)
            )
            dao.upsertCollectionEntry(
                CollectionEntryEntity(feedId, "lan-child", null, REV_T3, REV_HLC_3)
            )

            dao.deleteFeedPreservingHistory(
                feedId = feedId,
                recordTombstones = false,
                hlcOverride = REV_HLC_2,
            )

            assertNull(dao.getEntryById("lan-child"))
            assertNull(dao.getFeedSourceById(feedId))
            assertNull(dao.getEntryById(feedId))
        }
    }

    @Test
    fun `synced item tombstone on history entry keeps entries hlc and dirty flag for concurrent edit`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val itemUrl = "https://example.com/hist-dirty"
                val id = deterministicItemId(null, itemUrl)
                seedDirtyHistoryEntry(dao, id, itemUrl)

                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "srv",
                            syncTimestamp = REV_T2,
                            tombstones =
                                listOf(
                                    SyncTombstoneDto(
                                        entityType = TOMBSTONE_ENTITY_ITEM,
                                        naturalKey = itemNaturalKey(null, itemUrl),
                                        deletedAt = REV_T2,
                                        hlc = REV_HLC_2,
                                    )
                                ),
                        ),
                )

                val entryAfterTomb = checkNotNull(dao.getEntryById(id))
                assertEquals(REV_HLC_1, entryAfterTomb.hlc)
                assertTrue(entryAfterTomb.isLocalDirty)
                val stateAfterTomb = checkNotNull(dao.getEntryStateById(id))
                assertEquals("none", stateAfterTomb.inboxState)
                assertEquals(REV_HLC_2, stateAfterTomb.hlc)

                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "srv",
                            syncTimestamp = REV_T3,
                            entries =
                                listOf(
                                    SyncEntryRecordDto(
                                        id = id,
                                        kind = "article",
                                        title = "Concurrent Peer Title",
                                        url = itemUrl,
                                        hlc = REV_HLC_1_5,
                                    )
                                ),
                        ),
                )
                val afterEdit = checkNotNull(dao.getEntryById(id))
                assertEquals("Concurrent Peer Title", afterEdit.title)
                assertEquals(REV_HLC_1_5, afterEdit.hlc)
            }
        }

    @Test
    fun `deferred feed URL collision leaves entry intact and feed config rename syncs entry title`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val urlA = "https://a.example.com/rss"
                val urlB = "https://b.example.com/rss"
                val urlC = "https://c.example.com/rss"
                val feedAId = deterministicFeedId(urlA)
                val feedBId = deterministicFeedId(urlB)
                val feedCId = deterministicFeedId(urlC)
                seedFeedRow(dao, feedAId, urlA, "Feed A", REV_HLC_1, REV_HLC_1, isLocalDirty = true)
                seedFeedRow(dao, feedBId, urlB, "Feed B", REV_HLC_1, REV_HLC_1)
                seedFeedRow(dao, feedCId, urlC, "Old Title", REV_HLC_3, REV_HLC_1)

                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "srv",
                            syncTimestamp = REV_T2,
                            entries =
                                listOf(
                                    feedSyncDto(feedAId, urlB, "Feed A Moved", REV_HLC_2),
                                    feedSyncDto(feedCId, urlC, "New Title", REV_HLC_2),
                                ),
                        ),
                )

                assertEquals(urlA, dao.getFeedSourceById(feedAId)?.feedUrl)
                val entryA = checkNotNull(dao.getEntryById(feedAId))
                assertEquals(urlA, entryA.url)
                assertEquals(REV_HLC_1, entryA.hlc)
                assertTrue(entryA.isLocalDirty)

                assertEquals("New Title", dao.getFeedSourceById(feedCId)?.feedTitle)
                assertEquals("New Title", dao.getEntryById(feedCId)?.title)
            }
        }

    @Test
    fun `incoming item tombstone matches aliased url identifier and duplicate fold preserves videoUrl`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val aliasedUrl = "https://aliased.example.com/post"
                dao.upsertEntry(
                    revEntry("art-alias", url = "https://origin.example.com/raw", hlc = REV_HLC_1)
                )
                dao.upsertEntryState(
                    EntryStateEntity("art-alias", "unread", updatedAt = REV_T1, hlc = REV_HLC_1)
                )
                dao.upsertEntryIdentifier(
                    EntryIdentifierEntity("url", canonicalizeSyncUrl(aliasedUrl), "art-alias")
                )

                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "srv",
                            syncTimestamp = REV_T2,
                            tombstones =
                                listOf(
                                    SyncTombstoneDto(
                                        entityType = TOMBSTONE_ENTITY_ITEM,
                                        naturalKey = itemNaturalKey(null, aliasedUrl),
                                        deletedAt = REV_T2,
                                        hlc = REV_HLC_2,
                                    )
                                ),
                        ),
                )
                assertNull(dao.getEntryById("art-alias"))

                seedVideoFoldPairs(dao)
                foldMergedDuplicateInDao(dao, "vid-dup", "vid-canon", REV_T3)
                foldMergedDuplicateInDao(dao, "vid-keep-dup", "vid-keep-canon", REV_T3)
                assertEquals(
                    "https://cdn.example.com/backfilled.mp4",
                    dao.getEntryContentById("vid-canon")?.videoUrl,
                )
                assertEquals(
                    "https://cdn.example.com/canonical.mp4",
                    dao.getEntryContentById("vid-keep-canon")?.videoUrl,
                )
            }
        }
}

private fun revEntry(
    id: String,
    kind: String = "article",
    title: String = id,
    url: String? = null,
    hlc: String = REV_HLC_1,
    isLocalDirty: Boolean = false,
): EntryEntity =
    EntryEntity(
        id = id,
        kind = kind,
        title = title,
        url = url,
        createdAt = REV_T1,
        updatedAt = REV_T1,
        hlc = hlc,
        isLocalDirty = isLocalDirty,
    )

private fun feedSyncDto(
    feedId: String,
    feedUrl: String,
    title: String,
    hlc: String,
): SyncEntryRecordDto =
    SyncEntryRecordDto(
        id = feedId,
        kind = "collection",
        title = title,
        url = feedUrl,
        hlc = hlc,
        feedSource = SyncFeedSourceDto(feedUrl = feedUrl, feedTitle = title, hlc = hlc),
    )

private suspend fun seedFeedRow(
    dao: RocheDao,
    feedId: String,
    feedUrl: String,
    title: String,
    entryHlc: String,
    fsHlc: String,
    isLocalDirty: Boolean = false,
) {
    dao.upsertEntry(
        revEntry(
            id = feedId,
            kind = "collection",
            title = title,
            url = feedUrl,
            hlc = entryHlc,
            isLocalDirty = isLocalDirty,
        )
    )
    dao.upsertFeedSource(
        FeedSourceEntity(
            collectionId = feedId,
            feedUrl = feedUrl,
            feedTitle = title,
            hlc = fsHlc,
            isLocalDirty = isLocalDirty,
        )
    )
    dao.upsertCollectionSpec(CollectionSpecEntity(collectionId = feedId, role = "feed"))
}

private suspend fun seedSharedAndSavedFeedItems(
    dao: RocheDao,
    f1Id: String,
    f1Url: String,
    f2Id: String,
    f2Url: String,
) {
    seedFeedRow(dao, f1Id, f1Url, "Feed One", REV_HLC_1, REV_HLC_1)
    seedFeedRow(dao, f2Id, f2Url, "Feed Two", REV_HLC_1, REV_HLC_1)
    dao.upsertEntry(revEntry("col-want-custom", kind = "collection", title = "Want Custom"))
    dao.upsertCollectionSpec(CollectionSpecEntity("col-want-custom", "want-custom", "want"))
    val itemSpecs =
        listOf(
            "item-evict" to "https://feed-f1.example.com/evict",
            "item-starred" to "https://feed-f1.example.com/starred",
            "item-wtr" to "https://feed-f1.example.com/wtr",
            "item-custom-want" to "https://feed-f1.example.com/custom-want",
            "item-shared" to "https://feed-f1.example.com/shared",
        )
    dao.upsertEntries(itemSpecs.map { (id, url) -> revEntry(id, url = url, hlc = REV_HLC_1) })
    itemSpecs.forEach { (id, _) ->
        dao.upsertEntryState(EntryStateEntity(id, "unread", updatedAt = REV_T1, hlc = REV_HLC_1))
    }
    dao.upsertCollectionEntries(
        listOf(
            CollectionEntryEntity(f1Id, "item-evict", null, REV_T1, REV_HLC_1),
            CollectionEntryEntity(f1Id, "item-starred", null, REV_T1, REV_HLC_1),
            CollectionEntryEntity(STARRED_COLLECTION_ID, "item-starred", null, REV_T1, REV_HLC_1),
            CollectionEntryEntity(f1Id, "item-wtr", null, REV_T1, REV_HLC_1),
            CollectionEntryEntity(WANT_TO_READ_COLLECTION_ID, "item-wtr", null, REV_T1, REV_HLC_1),
            CollectionEntryEntity(f1Id, "item-custom-want", null, REV_T1, REV_HLC_1),
            CollectionEntryEntity("col-want-custom", "item-custom-want", null, REV_T1, REV_HLC_1),
            CollectionEntryEntity(f1Id, "item-shared", null, REV_T1, REV_HLC_1),
            CollectionEntryEntity(f2Id, "item-shared", null, REV_T1, REV_HLC_1),
        )
    )
}

private suspend fun seedDirtyHistoryEntry(dao: RocheDao, id: String, itemUrl: String) {
    dao.upsertEntry(
        revEntry(
            id = id,
            title = "Original Title",
            url = itemUrl,
            hlc = REV_HLC_1,
            isLocalDirty = true,
        )
    )
    dao.upsertEntryState(EntryStateEntity(id, "unread", updatedAt = REV_T1, hlc = REV_HLC_1))
    dao.upsertConsumptionLog(
        ConsumptionLogEntity("log-hist-dirty", id, REV_T1, "started", null, REV_T1, REV_HLC_1)
    )
}

private suspend fun seedVideoFoldPairs(dao: RocheDao) {
    dao.upsertEntries(
        listOf(
            revEntry("vid-canon", kind = "video", title = "Canon Video"),
            revEntry("vid-dup", kind = "video", title = "Dup Video"),
            revEntry("vid-keep-canon", kind = "video", title = "Keep Canon Video"),
            revEntry("vid-keep-dup", kind = "video", title = "Keep Dup Video"),
        )
    )
    dao.upsertEntryContent(
        EntryContentEntity("vid-canon", contentType = "video", contentHtml = "<p>Canon</p>")
    )
    dao.upsertEntryContent(
        EntryContentEntity(
            entryId = "vid-dup",
            contentType = "video",
            contentHtml = "<p>Dup</p>",
            videoUrl = "https://cdn.example.com/backfilled.mp4",
        )
    )
    dao.upsertEntryContent(
        EntryContentEntity(
            entryId = "vid-keep-canon",
            contentType = "video",
            contentHtml = "<p>Keep</p>",
            videoUrl = "https://cdn.example.com/canonical.mp4",
        )
    )
    dao.upsertEntryContent(
        EntryContentEntity(
            entryId = "vid-keep-dup",
            contentType = "video",
            contentHtml = "<p>Other</p>",
            videoUrl = "https://cdn.example.com/other.mp4",
        )
    )
}
