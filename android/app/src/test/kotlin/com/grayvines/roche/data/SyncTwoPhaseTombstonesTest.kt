package com.grayvines.roche.data

import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_GENERATOR
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_FEED
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ITEM
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.feedNaturalKey
import com.grayvines.roche.core.itemNaturalKey
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionGeneratorEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncCollectionGeneratorDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncTombstoneDto
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.EntryKind
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

private const val SYNC_T1 = "2026-12-09T10:00:00Z"
private const val SYNC_T2 = "2026-12-09T11:00:00Z"
private const val SYNC_T3 = "2026-12-09T12:00:00Z"
private const val SYNC_HLC_1 = "001796810400000-0001-srv"
private const val SYNC_HLC_2 = "001796814000000-0001-srv"
private const val SYNC_HLC_3 = "001796817600000-0001-srv"
private const val TEST_FEED_URL = "https://example.com/feed.xml"
private const val TEST_POST_URL = "https://example.com/post-1"

class SyncTwoPhaseTombstonesTest {
    @TempDir lateinit var tempDir: File

    private var dbOrNull: RocheDatabase? = null

    private fun openDb(): RocheDatabase {
        val existing = dbOrNull
        if (existing != null) return existing
        val dbFile = File(tempDir, "sync-two-phase-tombstones.db")
        val built =
            Room.databaseBuilder<RocheDatabase>(dbFile.absolutePath)
                .setDriver(BundledSQLiteDriver())
                .build()
        dbOrNull = built
        return built
    }

    @AfterEach
    fun tearDown() {
        dbOrNull?.close()
        dbOrNull = null
    }

    @Test
    fun `sync applies collection_entry tombstone after incoming entry merge`() = runTest {
        val db = openDb()
        val dao = db.dao()
        seedMergePair(db, dupMemberHlc = SYNC_HLC_1)

        val response =
            PeerSyncResponseDto(
                serverPeerId = "srv",
                syncSeq = 10L,
                serverHlc = SYNC_HLC_3,
                syncTimestamp = SYNC_T3,
                entries = listOf(mergeDto("alb-dup", "alb-canon", SYNC_T2, SYNC_HLC_2)),
                tombstones =
                    listOf(
                        tombDto(
                            TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                            collectionEntryNaturalKey("col-list", "alb-dup"),
                            SYNC_T3,
                            SYNC_HLC_3,
                        )
                    ),
            )

        reconcilePeerSyncResponse(dao = dao, response = response, writeLock = db.writeLock)

        assertNull(dao.getCollectionEntry("col-list", "alb-dup"))
        assertNull(dao.getCollectionEntry("col-list", "alb-canon"))
    }

    @Test
    fun `folding merged duplicate respects tombstones and clears beaten tombstone`() = runTest {
        val db = openDb()
        val dao = db.dao()
        seedMergePair(db, dupMemberHlc = SYNC_HLC_1)
        db.inWriteTx {
            dao.upsertTombstone(
                TombstoneEntity(
                    entityType = TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                    naturalKey = collectionEntryNaturalKey("col-list", "alb-canon"),
                    deletedAt = SYNC_T2,
                    hlc = SYNC_HLC_2,
                    isLocalDirty = false,
                )
            )
            dao.upsertEntries(listOf(entry("alb-canon-2", EntryKind.ALBUM, "Canon 2")))
            dao.upsertEntries(listOf(entry("alb-dup-2", EntryKind.ALBUM, "Dup 2")))
            dao.upsertCollectionEntry(member("col-list", "alb-dup-2", hlc = SYNC_HLC_3))
            dao.upsertTombstone(
                TombstoneEntity(
                    entityType = TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                    naturalKey = collectionEntryNaturalKey("col-list", "alb-canon-2"),
                    deletedAt = SYNC_T2,
                    hlc = SYNC_HLC_2,
                    isLocalDirty = false,
                )
            )
        }

        val response =
            PeerSyncResponseDto(
                serverPeerId = "srv",
                syncSeq = 11L,
                serverHlc = SYNC_HLC_3,
                syncTimestamp = SYNC_T3,
                entries =
                    listOf(
                        mergeDto("alb-dup", "alb-canon", SYNC_T3, SYNC_HLC_3),
                        mergeDto("alb-dup-2", "alb-canon-2", SYNC_T3, SYNC_HLC_3),
                    ),
            )

        reconcilePeerSyncResponse(dao = dao, response = response, writeLock = db.writeLock)

        assertNull(dao.getCollectionEntry("col-list", "alb-canon"))
        assertNotNull(dao.getCollectionEntry("col-list", "alb-canon-2"))
        val remainingTombs =
            dao.getAllTombstones().filter {
                it.entityType == TOMBSTONE_ENTITY_COLLECTION_ENTRY &&
                    it.naturalKey == collectionEntryNaturalKey("col-list", "alb-canon-2")
            }
        assertEquals(0, remainingTombs.size)
    }

    @Test
    fun `folding merged duplicate preserves higher HLC against older phase-2 tombstone`() =
        runTest {
            val db = openDb()
            val dao = db.dao()
            seedMergePair(db, dupMemberHlc = SYNC_HLC_3)
            db.inWriteTx {
                dao.upsertCollectionEntry(member("col-list", "alb-canon", hlc = SYNC_HLC_1))
            }

            val response =
                PeerSyncResponseDto(
                    serverPeerId = "srv",
                    syncSeq = 12L,
                    serverHlc = SYNC_HLC_3,
                    syncTimestamp = SYNC_T3,
                    entries = listOf(mergeDto("alb-dup", "alb-canon", SYNC_T3, SYNC_HLC_3)),
                    tombstones =
                        listOf(
                            tombDto(
                                TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                                collectionEntryNaturalKey("col-list", "alb-canon"),
                                SYNC_T2,
                                SYNC_HLC_2,
                            )
                        ),
                )

            reconcilePeerSyncResponse(dao = dao, response = response, writeLock = db.writeLock)

            val surviving = dao.getCollectionEntry("col-list", "alb-canon")
            assertNotNull(surviving)
            assertEquals(SYNC_HLC_3, surviving?.hlc)
        }

    @Test
    fun `same-batch item and collection_entry tombstones remove article content and entry`() =
        runTest {
            val db = openDb()
            val dao = db.dao()
            seedFeedArticleInList(db)

            val response =
                PeerSyncResponseDto(
                    serverPeerId = "srv",
                    syncSeq = 13L,
                    serverHlc = SYNC_HLC_2,
                    syncTimestamp = SYNC_T2,
                    tombstones =
                        listOf(
                            tombDto(
                                TOMBSTONE_ENTITY_ITEM,
                                itemNaturalKey(TEST_FEED_URL, TEST_POST_URL),
                                SYNC_T2,
                                SYNC_HLC_2,
                            ),
                            tombDto(
                                TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                                collectionEntryNaturalKey("col-list", "art-1"),
                                SYNC_T2,
                                SYNC_HLC_2,
                            ),
                        ),
                )

            reconcilePeerSyncResponse(dao = dao, response = response, writeLock = db.writeLock)

            assertNull(dao.getCollectionEntry("col-list", "art-1"))
            assertNull(dao.getEntryContentById("art-1"))
            assertNull(dao.getEntryById("art-1"))
        }

    @Test
    fun `same-batch feed and collection_entry tombstones clean up feed article content`() =
        runTest {
            val db = openDb()
            val dao = db.dao()
            seedFeedArticleInList(db)

            val response =
                PeerSyncResponseDto(
                    serverPeerId = "srv",
                    syncSeq = 14L,
                    serverHlc = SYNC_HLC_2,
                    syncTimestamp = SYNC_T2,
                    tombstones =
                        listOf(
                            tombDto(
                                TOMBSTONE_ENTITY_FEED,
                                feedNaturalKey(TEST_FEED_URL),
                                SYNC_T2,
                                SYNC_HLC_2,
                            ),
                            tombDto(
                                TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                                collectionEntryNaturalKey("col-list", "art-1"),
                                SYNC_T2,
                                SYNC_HLC_2,
                            ),
                        ),
                )

            reconcilePeerSyncResponse(dao = dao, response = response, writeLock = db.writeLock)

            assertNull(dao.getFeedSourceById("feed-1"))
            assertNull(dao.getCollectionEntry("col-list", "art-1"))
            assertNull(dao.getEntryContentById("art-1"))
            assertNull(dao.getEntryById("art-1"))
        }

    @Test
    fun `concurrent entry tombstone on duplicate does not delete canonical merge target`() =
        runTest {
            val db = openDb()
            val dao = db.dao()
            seedMergePair(db, dupMemberHlc = SYNC_HLC_1)

            val response =
                PeerSyncResponseDto(
                    serverPeerId = "srv",
                    syncSeq = 15L,
                    serverHlc = SYNC_HLC_3,
                    syncTimestamp = SYNC_T3,
                    entries = listOf(mergeDto("alb-dup", "alb-canon", SYNC_T2, SYNC_HLC_2)),
                    tombstones =
                        listOf(
                            tombDto(TOMBSTONE_ENTITY_ENTRY, "alb-dup", SYNC_T3, SYNC_HLC_3),
                            tombDto(
                                TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                                collectionEntryNaturalKey("col-list", "alb-dup"),
                                SYNC_T3,
                                SYNC_HLC_3,
                            ),
                        ),
                )

            reconcilePeerSyncResponse(dao = dao, response = response, writeLock = db.writeLock)

            assertNotNull(dao.getEntryById("alb-canon"))
            assertNull(dao.getCollectionEntry("col-list", "alb-canon"))
        }

    @Test
    fun `tombstone-only batch loads merge redirects for deferred canonical target`() = runTest {
        val db = openDb()
        val dao = db.dao()
        db.inWriteTx {
            dao.upsertEntries(
                listOf(
                    entry("col-list", EntryKind.COLLECTION, "1001 Albums"),
                    entry("alb-dup", EntryKind.ALBUM, "Dup")
                        .copy(mergedIntoId = "alb-future-canon"),
                )
            )
            dao.upsertCollectionSpec(listSpec("col-list", "1001-albums"))
            dao.upsertCollectionEntry(member("col-list", "alb-dup", hlc = SYNC_HLC_1))
        }

        val response =
            PeerSyncResponseDto(
                serverPeerId = "srv",
                syncSeq = 16L,
                serverHlc = SYNC_HLC_2,
                syncTimestamp = SYNC_T2,
                tombstones =
                    listOf(
                        tombDto(
                            TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                            collectionEntryNaturalKey("col-list", "alb-dup"),
                            SYNC_T2,
                            SYNC_HLC_2,
                        )
                    ),
            )

        reconcilePeerSyncResponse(dao = dao, response = response, writeLock = db.writeLock)

        assertNull(dao.getCollectionEntry("col-list", "alb-dup"))
        val canonKey = collectionEntryNaturalKey("col-list", "alb-future-canon")
        assertNotNull(
            dao.getAllTombstones().firstOrNull {
                it.entityType == TOMBSTONE_ENTITY_COLLECTION_ENTRY && it.naturalKey == canonKey
            }
        )
    }

    @Test
    fun `deferred entry tombstone completes after generator advances away from deleted draw`() =
        runTest {
            val db = openDb()
            val dao = db.dao()
            db.inWriteTx {
                dao.upsertEntries(
                    listOf(
                        entry("col-list", EntryKind.COLLECTION, "1001 Albums"),
                        entry("alb-drawn", EntryKind.ALBUM, "Deleted Draw"),
                    )
                )
                dao.upsertCollectionSpec(listSpec("col-list", "1001-albums"))
                dao.upsertCollectionEntry(member("col-list", "alb-drawn", hlc = SYNC_HLC_1))
                dao.upsertCollectionGenerator(
                    CollectionGeneratorEntity(
                        collectionId = "col-list",
                        enabled = true,
                        currentEntryId = "alb-drawn",
                        drawnAt = SYNC_T1,
                        updatedAt = SYNC_T1,
                        hlc = SYNC_HLC_1,
                    )
                )
            }

            val response =
                PeerSyncResponseDto(
                    serverPeerId = "srv",
                    syncSeq = 17L,
                    serverHlc = SYNC_HLC_2,
                    syncTimestamp = SYNC_T2,
                    collectionGenerators =
                        listOf(
                            SyncCollectionGeneratorDto(
                                collectionId = "col-list",
                                enabled = true,
                                currentEntryId = null,
                                drawnAt = null,
                                updatedAt = SYNC_T2,
                                hlc = SYNC_HLC_2,
                            )
                        ),
                    tombstones =
                        listOf(
                            tombDto(TOMBSTONE_ENTITY_ENTRY, "alb-drawn", SYNC_T2, SYNC_HLC_2),
                            tombDto(
                                TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                                collectionEntryNaturalKey("col-list", "alb-drawn"),
                                SYNC_T2,
                                SYNC_HLC_2,
                            ),
                        ),
                )

            reconcilePeerSyncResponse(dao = dao, response = response, writeLock = db.writeLock)

            assertNull(dao.getCollectionEntry("col-list", "alb-drawn"))
            assertNull(dao.getEntryById("alb-drawn"))
            assertNull(dao.getCollectionGenerator("col-list")?.currentEntryId)
        }

    @Test
    fun `generator tombstone cleans up both canonical and un-folded raw duplicate collection ID`() =
        runTest {
            val db = openDb()
            val dao = db.dao()
            db.inWriteTx {
                dao.upsertEntries(
                    listOf(
                        entry("col-dup", EntryKind.COLLECTION, "Dup List")
                            .copy(mergedIntoId = "col-future-canon")
                    )
                )
                dao.upsertCollectionGenerator(
                    CollectionGeneratorEntity(
                        collectionId = "col-dup",
                        enabled = true,
                        currentEntryId = null,
                        drawnAt = null,
                        updatedAt = SYNC_T1,
                        hlc = SYNC_HLC_1,
                    )
                )
            }

            val response =
                PeerSyncResponseDto(
                    serverPeerId = "srv",
                    syncSeq = 18L,
                    serverHlc = SYNC_HLC_2,
                    syncTimestamp = SYNC_T2,
                    tombstones =
                        listOf(
                            tombDto(
                                TOMBSTONE_ENTITY_COLLECTION_GENERATOR,
                                "col-dup",
                                SYNC_T2,
                                SYNC_HLC_2,
                            )
                        ),
                )

            reconcilePeerSyncResponse(dao = dao, response = response, writeLock = db.writeLock)

            assertNull(dao.getCollectionGenerator("col-dup"))
        }

    private suspend fun seedMergePair(db: RocheDatabase, dupMemberHlc: String) {
        val dao = db.dao()
        db.inWriteTx {
            dao.upsertEntries(
                listOf(
                    entry("col-list", EntryKind.COLLECTION, "1001 Albums"),
                    entry("alb-canon", EntryKind.ALBUM, "Canonical Album"),
                    entry("alb-dup", EntryKind.ALBUM, "Duplicate Album"),
                )
            )
            dao.upsertCollectionSpec(listSpec("col-list", "1001-albums"))
            dao.upsertCollectionEntry(member("col-list", "alb-dup", hlc = dupMemberHlc))
        }
    }

    private suspend fun seedFeedArticleInList(db: RocheDatabase) {
        val dao = db.dao()
        db.inWriteTx {
            dao.upsertEntries(
                listOf(
                    entry("feed-1", EntryKind.PUBLICATION, "Example Feed"),
                    entry("col-list", EntryKind.COLLECTION, "Reading List"),
                    entry("art-1", EntryKind.ARTICLE, "Post 1", url = TEST_POST_URL),
                )
            )
            dao.upsertCollectionSpec(listSpec("col-list", "reading-list"))
            dao.upsertFeedSource(
                FeedSourceEntity(
                    collectionId = "feed-1",
                    feedUrl = TEST_FEED_URL,
                    feedTitle = "Example Feed",
                    hlc = SYNC_HLC_1,
                )
            )
            dao.upsertCollectionEntry(member("feed-1", "art-1", hlc = SYNC_HLC_1))
            dao.upsertCollectionEntry(member("col-list", "art-1", hlc = SYNC_HLC_1))
            dao.upsertEntryState(
                EntryStateEntity(
                    entryId = "art-1",
                    inboxState = "unread",
                    readAt = null,
                    progress = 0.0,
                    interactionUpdatedAt = SYNC_T1,
                    updatedAt = SYNC_T1,
                    hlc = SYNC_HLC_1,
                )
            )
            dao.upsertEntryContent(
                EntryContentEntity(
                    entryId = "art-1",
                    contentHtml = "<p>Body</p>",
                    contentType = "article",
                )
            )
        }
    }

    private fun entry(
        id: String,
        kind: EntryKind,
        title: String,
        url: String? = null,
    ): EntryEntity =
        EntryEntity(
            id = id,
            kind = kind.wireValue,
            title = title,
            creatorsJson = """["Artist"]""",
            url = url,
            createdAt = SYNC_T1,
            updatedAt = SYNC_T1,
            hlc = SYNC_HLC_1,
        )

    private fun listSpec(id: String, slug: String): CollectionSpecEntity =
        CollectionSpecEntity(
            collectionId = id,
            slug = slug,
            role = CollectionRole.LIST.wireValue,
            ruleJson = null,
            color = null,
        )

    private fun member(colId: String, entryId: String, hlc: String): CollectionEntryEntity =
        CollectionEntryEntity(
            collectionId = colId,
            entryId = entryId,
            position = null,
            addedAt = SYNC_T1,
            hlc = hlc,
        )

    private fun mergeDto(
        dupId: String,
        canonId: String,
        updatedAt: String,
        hlc: String,
    ): SyncEntryRecordDto =
        SyncEntryRecordDto(
            id = dupId,
            kind = EntryKind.ALBUM.wireValue,
            title = "Duplicate Album",
            mergedIntoId = canonId,
            updatedAt = updatedAt,
            hlc = hlc,
        )

    private fun tombDto(
        entityType: String,
        naturalKey: String,
        deletedAt: String,
        hlc: String,
    ): SyncTombstoneDto =
        SyncTombstoneDto(
            entityType = entityType,
            naturalKey = naturalKey,
            deletedAt = deletedAt,
            hlc = hlc,
        )
}
