@file:Suppress("StringLiteralDuplication")

package com.grayvines.roche.data

import androidx.room3.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.grayvines.roche.data.local.EntryContentEntity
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
import com.grayvines.roche.data.local.migrateSchemaV19ToV20
import com.grayvines.roche.data.local.updateFeedPodcastSettingsGraph
import com.grayvines.roche.model.NewEpisodesAction
import com.grayvines.roche.model.PodcastFeedSettings
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class Migration20To21Test {
    @TempDir lateinit var tempDir: File

    @Test
    fun `Room MIGRATION_20_21 adds podcast feed settings and entry_content videoUrl cleanly`() =
        runTest {
            val dbFile = File(tempDir, "roche_v20_to_v21.db")
            BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
                createV20Schema(conn)
                seedV20PodcastAndEpisode(conn)
            }

            val migratedDb =
                Room.databaseBuilder<RocheDatabase>(name = dbFile.absolutePath)
                    .setDriver(BundledSQLiteDriver())
                    .addCallback(RocheDatabase.schemaCallback())
                    .addMigrations(*RocheDatabase.allMigrations())
                    .build()
            try {
                verifyMigratedDefaults(migratedDb)
                verifyMigratedUpdates(migratedDb)
            } finally {
                migratedDb.close()
            }
        }

    private suspend fun verifyMigratedDefaults(migratedDb: RocheDatabase) {
        val dao = migratedDb.dao()
        val before = dao.getFeedSourceById("pod-feed-1")!!
        assertEquals(0, before.skipIntroSecs)
        assertEquals(0, before.skipEndingSecs)
        assertNull(before.skipSilence)
        assertEquals("inbox", before.newEpisodesAction)
        assertEquals("", before.includeFilter)
        assertEquals("", before.excludeFilter)
        assertNull(before.minDurationSecs)
        assertNull(dao.getEntryContentById("ep-1")!!.videoUrl)
    }

    private suspend fun verifyMigratedUpdates(migratedDb: RocheDatabase) {
        val dao = migratedDb.dao()
        val before = dao.getFeedSourceById("pod-feed-1")!!
        val nextSettings =
            PodcastFeedSettings(
                autoDownloadEpisodes = true,
                customPlaybackSpeed = 1.5f,
                skipIntroSecs = 45,
                skipEndingSecs = 30,
                skipSilence = true,
                newEpisodesAction = NewEpisodesAction.QUEUE_TOP,
                includeFilter = "interview",
                excludeFilter = "trailer",
                minDurationSecs = 300,
            )
        assertTrue(
            dao.updateFeedPodcastSettingsGraph(
                feedId = "pod-feed-1",
                settings = nextSettings,
                markDirty = true,
                nodeId = "phone-1",
            )
        )
        assertFalse(
            dao.updateFeedPodcastSettingsGraph(
                feedId = "pod-feed-1",
                settings = nextSettings,
                markDirty = true,
                nodeId = "phone-1",
            )
        )

        val after = dao.getFeedSourceById("pod-feed-1")!!
        assertTrue(after.autoDownloadEpisodes)
        assertEquals(1.5f, after.customPlaybackSpeed)
        assertEquals(45, after.skipIntroSecs)
        assertEquals(30, after.skipEndingSecs)
        assertEquals(true, after.skipSilence)
        assertEquals("queue_top", after.newEpisodesAction)
        assertEquals("interview", after.includeFilter)
        assertEquals("trailer", after.excludeFilter)
        assertEquals(300, after.minDurationSecs)
        assertTrue(after.isLocalDirty)
        assertNotEquals(before.hlc, after.hlc)

        val feedRow = dao.getFeedById("pod-feed-1")!!
        assertEquals(45, feedRow.skipIntroSecs)
        assertEquals("queue_top", feedRow.newEpisodesAction)

        dao.upsertEntryContent(
            EntryContentEntity(
                entryId = "ep-1",
                contentType = "video",
                videoUrl = "https://cdn.example.com/ep1.mp4",
            )
        )
        assertEquals("https://cdn.example.com/ep1.mp4", dao.getItemById("ep-1")?.videoUrl)
        assertEquals(
            "https://cdn.example.com/ep1.mp4",
            dao.getAllEntryContentPreviews().first { it.entryId == "ep-1" }.videoUrl,
        )
    }

    private suspend fun createV20Schema(conn: SQLiteConnection) {
        createLegacyV6Tables(conn)
        applyV7ToV20Migrations(conn)
    }

    private fun createLegacyV6Tables(conn: SQLiteConnection) {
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
    }

    private suspend fun applyV7ToV20Migrations(conn: SQLiteConnection) {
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
        migrateSchemaV19ToV20(conn)
        conn.execSQL("PRAGMA user_version = 20")
    }

    private fun seedV20PodcastAndEpisode(conn: SQLiteConnection) {
        conn.execSQL(
            """INSERT INTO `entries` (`id`, `kind`, `title`, `creatorsJson`, `url`, `metadataJson`, """ +
                """`createdAt`, `updatedAt`, `hlc`, `isLocalDirty`) VALUES """ +
                """('pod-feed-1', 'podcast', 'Tech Pod', '[]', 'https://pod.example.com', '{}', """ +
                """'2026-06-01T00:00:00Z', '2026-06-01T00:00:00Z', '001', 0)"""
        )
        conn.execSQL(
            """INSERT INTO `feed_sources` (`collectionId`, `feedUrl`, `sourceType`, `feedTitle`, """ +
                """`pollInterval`, `isActive`, `consecutiveFailures`, `autoDownloadEpisodes`, """ +
                """`hlc`, `isLocalDirty`, `includeShorts`, `fetchFullContent`) VALUES """ +
                """('pod-feed-1', 'https://pod.example.com/feed.xml', 'podcast', 'Tech Pod', """ +
                """30, 1, 0, 0, '001', 0, 0, 0)"""
        )
        conn.execSQL(
            """INSERT INTO `entries` (`id`, `kind`, `title`, `creatorsJson`, `url`, `metadataJson`, """ +
                """`createdAt`, `updatedAt`, `hlc`, `isLocalDirty`) VALUES """ +
                """('ep-1', 'podcast_episode', 'Episode 1', '[]', 'https://pod.example.com/ep1', '{}', """ +
                """'2026-06-01T00:00:00Z', '2026-06-01T00:00:00Z', '001', 0)"""
        )
        conn.execSQL(
            """INSERT INTO `entry_content` (`entryId`, `contentType`, `audioUrl`) VALUES """ +
                """('ep-1', 'audio', 'https://cdn.example.com/ep1.mp3')"""
        )
        conn.execSQL(
            """INSERT INTO `entry_state` (`entryId`, `inboxState`, `progress`, `updatedAt`, """ +
                """`isCachedOffline`, `hlc`, `isLocalDirty`) VALUES """ +
                """('ep-1', 'unread', 0.0, '2026-06-01T00:00:00Z', 0, '001', 0)"""
        )
    }
}
