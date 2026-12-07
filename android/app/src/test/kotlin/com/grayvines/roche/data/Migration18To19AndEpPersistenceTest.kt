@file:Suppress("MagicNumber", "StringLiteralDuplication")

package com.grayvines.roche.data

import androidx.room3.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.data.catalog.EpScoreCache
import com.grayvines.roche.data.catalog.UpsertCatalogEntryInput
import com.grayvines.roche.data.catalog.loadCollectionPageFromDao
import com.grayvines.roche.data.catalog.persistSolvedComponents
import com.grayvines.roche.data.local.EpComponentCacheEntity
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.migrateCatalogAndSyncSchemaV8
import com.grayvines.roche.data.local.migrateCatalogSchemaV7
import com.grayvines.roche.data.local.migrateSchemaV11ToV12
import com.grayvines.roche.data.local.migrateSchemaV12ToV13
import com.grayvines.roche.data.local.migrateSchemaV13ToV14
import com.grayvines.roche.data.local.migrateSchemaV14ToV15
import com.grayvines.roche.data.local.migrateSchemaV15ToV16
import com.grayvines.roche.data.local.migrateSchemaV16ToV17
import com.grayvines.roche.data.local.migrateSchemaV17ToV18
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class Migration18To19AndEpPersistenceTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `Room MIGRATION_18_19 adds ep_component_cache and addedAt composite index cleanly`() =
        runTest {
            val dbFile = File(tempDir, "roche_v18_to_v19.db")
            BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
                createV18Schema(conn)
            }

            val migratedDb =
                Room.databaseBuilder<RocheDatabase>(name = dbFile.absolutePath)
                    .setDriver(BundledSQLiteDriver())
                    .addCallback(RocheDatabase.schemaCallback())
                    .addMigrations(*RocheDatabase.allMigrations())
                    .build()
            try {
                val dao = migratedDb.dao()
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
                migratedDb.close()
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
                catalog.loadCollectionEntries(UP_NEXT_COLLECTION_ID)
                val localRecomputesBefore = catalog.epCacheStats.localRecomputes
                catalog.getSnapshot()
                catalog.loadCollectionEntries(UP_NEXT_COLLECTION_ID)
                assertEquals(localRecomputesBefore, catalog.epCacheStats.localRecomputes)
            } finally {
                env.close()
            }
        }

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

    private suspend fun createV18Schema(conn: SQLiteConnection) {
        conn.execSQL(
            "CREATE TABLE IF NOT EXISTS `feeds` (" +
                "`id` TEXT NOT NULL, `title` TEXT NOT NULL, `url` TEXT NOT NULL, " +
                "`siteUrl` TEXT, `feedType` TEXT NOT NULL, `description` TEXT, " +
                "`language` TEXT, `pollInterval` INTEGER NOT NULL DEFAULT 30, " +
                "`lastPolled` TEXT, `lastPolledBy` TEXT, `lastError` TEXT, " +
                "`lastErrorBy` TEXT, `isActive` INTEGER NOT NULL DEFAULT 1, " +
                "`autoDownloadEpisodes` INTEGER NOT NULL DEFAULT 0, " +
                "`customPlaybackSpeed` REAL, PRIMARY KEY(`id`))"
        )
        conn.execSQL(
            "CREATE TABLE IF NOT EXISTS `items` (" +
                "`id` TEXT NOT NULL, `feedId` TEXT, `feedTitle` TEXT NOT NULL, " +
                "`title` TEXT NOT NULL, `url` TEXT NOT NULL, `author` TEXT, `summary` TEXT, " +
                "`contentText` TEXT, `contentHtml` TEXT, `contentType` TEXT NOT NULL, " +
                "`status` TEXT NOT NULL, `isFavorite` INTEGER NOT NULL, " +
                "`isCachedOffline` INTEGER NOT NULL, `publishedAt` TEXT, " +
                "`createdAt` TEXT NOT NULL, `readProgress` REAL NOT NULL, " +
                "`thumbnailMediaId` TEXT, `duration` TEXT, `readAt` TEXT, " +
                "`thumbnailUrl` TEXT, `feedUrl` TEXT, `interactionUpdatedAt` TEXT, " +
                "`audioUrl` TEXT, PRIMARY KEY(`id`))"
        )
        conn.execSQL(
            "CREATE TABLE IF NOT EXISTS `item_contents` (`itemId` TEXT NOT NULL, `summary` TEXT, " +
                "`contentText` TEXT, `contentHtml` TEXT, PRIMARY KEY(`itemId`), " +
                "FOREIGN KEY(`itemId`) REFERENCES `items`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)"
        )
        conn.execSQL(
            "CREATE TABLE IF NOT EXISTS `tags` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `color` TEXT, PRIMARY KEY(`id`))"
        )
        conn.execSQL(
            "CREATE TABLE IF NOT EXISTS `item_tags` (`itemId` TEXT NOT NULL, `tagId` TEXT NOT NULL, PRIMARY KEY(`itemId`, `tagId`))"
        )
        conn.execSQL(
            "CREATE TABLE IF NOT EXISTS `pending_mutations` (`entityId` TEXT NOT NULL, " +
                "`isLocalFeed` INTEGER NOT NULL, `isLocalItem` INTEGER NOT NULL, " +
                "`titleOverride` TEXT, `dirtyStatus` TEXT, `dirtyFavorite` INTEGER, " +
                "`dirtyReadProgress` REAL, `dirtyReadAt` TEXT, `addedTagsCsv` TEXT NOT NULL, " +
                "`removedTagsCsv` TEXT NOT NULL, PRIMARY KEY(`entityId`))"
        )
        conn.execSQL(
            "CREATE TABLE IF NOT EXISTS `sync_tombstones` (`entityType` TEXT NOT NULL, " +
                "`naturalKey` TEXT NOT NULL, `deletedAt` TEXT NOT NULL, " +
                "PRIMARY KEY(`entityType`, `naturalKey`))"
        )
        conn.execSQL(
            "CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)"
        )
        applyV7ToV18Migrations(conn)
    }

    private suspend fun applyV7ToV18Migrations(conn: SQLiteConnection) {
        migrateCatalogSchemaV7(conn)
        migrateCatalogAndSyncSchemaV8(conn)
        RocheDatabase.MIGRATION_8_9.migrate(conn)
        RocheDatabase.MIGRATION_9_10.migrate(conn)
        RocheDatabase.MIGRATION_10_11.migrate(conn)
        migrateSchemaV11ToV12(conn)
        migrateSchemaV12ToV13(conn)
        migrateSchemaV13ToV14(conn)
        migrateSchemaV14ToV15(conn)
        migrateSchemaV15ToV16(conn)
        migrateSchemaV16ToV17(conn)
        migrateSchemaV17ToV18(conn)
        conn.execSQL("PRAGMA user_version = 18")
    }
}
