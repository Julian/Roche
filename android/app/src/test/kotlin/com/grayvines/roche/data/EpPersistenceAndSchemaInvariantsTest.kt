package com.grayvines.roche.data

import androidx.room3.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.coreJson
import com.grayvines.roche.data.catalog.EpScoreCache
import com.grayvines.roche.data.catalog.UpsertCatalogEntryInput
import com.grayvines.roche.data.catalog.loadCollectionPageFromDao
import com.grayvines.roche.data.catalog.persistSolvedComponents
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.local.BoardItemStateEntity
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.EpComponentCacheEntity
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.deleteEntryCascade
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncCollectionEntryDto
import com.grayvines.roche.data.remote.SyncCollectionSpecDto
import com.grayvines.roche.data.remote.SyncComparisonDto
import com.grayvines.roche.data.remote.SyncConsumptionLogDto
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class EpPersistenceAndSchemaInvariantsTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `ep_component_cache enforces LRU cap and v21 indices satisfy expected query plans`() =
        runTest {
            val dbFile = File(tempDir, "roche_v21_ep_and_plans.db")
            val db =
                Room.databaseBuilder<RocheDatabase>(name = dbFile.absolutePath)
                    .setDriver(BundledSQLiteDriver())
                    .addCallback(RocheDatabase.schemaCallback())
                    .build()
            try {
                val dao = db.dao()
                val d1 = ByteArray(32) { 1 }
                val d2 = ByteArray(32) { 2 }
                val d3 = ByteArray(32) { 3 }
                val blob =
                    ByteArray(18).also {
                        it[0] = 1
                        it[1] = 1
                    }
                persistSolvedComponents(
                    dao = dao,
                    entries =
                        listOf(
                            EpComponentCacheEntity(d1, 1, blob, 100L),
                            EpComponentCacheEntity(d2, 1, blob, 200L),
                            EpComponentCacheEntity(d3, 1, blob, 300L),
                        ),
                    maxEntries = 2,
                )
                assertEquals(2, dao.countEpComponentCacheEntries())
                val remaining = dao.getEpComponentCacheEntries(listOf(d1, d2, d3))
                assertFalse(remaining.any { it.digest.contentEquals(d1) })
                assertTrue(remaining.any { it.digest.contentEquals(d2) })
                assertTrue(remaining.any { it.digest.contentEquals(d3) })
            } finally {
                db.close()
            }

            BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
                assertExpectedQueryPlans(conn)
            }
        }

    @Test
    fun `EP cache persists across restarts solves only target components and preserves Up Next`() =
        runTest {
            val env = TestRocheEnv(tempDir, "ep_persist_test.preferences_pb")
            try {
                val catalog = env.repository.catalog
                val dao = env.database.dao()
                catalog.ensureSystemSeeded()

                val m1 =
                    catalog.logEntry(
                        UpsertCatalogEntryInput(kind = EntryKind.MOVIE, title = "M1"),
                        ConsumptionStatus.CONSUMED,
                    )
                val m2 =
                    catalog.logEntry(
                        UpsertCatalogEntryInput(kind = EntryKind.MOVIE, title = "M2"),
                        ConsumptionStatus.CONSUMED,
                    )
                val b1 =
                    catalog.logEntry(
                        UpsertCatalogEntryInput(kind = EntryKind.BOOK, title = "B1"),
                        ConsumptionStatus.CONSUMED,
                    )
                val b2 =
                    catalog.logEntry(
                        UpsertCatalogEntryInput(kind = EntryKind.BOOK, title = "B2"),
                        ConsumptionStatus.CONSUMED,
                    )
                catalog.recordComparison(listOf(listOf(m1), listOf(m2)))
                catalog.recordComparison(listOf(listOf(b1), listOf(b2)))

                // Target-filtered solving: opening Movies solves ONLY the Movies component (1, not
                // 2).
                val moviesSpec = dao.getCollectionSpecBySlug("movies")!!
                val firstPage = loadCollectionPageFromDao(dao, moviesSpec, catalog.epScoreCache)
                assertEquals(1, catalog.epScoreCache.stats.componentSolves)
                assertEquals(2, firstPage.entries.size)

                // A fresh EpScoreCache simulating cold app launch hydrates Movies from SQLite with
                // 0 solves.
                val coldRestartCache = EpScoreCache()
                val secondPage = loadCollectionPageFromDao(dao, moviesSpec, coldRestartCache)
                assertEquals(0, coldRestartCache.stats.componentSolves)
                assertEquals(firstPage.entries.size, secondPage.entries.size)
                for (i in firstPage.entries.indices) {
                    assertEquals(firstPage.entries[i].entry.id, secondPage.entries[i].entry.id)
                    assertTrue(abs(firstPage.entries[i].mean - secondPage.entries[i].mean) <= 1e-12)
                }

                // Up Next local scope survives overview rebuilds (not evicted by
                // evictUnusedScopes).
                catalog.addCollectionEntry(UP_NEXT_COLLECTION_ID, b1)
                catalog.addCollectionEntry(UP_NEXT_COLLECTION_ID, b2)
                catalog.recordComparison(
                    ordering = listOf(listOf(b1), listOf(b2)),
                    scopeCollectionId = UP_NEXT_COLLECTION_ID,
                )
                catalog.loadCollectionPage(UP_NEXT_COLLECTION_ID)
                val localRecomputesBefore = catalog.epCacheStats.localRecomputes
                catalog.getSnapshot()
                catalog.loadCollectionPage(UP_NEXT_COLLECTION_ID)
                assertEquals(localRecomputesBefore, catalog.epCacheStats.localRecomputes)
            } finally {
                env.close()
            }
        }

    @Test
    fun `v21 FTS5 triggers and integrity checks stay consistent across insert and delete`() =
        runTest {
            val dbFile = File(tempDir, "roche_v21_fts.db")
            val db =
                Room.databaseBuilder<RocheDatabase>(name = dbFile.absolutePath)
                    .setDriver(BundledSQLiteDriver())
                    .addCallback(RocheDatabase.schemaCallback())
                    .build()
            try {
                val dao = db.dao()
                val deepBody = "Intro. " + "w".repeat(4_000) + " DeepFtsToken77 tail."
                dao.upsertItem(
                    InboxItemRow(
                        id = "fts-deep",
                        feedId = null,
                        feedTitle = "Kernel Digest",
                        title = "Extended Essay",
                        url = "https://example.com/deep",
                        author = "Grace Hopper",
                        summary = "Extended summary",
                        contentText = deepBody,
                        contentHtml = "<p>$deepBody</p>",
                        contentType = "article",
                        status = "unread",
                        isFavorite = false,
                        isCachedOffline = false,
                        publishedAt = null,
                        createdAt = "2026-06-02T00:00:00Z",
                        readProgress = 0.0,
                        thumbnailMediaId = null,
                        duration = null,
                    )
                )
                val hits =
                    dao.searchContentFtsSnippets("\"DeepFtsToken77\"*", limit = 20).map {
                        it.entryId
                    }
                assertEquals(listOf("fts-deep"), hits)
                dao.deleteEntryCascade("fts-deep")
                assertTrue(
                    dao.searchContentFtsSnippets("\"DeepFtsToken77\"*", limit = 20).isEmpty()
                )
            } finally {
                db.close()
            }

            BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
                conn.execSQL("INSERT INTO `entries_fts`(`entries_fts`) VALUES('integrity-check')")
                conn.execSQL(
                    "INSERT INTO `entry_content_fts`(`entry_content_fts`) VALUES('integrity-check')"
                )
                conn
                    .prepare(
                        "SELECT COUNT(*) FROM sqlite_master " +
                            "WHERE type = 'trigger' AND name LIKE 'room_fts_content_sync_%'"
                    )
                    .use { stmt ->
                        assertTrue(stmt.step())
                        assertEquals(8L, stmt.getLong(0))
                    }
            }
        }

    @Test
    fun `table revision triggers bump stamps on write and FK cascades`() = runTest {
        ManagedTestDatabase().use { managed ->
            val dao = managed.database.dao()
            seedEntryCascadeGraph(dao)
            seedBoardCascadeGraph(dao)

            val stampBeforeWrite = dao.getRepositoryStamp()
            dao.upsertEntry(
                EntryEntity(
                    id = "e-rev",
                    kind = "movie",
                    title = "Mirror",
                    createdAt = "2026-06-02T00:00:00Z",
                    updatedAt = "2026-06-02T00:00:00Z",
                    hlc = "002",
                )
            )
            val stampAfterWrite = dao.getRepositoryStamp()
            assertTrue(stampAfterWrite.entriesStamp > stampBeforeWrite.entriesStamp)
            assertEquals(stampBeforeWrite.logsStamp, stampAfterWrite.logsStamp)

            dao.deleteRawEntryById("e-book")
            assertTrue(dao.getIdentifiersForEntry("e-book").isEmpty())
            assertTrue(dao.getConsumptionLogsForEntry("e-book").isEmpty())
            assertTrue(dao.getCollectionMemberships("col-keep").isEmpty())

            dao.deleteBoardById("b-cascade")
            assertTrue(dao.getBoardItemsForBoard("b-cascade").isEmpty())
            assertTrue(dao.getBoardItemStatesForBoard("b-cascade").isEmpty())

            val stampAfterCascade = dao.getRepositoryStamp()
            assertTrue(stampAfterCascade.entriesStamp > stampAfterWrite.entriesStamp)
            assertTrue(stampAfterCascade.identsStamp > stampAfterWrite.identsStamp)
            assertTrue(stampAfterCascade.logsStamp > stampAfterWrite.logsStamp)
            assertTrue(stampAfterCascade.membersStamp > stampAfterWrite.membersStamp)
            assertTrue(stampAfterCascade.boardsStamp > stampAfterWrite.boardsStamp)
            assertTrue(stampAfterCascade.boardItemsStamp > stampAfterWrite.boardItemsStamp)
            assertTrue(
                stampAfterCascade.boardItemStatesStamp > stampAfterWrite.boardItemStatesStamp
            )
        }
    }

    private suspend fun seedEntryCascadeGraph(dao: RocheDao) {
        val ts = "2026-06-01T00:00:00Z"
        dao.upsertEntries(
            listOf(
                EntryEntity("e-book", "book", "Solaris", createdAt = ts, updatedAt = ts, hlc = "1"),
                EntryEntity(
                    "col-keep",
                    "collection",
                    "Favs",
                    createdAt = ts,
                    updatedAt = ts,
                    hlc = "1",
                ),
            )
        )
        dao.upsertEntryIdentifier(EntryIdentifierEntity("isbn", "9780156027601", "e-book"))
        dao.upsertCollectionEntry(
            CollectionEntryEntity("col-keep", "e-book", addedAt = ts, hlc = "1")
        )
        dao.upsertConsumptionLog(
            ConsumptionLogEntity("log-cascade", "e-book", ts, "consumed", createdAt = ts, hlc = "1")
        )
    }

    private suspend fun seedBoardCascadeGraph(dao: RocheDao) {
        val ts = "2026-06-01T00:00:00Z"
        dao.upsertBoard(
            BoardEntity(
                id = "b-cascade",
                adapterType = "hacker_news",
                sourceKey = "top",
                sourceUrl = "https://news.ycombinator.com/",
                title = "HN Top",
                createdAt = ts,
                updatedAt = ts,
                hlc = "1",
            )
        )
        dao.insertBoardItems(
            listOf(
                BoardItemEntity(
                    boardId = "b-cascade",
                    externalId = "ext-1",
                    rank = 1,
                    title = "Cascade Story",
                    url = "https://example.com/cascade",
                    fetchedAt = ts,
                )
            )
        )
        dao.upsertBoardItemState(
            BoardItemStateEntity(
                boardId = "b-cascade",
                externalId = "ext-1",
                seenAt = ts,
                lastSeenInSnapshotAt = ts,
                updatedAt = ts,
                hlc = "1",
            )
        )
    }

    @Test
    fun `PeerSyncIn ignores partial-page edges referencing missing entries without FK failure`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                dao.upsertEntry(
                    EntryEntity(
                        id = "e-present",
                        kind = "book",
                        title = "Dune",
                        createdAt = "2026-06-01T00:00:00Z",
                        updatedAt = "2026-06-01T00:00:00Z",
                        hlc = "001",
                    )
                )
                reconcilePeerSyncResponse(
                    dao = dao,
                    response = partialPageMissingParentResponse(),
                    writeLock = managed.database.writeLock,
                )
                assertNotNull(dao.getEntryById("e-present"))
                assertTrue(dao.getAllCollectionEntries().isEmpty())
                assertFalse(dao.hasAnyDiaryLogs())
                assertTrue(dao.getAllComparisonCatalogRefs().isEmpty())
            }
        }

    @Test
    fun `SyncCollectionSpecDto ignores legacy mode and show_in_lists fields on decode`() {
        val raw =
            """{"slug":"legacy","mode":"manual","role":"list","show_in_lists":true,"color":"#abcdef"}"""
        val decoded = coreJson.decodeFromString(SyncCollectionSpecDto.serializer(), raw)
        assertEquals("legacy", decoded.slug)
        assertEquals("list", decoded.role)
        assertNull(decoded.ruleJson)
        assertEquals("#abcdef", decoded.color)
    }

    private fun partialPageMissingParentResponse(): PeerSyncResponseDto =
        PeerSyncResponseDto(
            serverPeerId = "server",
            syncSeq = 1,
            serverHlc = "001780000001000-0000-server",
            syncTimestamp = "2026-06-01T00:00:00Z",
            collectionEntries =
                listOf(
                    SyncCollectionEntryDto(
                        collectionId = "missing-col",
                        entryId = "e-present",
                        addedAt = "2026-06-01T00:00:00Z",
                        hlc = "001780000001000-0000-server",
                    ),
                    SyncCollectionEntryDto(
                        collectionId = "e-present",
                        entryId = "missing-child",
                        addedAt = "2026-06-01T00:00:00Z",
                        hlc = "001780000001000-0000-server",
                    ),
                ),
            consumptionLog =
                listOf(
                    SyncConsumptionLogDto(
                        id = "log-missing",
                        entryId = "missing-entry",
                        ts = "2026-06-01T00:00:00Z",
                        status = "consumed",
                        hlc = "001780000001000-0000-server",
                    )
                ),
            comparisons =
                listOf(
                    SyncComparisonDto(
                        id = "cmp-missing-scope",
                        ts = "2026-06-01T00:00:00Z",
                        scopeCollectionId = "missing-scope",
                        ordering = listOf(listOf("e-present"), listOf("other-id")),
                        hlc = "001780000001000-0000-server",
                    )
                ),
        )

    private fun assertExpectedQueryPlans(conn: SQLiteConnection) {
        val globalCompPlan =
            explainPlan(
                conn,
                "SELECT * FROM comparisons WHERE scopeCollectionId IS NULL OR scopeCollectionId = '' " +
                    "ORDER BY ts ASC, id ASC",
            )
        assertTrue(
            globalCompPlan.any { "index_comparisons_scopeCollectionId_ts" in it },
            "Expected comparisons scope index, got: $globalCompPlan",
        )
        assertFalse(
            globalCompPlan.any { it.startsWith("SCAN comparisons") },
            "Unexpected comparisons full scan: $globalCompPlan",
        )

        val thumbPlan =
            explainPlan(
                conn,
                "SELECT e.id, e.kind, e.thumbnailUrl FROM collection_entries ce " +
                    "CROSS JOIN entries e ON e.id = ce.entryId " +
                    "WHERE ce.collectionId = 'col-1' AND COALESCE(e.mergedIntoId, '') = '' " +
                    "ORDER BY ce.entryId ASC LIMIT 4",
            )
        assertFalse(
            thumbPlan.any { "USE TEMP B-TREE" in it },
            "Thumb preview query should avoid temp B-tree sort: $thumbPlan",
        )

        val addedAtPlan =
            explainPlan(
                conn,
                "SELECT e.*, ce.addedAt FROM collection_entries ce " +
                    "CROSS JOIN entries e ON e.id = ce.entryId " +
                    "WHERE ce.collectionId = 'want_to_read' AND COALESCE(e.mergedIntoId, '') = '' " +
                    "ORDER BY ce.addedAt DESC, ce.entryId DESC LIMIT 10",
            )
        assertTrue(
            addedAtPlan.any { "index_collection_entries_collectionId_addedAt_entryId" in it },
            "Expected addedAt composite index, got: $addedAtPlan",
        )
        assertFalse(
            addedAtPlan.any { "USE TEMP B-TREE" in it },
            "addedAt page query should avoid temp B-tree sort: $addedAtPlan",
        )
    }

    private fun explainPlan(conn: SQLiteConnection, sql: String): List<String> =
        conn.prepare("EXPLAIN QUERY PLAN $sql").use { stmt ->
            buildList {
                while (stmt.step()) {
                    add(stmt.getText(3))
                }
            }
        }
}
