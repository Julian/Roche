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
import com.grayvines.roche.data.local.migrateSchemaV16ToV17
import com.grayvines.roche.data.local.migrateSchemaV17ToV18
import com.grayvines.roche.data.local.migrateSchemaV18ToV19
import com.grayvines.roche.data.local.updateFeedFullContentGraph
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class Migration19To20Test {
    @TempDir lateinit var tempDir: File

    @Test
    fun `Room MIGRATION_19_20 adds fetchFullContent defaulting to false and updates cleanly`() =
        runTest {
            val dbFile = File(tempDir, "roche_v19_to_v20.db")
            BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
                createV19Schema(conn)
                seedV19Feed(conn)
            }

            val migratedDb =
                Room.databaseBuilder<RocheDatabase>(name = dbFile.absolutePath)
                    .setDriver(BundledSQLiteDriver())
                    .addCallback(RocheDatabase.schemaCallback())
                    .addMigrations(*RocheDatabase.allMigrations())
                    .build()
            try {
                val dao = migratedDb.dao()
                val before = dao.getFeedSourceById("rss-feed-1")!!
                assertFalse(before.fetchFullContent)
                assertFalse(dao.getFeedById("rss-feed-1")!!.fetchFullContent)

                val changed =
                    dao.updateFeedFullContentGraph(
                        feedId = "rss-feed-1",
                        fetchFullContent = true,
                        markDirty = true,
                        nodeId = "phone-1",
                    )
                assertTrue(changed)
                val after = dao.getFeedSourceById("rss-feed-1")!!
                assertTrue(after.fetchFullContent)
                assertTrue(after.isLocalDirty)
                assertNotEquals(before.hlc, after.hlc)
                assertEquals(true, dao.getFeedById("rss-feed-1")?.fetchFullContent)
            } finally {
                migratedDb.close()
            }
        }

    private suspend fun createV19Schema(conn: SQLiteConnection) {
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
        applyV7ToV19Migrations(conn)
    }

    private suspend fun applyV7ToV19Migrations(conn: SQLiteConnection) {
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
        migrateSchemaV18ToV19(conn)
        conn.execSQL("PRAGMA user_version = 19")
    }

    private fun seedV19Feed(conn: SQLiteConnection) {
        conn.execSQL(
            """INSERT INTO `entries` (`id`, `kind`, `title`, `creatorsJson`, `url`, `metadataJson`, """ +
                """`createdAt`, `updatedAt`, `hlc`, `isLocalDirty`) VALUES """ +
                """('rss-feed-1', 'publication', 'Summary Blog', '[]', """ +
                """'https://example.com', '{}', """ +
                """'2026-06-01T00:00:00Z', '2026-06-01T00:00:00Z', '001', 0)"""
        )
        conn.execSQL(
            """INSERT INTO `feed_sources` (`collectionId`, `feedUrl`, `sourceType`, `feedTitle`, """ +
                """`pollInterval`, `isActive`, `consecutiveFailures`, `autoDownloadEpisodes`, """ +
                """`hlc`, `isLocalDirty`, `includeShorts`) VALUES """ +
                """('rss-feed-1', 'https://example.com/rss.xml', """ +
                """'rss', 'Summary Blog', 30, 1, 0, 0, '001', 0, 0)"""
        )
    }
}
