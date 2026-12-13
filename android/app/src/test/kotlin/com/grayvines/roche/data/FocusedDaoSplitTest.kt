package com.grayvines.roche.data

import androidx.room3.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.grayvines.roche.data.catalog.encodeSqlStringJsonArray
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.local.CatalogEntryDao
import com.grayvines.roche.data.local.CollectionDao
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.DiaryDao
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.ListStatusDao
import com.grayvines.roche.data.local.LocalSyncFlagEntity
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

private const val DAO_TEST_NOW = "2026-11-26T12:00:00Z"
private const val DAO_TEST_HLC = "001795500000000-0000-test"
private const val LARGE_EXCL_COUNT = 1_100
private const val MIN_TS = ""
private const val MAX_TS = "\uFFFF"

class FocusedDaoSplitTest {
    @TempDir lateinit var tempDir: File

    private var managedDbOrNull: ManagedTestDatabase? = null
    private val database: RocheDatabase
        get() = (managedDbOrNull ?: ManagedTestDatabase().also { managedDbOrNull = it }).database

    @AfterEach
    fun tearDown() {
        managedDbOrNull?.close()
        managedDbOrNull = null
    }

    @Test
    fun `focused domain DAOs and delegated composite RocheDao share state and transactions`() =
        runTest {
            database.inWriteTx { seedAllDomainTables(database) }

            assertEquals(
                "Hello Split DAOs",
                database.catalogEntryDao().getEntryById("art-1")?.title,
            )
            assertEquals(1, database.feedDao().getAllFeeds().size)
            assertNotNull(database.inboxDao().getItemById("art-1"))
            assertEquals(1, database.collectionDao().countCollectionEntries("col-1"))
            assertEquals(1, database.diaryDao().getDiaryYearCounts().sumOf { it.count })
            assertEquals("ok", database.syncDao().getLocalSyncFlag("split_dao_flag"))
            assertEquals("HN Top", database.boardDao().getBoardById("board-1")?.title)

            // Verify composite RocheDao delegates @Transaction methods and default arguments.
            val composite = database.dao()
            composite.upsertEntry(makeEntry("art-1", "article", "Updated Via Composite"))
            composite.upsertCollectionSpec(CollectionSpecEntity("col-1", slug = "custom-v2"))
            composite.replaceBoardItemsInTx(
                boardId = "board-1",
                items =
                    listOf(
                        BoardItemEntity(
                            boardId = "board-1",
                            externalId = "hn-1",
                            rank = 1,
                            title = "Story 1",
                            url = "https://example.com/1",
                            fetchedAt = DAO_TEST_NOW,
                        )
                    ),
                snapshotFetchedAt = DAO_TEST_NOW,
            )
            assertEquals(
                "Updated Via Composite",
                database.catalogEntryDao().getEntryById("art-1")?.title,
            )
            assertEquals("custom-v2", database.collectionDao().getCollectionSpecById("col-1")?.slug)
            assertEquals(1, database.boardDao().countBoardItems("board-1"))
            assertTrue(composite.getActiveStartedEntries().isEmpty())
        }

    @Test
    fun `json_each dynamic queries support null and over 1000 excluded ids`() = runTest {
        val listStatus = database.listStatusDao()
        database.inWriteTx {
            seedParameterizedDaoFixture(
                database.catalogEntryDao(),
                database.collectionDao(),
                database.diaryDao(),
            )
        }
        val largeExclJson =
            encodeSqlStringJsonArray((1..LARGE_EXCL_COUNT).map { "fake-$it" } + "m-2")

        assertEquals(
            listOf("m-1", "m-2", "m-3"),
            listStatus.getKindEntriesPageByStatus("movie", "consumed", null, null, 10, 0).map {
                it.id
            },
        )
        assertEquals(
            2,
            listStatus.countKindBeforeByStatus("movie", "Movie C", "m-3", "consumed", null, null),
        )
        assertEquals(
            "m-2",
            listStatus.getKindPrevByStatus("movie", "Movie C", "m-3", "consumed", null, null)?.id,
        )
        assertEquals(
            "m-2",
            listStatus.getKindNextByStatus("movie", "Movie A", "m-1", "consumed", null, null)?.id,
        )

        assertEquals(
            listOf("m-1", "m-3"),
            listStatus
                .getKindEntriesPageByStatus("movie", "consumed", null, largeExclJson, 10, 0)
                .map { it.id },
        )
        assertEquals(
            1,
            listStatus.countKindBeforeByStatus(
                "movie",
                "Movie C",
                "m-3",
                "consumed",
                null,
                largeExclJson,
            ),
        )
        assertEquals(
            "m-1",
            listStatus
                .getKindPrevByStatus("movie", "Movie C", "m-3", "consumed", null, largeExclJson)
                ?.id,
        )
        assertEquals(
            "m-3",
            listStatus
                .getKindNextByStatus("movie", "Movie A", "m-1", "consumed", null, largeExclJson)
                ?.id,
        )
    }

    @Test
    fun `parameterized collection queries honor statusMode kindsJson and excludedJson`() = runTest {
        val collections = database.collectionDao()
        val listStatus = database.listStatusDao()
        database.inWriteTx {
            seedParameterizedDaoFixture(
                database.catalogEntryDao(),
                collections,
                database.diaryDao(),
            )
        }
        val largeExclJson =
            encodeSqlStringJsonArray((1..LARGE_EXCL_COUNT).map { "fake-$it" } + "m-2")
        val moviesJson = encodeSqlStringJsonArray(listOf(EntryKind.MOVIE.wireValue))

        assertEquals(
            listOf("b-1", "m-1", "m-2", "m-3"),
            listStatus.getColEntriesWithAdded("mix-col", "all", null).map { it.entry.id }.sorted(),
        )
        assertEquals(
            listOf("m-1", "m-2", "m-3"),
            listStatus
                .getColEntriesWithAdded("mix-col", "consumed", null)
                .map { it.entry.id }
                .sorted(),
        )
        assertEquals(
            mapOf("movie" to 3, "book" to 1),
            listStatus.getColKindCountsByStatus("mix-col", "all", null).associate {
                it.kind to it.count
            },
        )
        assertEquals(
            mapOf("movie" to 3),
            listStatus.getColKindCountsByStatus("mix-col", "consumed", null).associate {
                it.kind to it.count
            },
        )
        assertEquals(
            setOf("b-1", "m-1"),
            listStatus
                .getColMembersByStatus("mix-col", listOf("b-1", "m-1"), "all", null)
                .map { it.id }
                .toSet(),
        )
        assertEquals(
            listOf("m-1"),
            listStatus
                .getColMembersByStatus("mix-col", listOf("b-1", "m-1"), "consumed", null)
                .map { it.id },
        )
        assertCollectionPaginationAndNeighbors(
            collections,
            listStatus,
            moviesJson,
            largeExclJson,
        )
    }

    @Test
    fun `parameterized diary queries distinguish null consumed and abandoned statuses`() = runTest {
        val diary = database.diaryDao()
        database.inWriteTx {
            seedParameterizedDaoFixture(database.catalogEntryDao(), database.collectionDao(), diary)
        }
        val consumed = ConsumptionStatus.CONSUMED.wireValue
        val abandoned = ConsumptionStatus.ABANDONED.wireValue

        assertEquals(4, diary.getDiaryLogPageNonSong(null, MIN_TS, MAX_TS, 10, 0).size)
        assertEquals(3, diary.getDiaryLogPageNonSong(consumed, MIN_TS, MAX_TS, 10, 0).size)
        assertEquals(
            listOf("b-1"),
            diary.getDiaryLogPageNonSong(abandoned, MIN_TS, MAX_TS, 10, 0).map { it.entryId },
        )

        assertEquals(4, diary.getDiaryMonthCountsNonSong(null, MIN_TS, MAX_TS).single().count)
        assertEquals(3, diary.getDiaryMonthCountsNonSong(consumed, MIN_TS, MAX_TS).single().count)
        assertEquals(1, diary.getDiaryMonthCountsNonSong(abandoned, MIN_TS, MAX_TS).single().count)

        assertEquals(
            mapOf("movie" to 3, "book" to 1),
            diary.getDiaryNonSongKindCounts(null, MIN_TS, MAX_TS).associate { it.kind to it.count },
        )
        assertEquals(
            mapOf("movie" to 3),
            diary.getDiaryNonSongKindCounts(consumed, MIN_TS, MAX_TS).associate {
                it.kind to it.count
            },
        )
        assertEquals(
            mapOf("book" to 1),
            diary.getDiaryNonSongKindCounts(abandoned, MIN_TS, MAX_TS).associate {
                it.kind to it.count
            },
        )

        assertEquals(1, diary.getDiaryLogPageForKind("book", null, MIN_TS, MAX_TS, 10, 0).size)
        assertEquals(0, diary.getDiaryLogPageForKind("book", consumed, MIN_TS, MAX_TS, 10, 0).size)
        assertEquals(1, diary.getDiaryLogPageForKind("book", abandoned, MIN_TS, MAX_TS, 10, 0).size)
        assertEquals(
            1,
            diary.getDiaryMonthCountsForKind("book", abandoned, MIN_TS, MAX_TS).single().count,
        )
        assertTrue(diary.getDiaryMonthCountsForKind("book", consumed, MIN_TS, MAX_TS).isEmpty())
    }

    @Test
    fun `parameterized DAO queries preserve expected SQLite index plans`() = runTest {
        val dbFile = File(tempDir, "query_plan_check.db")
        val fileDb =
            Room.databaseBuilder<RocheDatabase>(name = dbFile.absolutePath)
                .setDriver(BundledSQLiteDriver())
                .addCallback(RocheDatabase.schemaCallback())
                .build()
        try {
            fileDb.inWriteTx {
                seedParameterizedDaoFixture(
                    fileDb.catalogEntryDao(),
                    fileDb.collectionDao(),
                    fileDb.diaryDao(),
                )
            }
        } finally {
            fileDb.close()
        }

        BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
            assertDynamicKindQueryPlan(conn)
            assertCollectionQueryPlan(conn)
            assertDiaryQueryPlan(conn)
        }
    }
}

private suspend fun assertCollectionPaginationAndNeighbors(
    collections: CollectionDao,
    listStatus: ListStatusDao,
    moviesJson: String,
    largeExclJson: String,
) {
    assertEquals(
        listOf("b-1", "m-1", "m-2", "m-3"),
        listStatus.getColPageByStatus("mix-col", "all", null, null, null, 10, 0).map { it.id },
    )
    assertEquals(
        listOf("m-1", "m-3"),
        listStatus
            .getColPageByStatus("mix-col", "consumed", null, moviesJson, largeExclJson, 10, 0)
            .map { it.id },
    )
    assertEquals(
        2,
        listStatus.countColByKindsStatus("mix-col", "consumed", null, moviesJson, largeExclJson),
    )
    assertEquals(
        3,
        listStatus.countColBeforeByStatus("mix-col", "Movie C", "m-3", "all", null, null),
    )
    assertEquals(
        2,
        listStatus.countColBeforeByStatus("mix-col", "Movie C", "m-3", "consumed", null, null),
    )
    assertEquals(
        "m-2",
        listStatus.getColPrevByStatus("mix-col", "Movie C", "m-3", "consumed", null, null)?.id,
    )
    assertEquals(
        "m-1",
        listStatus
            .getColPrevByStatus("mix-col", "Movie C", "m-3", "consumed", null, largeExclJson)
            ?.id,
    )
    assertEquals(
        "m-1",
        listStatus.getColNextByStatus("mix-col", "Book Unconsumed", "b-1", "all", null, null)?.id,
    )
    assertEquals(
        "m-3",
        listStatus
            .getColNextByStatus("mix-col", "Movie A", "m-1", "consumed", null, largeExclJson)
            ?.id,
    )
    assertEquals(4, listStatus.getRandomColByStatus("mix-col", "all", null, 10).size)
    assertEquals(3, listStatus.getRandomColByStatus("mix-col", "consumed", null, 10).size)
    assertEquals(
        listOf("b-1", "m-1", "m-2", "m-3"),
        collections.getCollectionThumbPreviews("mix-col", 10, false).map { it.id },
    )
    assertEquals(
        listOf("m-1", "m-2", "m-3"),
        collections.getCollectionThumbPreviews("mix-col", 10, true).map { it.id },
    )
}

private fun explainQueryPlan(conn: SQLiteConnection, sql: String): List<String> =
    conn.prepare("EXPLAIN QUERY PLAN $sql").use { stmt ->
        buildList {
            while (stmt.step()) {
                add(stmt.getText(3))
            }
        }
    }

private fun assertDynamicKindQueryPlan(conn: SQLiteConnection) {
    val sql =
        "SELECT e.* FROM entries e " +
            "WHERE e.kind = ? AND COALESCE(e.mergedIntoId, '') = '' " +
            "AND (? IS NULL OR e.id NOT IN (SELECT value FROM json_each(?))) " +
            "AND EXISTS (SELECT 1 FROM consumption_log cl " +
            "WHERE cl.entryId = e.id AND cl.status = 'consumed') " +
            "ORDER BY LOWER(e.title) ASC, e.id ASC LIMIT 10 OFFSET 0"
    val plan = explainQueryPlan(conn, sql)
    assertTrue(plan.any { "index_entries_kind_mergedIntoId" in it }, "Plan: $plan")
    assertTrue(plan.any { "index_consumption_log_status_entryId" in it }, "Plan: $plan")
    assertFalse(plan.any { it.startsWith("SCAN e") }, "Unexpected table scan: $plan")
}

private fun assertCollectionQueryPlan(conn: SQLiteConnection) {
    val sql =
        "SELECT e.* FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = ? AND COALESCE(e.mergedIntoId, '') = '' " +
            "AND (? IS NULL OR e.id NOT IN (SELECT value FROM json_each(?))) " +
            "AND (? = 0 OR EXISTS (SELECT 1 FROM consumption_log cl " +
            "WHERE cl.entryId = e.id AND cl.status = 'consumed')) " +
            "ORDER BY LOWER(e.title) ASC, e.id ASC LIMIT 10 OFFSET 0"
    val plan = explainQueryPlan(conn, sql)
    assertTrue(plan.any { "SEARCH ce USING" in it }, "Plan: $plan")
    assertTrue(plan.any { "SEARCH e USING" in it }, "Plan: $plan")
    assertFalse(plan.any { it.startsWith("SCAN ce") || it.startsWith("SCAN e") }, "Plan: $plan")
}

private fun assertDiaryQueryPlan(conn: SQLiteConnection) {
    val sql =
        "SELECT cl.id, cl.entryId FROM entries e " +
            "CROSS JOIN consumption_log cl ON cl.entryId = e.id " +
            "WHERE (e.mergedIntoId IS NULL OR e.mergedIntoId = '') " +
            "AND e.kind IN ('movie', 'book') " +
            "AND (? IS NULL OR +cl.status = ?) " +
            "AND cl.ts >= ? AND cl.ts < ? " +
            "ORDER BY cl.ts DESC, cl.id DESC LIMIT 10 OFFSET 0"
    val plan = explainQueryPlan(conn, sql)
    assertTrue(plan.any { "index_entries_kind_mergedIntoId" in it }, "Plan: $plan")
    assertTrue(plan.any { "index_consumption_log_entryId_ts" in it }, "Plan: $plan")
    assertFalse(plan.any { it.startsWith("SCAN e") || it.startsWith("SCAN cl") }, "Plan: $plan")
}

private suspend fun seedAllDomainTables(database: RocheDatabase) {
    seedInboxAndFeedDomains(database)
    seedCatalogSyncAndBoardDomains(database)
}

private suspend fun seedInboxAndFeedDomains(database: RocheDatabase) {
    val entries = database.catalogEntryDao()
    entries.upsertEntry(makeEntry("feed-1", "publication", "Tech Feed"))
    database
        .feedDao()
        .upsertFeedSource(
            FeedSourceEntity(
                collectionId = "feed-1",
                feedUrl = "https://example.com/rss.xml",
                sourceType = "rss",
                feedTitle = "Tech Feed",
                hlc = DAO_TEST_HLC,
            )
        )
    entries.upsertEntry(makeEntry("art-1", "article", "Hello Split DAOs"))
    database
        .inboxDao()
        .upsertEntryContent(
            EntryContentEntity(entryId = "art-1", contentType = "article", contentText = "Body")
        )
    database
        .inboxDao()
        .upsertEntryState(
            EntryStateEntity(
                entryId = "art-1",
                inboxState = "unread",
                updatedAt = DAO_TEST_NOW,
                hlc = DAO_TEST_HLC,
            )
        )
}

private suspend fun seedCatalogSyncAndBoardDomains(database: RocheDatabase) {
    database.catalogEntryDao().upsertEntry(makeEntry("col-1", "collection", "Custom List"))
    database.collectionDao().upsertCollectionSpec(CollectionSpecEntity("col-1", slug = "custom"))
    database
        .collectionDao()
        .upsertCollectionEntry(
            CollectionEntryEntity("col-1", "art-1", addedAt = DAO_TEST_NOW, hlc = DAO_TEST_HLC)
        )
    database
        .diaryDao()
        .insertConsumptionLogIgnore(
            ConsumptionLogEntity(
                id = "log-1",
                entryId = "art-1",
                ts = DAO_TEST_NOW,
                status = ConsumptionStatus.CONSUMED.wireValue,
                createdAt = DAO_TEST_NOW,
                hlc = DAO_TEST_HLC,
            )
        )
    database.syncDao().upsertLocalSyncFlag(LocalSyncFlagEntity("split_dao_flag", "ok"))
    database
        .boardDao()
        .upsertBoard(
            BoardEntity(
                id = "board-1",
                adapterType = "hacker_news",
                sourceKey = "top",
                sourceUrl = "https://news.ycombinator.com/",
                title = "HN Top",
                createdAt = DAO_TEST_NOW,
                updatedAt = DAO_TEST_NOW,
                hlc = DAO_TEST_HLC,
            )
        )
}

private suspend fun seedParameterizedDaoFixture(
    entries: CatalogEntryDao,
    collections: CollectionDao,
    diary: DiaryDao,
) {
    entries.upsertEntry(makeEntry("mix-col", "collection", "Mix List"))
    collections.upsertCollectionSpec(CollectionSpecEntity("mix-col", slug = "mix"))
    val items =
        listOf(
            makeEntry("m-1", "movie", "Movie A", thumb = "https://img.example/m1.jpg"),
            makeEntry("m-2", "movie", "Movie B", thumb = "https://img.example/m2.jpg"),
            makeEntry("m-3", "movie", "Movie C", thumb = "https://img.example/m3.jpg"),
            makeEntry("b-1", "book", "Book Unconsumed", thumb = "https://img.example/b1.jpg"),
        )
    entries.upsertEntries(items)
    items.forEach { item ->
        collections.upsertCollectionEntry(
            CollectionEntryEntity("mix-col", item.id, addedAt = DAO_TEST_NOW, hlc = DAO_TEST_HLC)
        )
    }
    listOf("m-1", "m-2", "m-3").forEach { id ->
        diary.insertConsumptionLogIgnore(
            ConsumptionLogEntity(
                id = "log-$id",
                entryId = id,
                ts = DAO_TEST_NOW,
                status = ConsumptionStatus.CONSUMED.wireValue,
                createdAt = DAO_TEST_NOW,
                hlc = DAO_TEST_HLC,
            )
        )
    }
    diary.insertConsumptionLogIgnore(
        ConsumptionLogEntity(
            id = "log-b-1",
            entryId = "b-1",
            ts = DAO_TEST_NOW,
            status = ConsumptionStatus.ABANDONED.wireValue,
            createdAt = DAO_TEST_NOW,
            hlc = DAO_TEST_HLC,
        )
    )
}

private fun makeEntry(
    id: String,
    kind: String,
    title: String,
    thumb: String? = null,
): EntryEntity =
    EntryEntity(
        id = id,
        kind = kind,
        title = title,
        thumbnailUrl = thumb,
        createdAt = DAO_TEST_NOW,
        updatedAt = DAO_TEST_NOW,
        hlc = DAO_TEST_HLC,
    )
