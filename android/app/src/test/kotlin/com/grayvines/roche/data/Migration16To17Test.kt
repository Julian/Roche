@file:Suppress("StringLiteralDuplication")

package com.grayvines.roche.data

import androidx.room3.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.migrateCatalogAndSyncSchemaV8
import com.grayvines.roche.data.local.migrateCatalogSchemaV7
import com.grayvines.roche.data.local.migrateSchemaV11ToV12
import com.grayvines.roche.data.local.migrateSchemaV12ToV13
import com.grayvines.roche.data.local.migrateSchemaV13ToV14
import com.grayvines.roche.data.local.migrateSchemaV14ToV15
import com.grayvines.roche.data.local.migrateSchemaV15ToV16
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class Migration16To17Test {
    @TempDir lateinit var tempDir: File

    @Test
    fun `Room MIGRATION_16_17 adds urlMatchKey columns indices and backfills entries and board_items`() =
        runTest {
            val dbFile = File(tempDir, "roche_v16_to_v17.db")
            BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
                createV16Schema(conn)
                seedV16Rows(conn)
            }

            val migratedDb =
                Room.databaseBuilder<RocheDatabase>(name = dbFile.absolutePath)
                    .setDriver(BundledSQLiteDriver())
                    .addCallback(RocheDatabase.schemaCallback())
                    .addMigrations(*RocheDatabase.allMigrations())
                    .build()
            try {
                val dao = migratedDb.dao()
                val entry = dao.getEntryById("feed-art-1")
                assertEquals("https://example.com/post", entry?.urlMatchKey)

                val boardItems = dao.getBoardItemsByUrlMatchKeys(listOf("https://example.com/post"))
                assertEquals(1, boardItems.size)
                assertEquals("42001", boardItems.single().externalId)
                assertEquals("https://example.com/post", boardItems.single().urlMatchKey)

                // Verify entries_fts remains intact and its UPDATE triggers were restored cleanly.
                val ftsMatches = dao.searchEntryFtsSnippets("Post*").map { it.entryId }
                assertEquals(listOf("feed-art-1"), ftsMatches)
                dao.upsertEntry(entry!!.copy(title = "Updated Title"))
                val updatedFtsMatches = dao.searchEntryFtsSnippets("Updated*").map { it.entryId }
                assertEquals(listOf("feed-art-1"), updatedFtsMatches)
            } finally {
                migratedDb.close()
            }
        }

    private suspend fun createV16Schema(conn: SQLiteConnection) {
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
        applyV7ToV16Migrations(conn)
    }

    private suspend fun applyV7ToV16Migrations(conn: SQLiteConnection) {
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
        conn.execSQL("PRAGMA user_version = 16")
    }

    private fun seedV16Rows(conn: SQLiteConnection) {
        conn.execSQL(
            """INSERT INTO `entries` (`id`, `kind`, `title`, `creatorsJson`, `url`, `releaseYear`, """ +
                """`metadataJson`, `createdAt`, `updatedAt`, `hlc`, `isLocalDirty`) VALUES """ +
                """('feed-art-1', 'article', 'Post Title', '[]', 'http://www.example.com/post/?utm_source=rss#top', 2026, """ +
                """'{}', '2026-06-01T00:00:00Z', '2026-06-01T00:00:00Z', '001', 0)"""
        )
        conn.execSQL(
            """INSERT INTO `boards` (`id`, `adapterType`, `sourceKey`, `sourceUrl`, `sourceConfigJson`, """ +
                """`title`, `orderMode`, `pollInterval`, `isActive`, `consecutiveFailures`, `snapshotHlc`, """ +
                """`createdAt`, `updatedAt`, `hlc`, `isLocalDirty`, `isSnapshotDirty`) VALUES """ +
                """('board-hn', 'hacker_news', 'top', 'https://news.ycombinator.com/', '{"section":"top"}', """ +
                """'Hacker News', 'ranked', 30, 1, 0, '001', '2026-06-01T00:00:00Z', '2026-06-01T00:00:00Z', '001', 0, 0)"""
        )
        conn.execSQL(
            """INSERT INTO `board_items` (`boardId`, `externalId`, `rank`, `title`, `url`, `discussionUrl`, """ +
                """`metadataJson`, `fetchedAt`) VALUES """ +
                """('board-hn', '42001', 1, 'Post Title', 'https://example.com/post', """ +
                """'https://news.ycombinator.com/item?id=42001', '{}', '2026-06-01T00:00:00Z')"""
        )
    }
}
