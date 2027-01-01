package com.grayvines.roche.data

import androidx.room3.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.grayvines.roche.core.coreJson
import com.grayvines.roche.data.local.ConfiguredBundledSQLiteDriver
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.MIGRATION_23_24
import com.grayvines.roche.data.local.MIGRATION_24_25
import com.grayvines.roche.data.local.MIGRATION_25_26
import com.grayvines.roche.data.local.MIGRATION_26_27
import com.grayvines.roche.data.local.MIGRATION_27_28
import com.grayvines.roche.data.local.MIGRATION_28_29
import com.grayvines.roche.data.local.MIGRATION_29_30
import com.grayvines.roche.data.local.RocheDatabase
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class RocheDatabaseV24MigrationTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `MIGRATION_23_24 reorders overflow columns, backfills hasDiscussions, preserves data and FTS`() =
        runTest {
            val dbFile = File(tempDir, "migration_23_24.db")
            seedV23DatabaseOnDisk(dbFile)

            val roomScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val db =
                Room.databaseBuilder<RocheDatabase>(name = dbFile.absolutePath)
                    .setDriver(ConfiguredBundledSQLiteDriver())
                    .setQueryCoroutineContext(roomScope.coroutineContext)
                    .addMigrations(
                        MIGRATION_23_24,
                        MIGRATION_24_25,
                        MIGRATION_25_26,
                        MIGRATION_26_27,
                        MIGRATION_27_28,
                        MIGRATION_28_29,
                        MIGRATION_29_30,
                    )
                    .addCallback(RocheDatabase.schemaCallback())
                    .build()
            try {
                val dao = db.dao()
                assertMigratedV23RowsPreserved(dao)
                assertMigratedPreviewRows(dao)
                assertMigratedFtsSearchAndMutations(dao)
            } finally {
                runBlocking { roomScope.coroutineContext[Job]?.cancelAndJoin() }
                db.close()
            }

            BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
                assertColumnOrdersV24(conn)
                assertIntegrityAndForeignKeys(conn)
                assertFtsIntegrity(conn)
                assertHasDiscussionsTriggersWorkOnRawSql(conn)
            }
        }

    private suspend fun assertMigratedV23RowsPreserved(
        dao: com.grayvines.roche.data.local.RocheDao
    ) {
        val withDisc = dao.getEntryById("e-disc")
        assertNotNull(withDisc)
        assertEquals("Discussion Article", withDisc?.title)
        assertTrue(withDisc?.hasDiscussions == true)
        assertEquals(LONG_SUMMARY, withDisc?.summary)

        val unicodeDisc = dao.getEntryById("e-unicode-disc")
        assertTrue(unicodeDisc?.hasDiscussions == true)

        val emptyDisc = dao.getEntryById("e-empty-disc")
        assertFalse(emptyDisc?.hasDiscussions == true)

        val chaptersOnly = dao.getEntryById("e-chapters")
        assertFalse(chaptersOnly?.hasDiscussions == true)
        assertTrue(chaptersOnly?.metadataJson?.contains("chapters") == true)

        val content = dao.getEntryContentById("e-disc")
        assertNotNull(content)
        assertEquals("https://cdn.example.com/ep.mp3", content?.audioUrl)
        assertEquals("42:15", content?.duration)
        assertEquals("Fallback Feed", content?.fallbackFeedTitle)
        assertEquals(LONG_TEXT, content?.contentText)
        assertEquals(LONG_HTML, content?.contentHtml)

        assertEquals("unread", dao.getEntryStateById("e-disc")?.inboxState)
        assertEquals("https://v23.example.com/rss.xml", dao.getFeedSourceById("f-v23")?.feedUrl)
        assertNotNull(dao.getCollectionEntry("f-v23", "e-disc"))
        assertEquals("consumed", dao.getConsumptionLogById("l-v23")?.status)
    }

    private suspend fun assertMigratedPreviewRows(dao: com.grayvines.roche.data.local.RocheDao) {
        val liveIds = dao.getRecentLiveInboxEntryIds(Int.MAX_VALUE)
        val previewsById = dao.getRawPreviewRowsByIds(liveIds).associateBy { it.id }
        assertTrue(previewsById["e-disc"]?.metadataJson?.contains("news.ycombinator.com") == true)
        assertTrue(
            previewsById["e-unicode-disc"]?.metadataJson?.contains("lobste.rs") == true,
            "Expected unicode-escaped discussions key to be preserved in preview",
        )
        assertEquals("{}", previewsById["e-empty-disc"]?.metadataJson)
        assertEquals("{}", previewsById["e-chapters"]?.metadataJson)
    }

    private suspend fun assertMigratedFtsSearchAndMutations(
        dao: com.grayvines.roche.data.local.RocheDao
    ) {
        val existingMatches = dao.searchEntryFtsSnippets("\"Discussion\"").map { it.entryId }
        assertTrue("e-disc" in existingMatches)
        val contentMatches =
            dao.searchContentFtsSnippets("\"UniqueBodyTokenV23\"").map { it.entryId }
        assertTrue("e-disc" in contentMatches)

        dao.upsertEntry(
            EntryEntity(
                id = "e-post-mig",
                kind = "article",
                title = "PostMigrationTitleToken",
                url = "https://example.com/post-mig",
                createdAt = TEST_TS,
                updatedAt = TEST_TS,
                hlc = TEST_HLC,
                metadataJson =
                    """{"discussions":[{"source":"hn","url":"https://news.ycombinator.com/item?id=99"}]}""",
            )
        )
        dao.upsertEntryContent(
            EntryContentEntity(
                entryId = "e-post-mig",
                contentType = "article",
                contentText = "PostMigrationBodyToken",
                contentHtml = "<p>PostMigrationBodyToken</p>",
            )
        )
        assertTrue(dao.getEntryById("e-post-mig")?.hasDiscussions == true)
        assertTrue(
            "e-post-mig" in
                dao.searchEntryFtsSnippets("\"PostMigrationTitleToken\"").map { it.entryId }
        )
        assertTrue(
            "e-post-mig" in
                dao.searchContentFtsSnippets("\"PostMigrationBodyToken\"").map { it.entryId }
        )
    }

    private fun assertColumnOrdersV24(conn: SQLiteConnection) {
        val entryCols = readTableColumnNames(conn, "entries")
        assertEquals(
            listOf(
                "id",
                "kind",
                "title",
                "creatorsJson",
                "url",
                "publishedAt",
                "releaseYear",
                "thumbnailUrl",
                "mergedIntoId",
                "createdAt",
                "updatedAt",
                "hlc",
                "isLocalDirty",
                "urlMatchKey",
                "hasDiscussions",
                "summary",
                "metadataJson",
            ),
            entryCols,
        )

        val contentCols = readTableColumnNames(conn, "entry_content")
        assertEquals(
            listOf(
                "entryId",
                "contentType",
                "audioUrl",
                "videoUrl",
                "duration",
                "thumbnailMediaId",
                "fallbackFeedTitle",
                "contentText",
                "contentHtml",
            ),
            contentCols,
        )
    }

    private fun assertIntegrityAndForeignKeys(conn: SQLiteConnection) {
        val integrity =
            conn.prepare("PRAGMA integrity_check").use { stmt ->
                if (stmt.step()) stmt.getText(0) else ""
            }
        assertEquals("ok", integrity)

        val fkViolations = mutableListOf<String>()
        conn.prepare("PRAGMA foreign_key_check").use { stmt ->
            while (stmt.step()) {
                fkViolations.add("${stmt.getText(0)}:${stmt.getLong(1)}->${stmt.getText(2)}")
            }
        }
        assertTrue(fkViolations.isEmpty(), "Unexpected FK violations: $fkViolations")
    }

    private fun assertFtsIntegrity(conn: SQLiteConnection) {
        conn.execSQL("INSERT INTO `entries_fts`(`entries_fts`) VALUES('integrity-check')")
        conn.execSQL(
            "INSERT INTO `entry_content_fts`(`entry_content_fts`) VALUES('integrity-check')"
        )
    }

    private fun assertHasDiscussionsTriggersWorkOnRawSql(conn: SQLiteConnection) {
        conn.execSQL("PRAGMA recursive_triggers = ON")
        // Raw INSERT with hasDiscussions=0 despite non-empty discussions -> trigger heals to 1
        conn.execSQL(
            "INSERT INTO `entries` (`id`, `kind`, `title`, `creatorsJson`, `createdAt`, " +
                "`updatedAt`, `hlc`, `isLocalDirty`, `hasDiscussions`, `metadataJson`) VALUES " +
                "('e-raw-sql', 'article', 'Raw SQL', '[]', '$TEST_TS', '$TEST_TS', '$TEST_HLC', 0, 0, " +
                """'{"discussions":[{"source":"hn","url":"https://news.ycombinator.com/item?id=1"}]}')"""
        )
        assertEquals(1, readHasDiscussions(conn, "e-raw-sql"))

        val revBeforeUpdate = readEntriesRevision(conn)
        // Raw UPDATE clearing discussions -> trigger heals hasDiscussions back to 0 without double
        // bump
        conn.execSQL("UPDATE `entries` SET `metadataJson` = '{}' WHERE `id` = 'e-raw-sql'")
        assertEquals(0, readHasDiscussions(conn, "e-raw-sql"))
        assertEquals(revBeforeUpdate + 1L, readEntriesRevision(conn))

        // Non-0/1 value (e.g. 2) self-heals directly to exact 0/1
        conn.execSQL(
            "INSERT INTO `entries` (`id`, `kind`, `title`, `creatorsJson`, `createdAt`, " +
                "`updatedAt`, `hlc`, `isLocalDirty`, `hasDiscussions`, `metadataJson`) VALUES " +
                "('e-raw-heal', 'article', 'Heal', '[]', '$TEST_TS', '$TEST_TS', '$TEST_HLC', 0, 2, '{}')"
        )
        assertEquals(0, readHasDiscussions(conn, "e-raw-heal"))
    }

    private fun readHasDiscussions(conn: SQLiteConnection, id: String): Int =
        conn.prepare("SELECT `hasDiscussions` FROM `entries` WHERE `id` = '$id'").use { stmt ->
            if (stmt.step()) stmt.getInt(0) else -1
        }

    private fun readEntriesRevision(conn: SQLiteConnection): Long =
        conn
            .prepare("SELECT `revision` FROM `table_revisions` WHERE `tableName` = 'entries'")
            .use { stmt -> if (stmt.step()) stmt.getLong(0) else -1L }

    private fun readTableColumnNames(conn: SQLiteConnection, table: String): List<String> =
        conn.prepare("PRAGMA table_info(`$table`)").use { stmt ->
            buildList {
                while (stmt.step()) {
                    add(stmt.getText(1))
                }
            }
        }

    private fun seedV23DatabaseOnDisk(dbFile: File) {
        val schemaFile = resolveSchemaV23File()
        val root = coreJson.parseToJsonElement(schemaFile.readText()).jsonObject
        val database = root["database"]!!.jsonObject
        val entities = database["entities"]!!.jsonArray
        val setupQueries = database["setupQueries"]!!.jsonArray

        BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
            for (entityEl in entities) {
                val entity = entityEl.jsonObject
                val tableName = entity["tableName"]!!.jsonPrimitive.content
                val createSql =
                    entity["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", tableName)
                conn.execSQL(createSql)
                val indices = entity["indices"] as? JsonArray
                indices?.forEach { idxEl ->
                    val idxSql =
                        idxEl.jsonObject["createSql"]!!
                            .jsonPrimitive
                            .content
                            .replace("\${TABLE_NAME}", tableName)
                    conn.execSQL(idxSql)
                }
                val triggers = entity["contentSyncTriggers"] as? JsonArray
                triggers?.forEach { trigEl -> conn.execSQL(trigEl.jsonPrimitive.content) }
            }
            for (setupEl in setupQueries) {
                conn.execSQL(setupEl.jsonPrimitive.content)
            }
            conn.execSQL("PRAGMA user_version = 23")
            insertV23SampleRows(conn)
        }
    }

    private fun insertV23SampleRows(conn: SQLiteConnection) {
        val discMeta =
            """{"discussions":[{"source":"hacker_news","url":"https://news.ycombinator.com/item?id=42"}]}"""
        val unicodeDiscMeta =
            """{"\u0064iscussions":[{"source":"lobsters","url":"https://lobste.rs/s/abc123"}]}"""
        val emptyDiscMeta = """{"discussions":[]}"""
        val chaptersMeta = """{"chapters":[{"startMs":0,"title":"Intro"}]}"""

        conn.execSQL(
            "INSERT INTO `entries` (`id`, `kind`, `title`, `creatorsJson`, `url`, `summary`, " +
                "`metadataJson`, `createdAt`, `updatedAt`, `hlc`, `isLocalDirty`) VALUES " +
                "('e-disc', 'article', 'Discussion Article', '[]', 'https://example.com/disc', '$LONG_SUMMARY', '$discMeta', '$TEST_TS', '$TEST_TS', '$TEST_HLC', 0), " +
                "('e-unicode-disc', 'article', 'Unicode Disc', '[]', 'https://example.com/u', NULL, '$unicodeDiscMeta', '$TEST_TS', '$TEST_TS', '$TEST_HLC', 0), " +
                "('e-empty-disc', 'article', 'Empty Disc', '[]', 'https://example.com/e', NULL, '$emptyDiscMeta', '$TEST_TS', '$TEST_TS', '$TEST_HLC', 0), " +
                "('e-chapters', 'podcast_episode', 'Chapters Ep', '[]', 'https://example.com/ep', NULL, '$chaptersMeta', '$TEST_TS', '$TEST_TS', '$TEST_HLC', 0), " +
                "('f-v23', 'publication', 'V23 Feed', '[]', 'https://v23.example.com/', NULL, '{}', '$TEST_TS', '$TEST_TS', '$TEST_HLC', 0)"
        )
        conn.execSQL(
            "INSERT INTO `entry_content` (`entryId`, `contentType`, `contentText`, `contentHtml`, " +
                "`audioUrl`, `duration`, `fallbackFeedTitle`) VALUES " +
                "('e-disc', 'article', '$LONG_TEXT', '$LONG_HTML', 'https://cdn.example.com/ep.mp3', '42:15', 'Fallback Feed')"
        )
        conn.execSQL(
            "INSERT INTO `entry_state` (`entryId`, `inboxState`, `progress`, `updatedAt`, " +
                "`isCachedOffline`, `hlc`, `isLocalDirty`) VALUES " +
                "('e-disc', 'unread', 0.0, '$TEST_TS', 0, '$TEST_HLC', 0), " +
                "('e-unicode-disc', 'unread', 0.0, '$TEST_TS', 0, '$TEST_HLC', 0), " +
                "('e-empty-disc', 'unread', 0.0, '$TEST_TS', 0, '$TEST_HLC', 0), " +
                "('e-chapters', 'unread', 0.0, '$TEST_TS', 0, '$TEST_HLC', 0)"
        )
        conn.execSQL(
            "INSERT INTO `feed_sources` (`collectionId`, `feedUrl`, `sourceType`, `pollInterval`, " +
                "`isActive`, `consecutiveFailures`, `autoDownloadEpisodes`, `skipIntroSecs`, " +
                "`skipEndingSecs`, `newEpisodesAction`, `includeFilter`, `excludeFilter`, `hlc`, " +
                "`isLocalDirty`, `includeShorts`, `fetchFullContent`, `showInInbox`) VALUES " +
                "('f-v23', 'https://v23.example.com/rss.xml', 'rss', 30, 1, 0, 0, 0, 0, 'inbox', '', '', '$TEST_HLC', 0, 0, 0, 1)"
        )
        conn.execSQL(
            "INSERT INTO `collection_entries` (`collectionId`, `entryId`, `addedAt`, `hlc`, `isLocalDirty`) " +
                "VALUES ('f-v23', 'e-disc', '$TEST_TS', '$TEST_HLC', 0)"
        )
        conn.execSQL(
            "INSERT INTO `consumption_log` (`id`, `entryId`, `ts`, `status`, `createdAt`, `hlc`, `isLocalDirty`) " +
                "VALUES ('l-v23', 'e-disc', '$TEST_TS', 'consumed', '$TEST_TS', '$TEST_HLC', 0)"
        )
    }

    private fun resolveSchemaV23File(): File {
        val candidates =
            listOf(
                File("schemas/com.grayvines.roche.data.local.RocheDatabase/23.json"),
                File("app/schemas/com.grayvines.roche.data.local.RocheDatabase/23.json"),
                File("android/app/schemas/com.grayvines.roche.data.local.RocheDatabase/23.json"),
            )
        return candidates.firstOrNull(File::isFile)
            ?: error("Could not locate 23.json schema from ${File("").absolutePath}")
    }

    private companion object {
        private const val TEST_TS = "2026-12-01T00:00:00Z"
        private const val TEST_HLC = "001796000001000-0000-peer"
        private const val LONG_SUMMARY = "Long summary payload for overflow migration test"
        private const val LONG_TEXT = "UniqueBodyTokenV23 plain body content"
        private const val LONG_HTML = "<p>UniqueBodyTokenV23 html body content</p>"
    }
}
