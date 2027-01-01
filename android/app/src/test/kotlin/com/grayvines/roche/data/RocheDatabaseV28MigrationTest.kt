package com.grayvines.roche.data

import androidx.room3.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.grayvines.roche.core.coreJson
import com.grayvines.roche.data.local.COUNT_VISIBLE_UNREAD_INBOX_SQL
import com.grayvines.roche.data.local.ConfiguredBundledSQLiteDriver
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FEED_STATS_SQL
import com.grayvines.roche.data.local.IN_PROGRESS_READER_ENTRY_IDS_SQL
import com.grayvines.roche.data.local.MIGRATION_27_28
import com.grayvines.roche.data.local.MIGRATION_28_29
import com.grayvines.roche.data.local.MIGRATION_29_30
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.VISIBLE_RECENT_INBOX_IDS_SQL
import com.grayvines.roche.data.local.VISIBLE_UNREAD_BATCH_DISMISS_SUMMARY_SQL
import com.grayvines.roche.data.local.VISIBLE_UNREAD_INBOX_IDS_SQL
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

class RocheDatabaseV28MigrationTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `MIGRATION_27_28 adds sortTs column, backfills values, builds indexes, and installs triggers`() =
        runTest {
            val dbFile = File(tempDir, "migration_27_28.db")
            seedV27DatabaseOnDisk(dbFile)

            val roomScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val db =
                Room.databaseBuilder<RocheDatabase>(name = dbFile.absolutePath)
                    .setDriver(ConfiguredBundledSQLiteDriver())
                    .setQueryCoroutineContext(roomScope.coroutineContext)
                    .addMigrations(MIGRATION_27_28, MIGRATION_28_29, MIGRATION_29_30)
                    .addCallback(RocheDatabase.schemaCallback())
                    .build()
            try {
                val dao = db.dao()
                assertEquals(TS_PUB_NEW, dao.getEntryStateById("e-pub")?.sortTs)
                assertEquals(TS_CREATED_FALLBACK, dao.getEntryStateById("e-created")?.sortTs)
                assertEquals(TS_DISMISSED, dao.getEntryStateById("e-dismissed")?.sortTs)
                assertEquals(TS_IN_PROGRESS, dao.getEntryStateById("e-prog")?.sortTs)

                assertSortTsTriggersThroughRoomDao(dao)
            } finally {
                runBlocking { roomScope.coroutineContext[Job]?.cancelAndJoin() }
                db.close()
            }

            ConfiguredBundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
                assertIntegrityAndV28SchemaObjects(conn)
                assertSortTsTriggersAndNoRevBumpOnRawSql(conn)
                assertV28Pragmas(conn)
                assertV28QueryPlans(conn)
            }
        }

    private suspend fun assertSortTsTriggersThroughRoomDao(
        dao: com.grayvines.roche.data.local.RocheDao
    ) {
        dao.upsertEntry(
            EntryEntity(
                id = "e-trig",
                kind = "article",
                title = "Trigger Item",
                publishedAt = TS_TRIG_INITIAL,
                createdAt = TS_TRIG_CREATED,
                updatedAt = TS_TRIG_CREATED,
                hlc = TEST_HLC,
            )
        )
        val statesRevBeforeInsert = dao.getRepositoryStamp().statesStamp
        // Passing default sortTs = "" must self-heal via tr_entry_state_sort_ts_ai without double
        // revision bump.
        dao.upsertEntryState(
            EntryStateEntity(
                entryId = "e-trig",
                inboxState = "unread",
                updatedAt = TS_TRIG_CREATED,
                hlc = TEST_HLC,
            )
        )
        assertEquals(TS_TRIG_INITIAL, dao.getEntryStateById("e-trig")?.sortTs)
        assertEquals(statesRevBeforeInsert + 1L, dao.getRepositoryStamp().statesStamp)

        // Room @Update carrying default sortTs = "" must self-heal via tr_entry_state_sort_ts_au.
        val statesRevBeforeUpdate = dao.getRepositoryStamp().statesStamp
        dao.updateEntryStates(
            listOf(
                EntryStateEntity(
                    entryId = "e-trig",
                    inboxState = "dismissed",
                    updatedAt = TS_TRIG_UPDATED,
                    hlc = TEST_HLC,
                )
            )
        )
        assertEquals(TS_TRIG_INITIAL, dao.getEntryStateById("e-trig")?.sortTs)
        assertEquals(statesRevBeforeUpdate + 1L, dao.getRepositoryStamp().statesStamp)

        // Updating entries.publishedAt must propagate into entry_state.sortTs without bumping
        // entry_state table_revisions.
        val statesRevBeforeEntryEdit = dao.getRepositoryStamp().statesStamp
        val entriesRevBeforeEntryEdit = dao.getRepositoryStamp().entriesStamp
        val existingEntry = dao.getEntryById("e-trig")!!
        dao.upsertEntry(existingEntry.copy(publishedAt = TS_TRIG_UPDATED))
        assertEquals(TS_TRIG_UPDATED, dao.getEntryStateById("e-trig")?.sortTs)
        assertEquals(entriesRevBeforeEntryEdit + 1L, dao.getRepositoryStamp().entriesStamp)
        assertEquals(statesRevBeforeEntryEdit, dao.getRepositoryStamp().statesStamp)

        // Clearing entries.publishedAt to null must fall back to createdAt in entry_state.sortTs.
        dao.upsertEntry(existingEntry.copy(publishedAt = null))
        assertEquals(TS_TRIG_CREATED, dao.getEntryStateById("e-trig")?.sortTs)
        assertEquals(statesRevBeforeEntryEdit, dao.getRepositoryStamp().statesStamp)
    }

    private fun assertIntegrityAndV28SchemaObjects(conn: SQLiteConnection) {
        val integrity =
            conn.prepare("PRAGMA integrity_check").use { stmt ->
                if (stmt.step()) stmt.getText(0) else ""
            }
        assertEquals("ok", integrity)

        val fkViolations = mutableListOf<String>()
        conn.prepare("PRAGMA foreign_key_check").use { stmt ->
            while (stmt.step()) {
                fkViolations.add("${stmt.getText(0)}:${stmt.getLong(1)}")
            }
        }
        assertTrue(fkViolations.isEmpty(), "Unexpected FK violations: $fkViolations")

        val indices = HashSet<String>()
        conn.prepare("SELECT `name` FROM `sqlite_master` WHERE `type` = 'index'").use { stmt ->
            while (stmt.step()) {
                indices.add(stmt.getText(0))
            }
        }
        assertFalse(
            "index_entry_state_inboxState" in indices,
            "Redundant single-column index_entry_state_inboxState must be dropped in v28",
        )
        assertTrue("index_entry_state_inboxState_sortTs_entryId" in indices)
        assertTrue("index_entry_state_progress_entryId" in indices)

        val triggers = HashMap<String, String>()
        conn
            .prepare(
                "SELECT `name`, COALESCE(`sql`, '') FROM `sqlite_master` WHERE `type` = 'trigger'"
            )
            .use { stmt ->
                while (stmt.step()) {
                    triggers[stmt.getText(0)] = stmt.getText(1)
                }
            }
        assertNotNull(triggers["tr_entry_state_sort_ts_ai"])
        assertNotNull(triggers["tr_entry_state_sort_ts_au"])
        val entriesSortTsTrigger = triggers["tr_entries_sort_ts_au"]
        assertNotNull(entriesSortTsTrigger)
        assertTrue(
            entriesSortTsTrigger!!.contains(
                "WHEN COALESCE(OLD.`publishedAt`, OLD.`createdAt`) IS NOT " +
                    "COALESCE(NEW.`publishedAt`, NEW.`createdAt`)"
            ),
            "tr_entries_sort_ts_au must guard with WHEN clause: $entriesSortTsTrigger",
        )

        val revEntryStateAu = triggers["tr_rev_entry_state_au"]
        assertNotNull(revEntryStateAu)
        assertFalse(
            revEntryStateAu!!.contains("`sortTs`"),
            "tr_rev_entry_state_au must exclude sortTs: $revEntryStateAu",
        )
        assertFalse(
            revEntryStateAu.contains("`isLocalDirty`"),
            "tr_rev_entry_state_au must exclude isLocalDirty: $revEntryStateAu",
        )
    }

    private fun assertSortTsTriggersAndNoRevBumpOnRawSql(conn: SQLiteConnection) {
        val statesRevBefore = readRevision(conn, "entry_state")
        // Writing a stale sortTs via raw SQL self-heals in 1 step and does NOT bump entry_state
        // revision.
        conn.execSQL(
            "UPDATE `entry_state` SET `sortTs` = '1999-01-01T00:00:00Z' WHERE `entryId` = 'e-pub'"
        )
        assertEquals(TS_PUB_NEW, readSortTs(conn, "e-pub"))
        assertEquals(statesRevBefore, readRevision(conn, "entry_state"))

        // Tampering with a trigger body must self-heal on next Room onOpen.
        conn.execSQL("DROP TRIGGER IF EXISTS `tr_entries_sort_ts_au`")
        conn.execSQL(
            "CREATE TRIGGER `tr_entries_sort_ts_au` AFTER UPDATE OF `publishedAt` ON `entries` " +
                "BEGIN SELECT 1; END"
        )
        runBlocking { RocheDatabase.schemaCallback().onOpen(conn) }
        val healedSql =
            conn
                .prepare(
                    "SELECT COALESCE(`sql`, '') FROM `sqlite_master` " +
                        "WHERE `type` = 'trigger' AND `name` = 'tr_entries_sort_ts_au'"
                )
                .use { stmt -> if (stmt.step()) stmt.getText(0) else "" }
        assertTrue(
            healedSql.contains("WHEN COALESCE(OLD.`publishedAt`, OLD.`createdAt`)"),
            "Expected onOpen to self-heal outdated tr_entries_sort_ts_au SQL: $healedSql",
        )
    }

    private fun assertV28Pragmas(conn: SQLiteConnection) {
        assertEquals(1, readPragmaInt(conn, "PRAGMA recursive_triggers"))
        assertEquals(-8_192, readPragmaInt(conn, "PRAGMA cache_size"))
        assertEquals(2, readPragmaInt(conn, "PRAGMA temp_store"))
        if ("64" in System.getProperty("os.arch").orEmpty()) {
            assertEquals(536_870_912, readPragmaInt(conn, "PRAGMA mmap_size"))
        }
        ConfiguredBundledSQLiteDriver().open(":memory:").use { memConn ->
            assertEquals(-8_192, readPragmaInt(memConn, "PRAGMA cache_size"))
            val memMmap = readPragmaIntOrNull(memConn, "PRAGMA mmap_size")
            assertTrue(
                memMmap == null || memMmap == 0,
                "Expected :memory: connection to leave mmap disabled, got $memMmap",
            )
        }
    }

    private fun assertV28QueryPlans(conn: SQLiteConnection) {

        val unreadSql =
            VISIBLE_UNREAD_INBOX_IDS_SQL.replace(":formatMode", "'all'").replace(":limit", "20")
        val unreadPlan = explainPlan(conn, unreadSql)
        assertTrue(
            unreadPlan.any { "index_entry_state_inboxState_sortTs_entryId" in it },
            "Expected sortTs composite index in VISIBLE_UNREAD_INBOX_IDS_SQL plan: $unreadPlan",
        )
        assertFalse(
            unreadPlan.any { "USE TEMP B-TREE FOR ORDER BY" in it },
            "Expected zero TEMP B-TREE sort in VISIBLE_UNREAD_INBOX_IDS_SQL plan: $unreadPlan",
        )

        val recentSql =
            VISIBLE_RECENT_INBOX_IDS_SQL.replace(":statusMode", "'all'")
                .replace(":formatMode", "'all'")
                .replace(":limit", "20")
        val recentPlan = explainPlan(conn, recentSql)
        assertTrue(
            recentPlan.count { "index_entry_state_inboxState_sortTs_entryId" in it } >= 2,
            "Expected both recent branches to use sortTs index: $recentPlan",
        )

        val inProgressSql = IN_PROGRESS_READER_ENTRY_IDS_SQL.replace(":limit", "10")
        val inProgressPlan = explainPlan(conn, inProgressSql)
        assertTrue(
            inProgressPlan.any { "index_entry_state_progress_entryId" in it },
            "Expected covering progress index in IN_PROGRESS_READER_ENTRY_IDS_SQL plan: $inProgressPlan",
        )

        val feedStatsPlan = explainPlan(conn, FEED_STATS_SQL)
        assertTrue(
            feedStatsPlan.any { "index_collection_entries_entryId_addedAt_collectionId" in it },
            "Expected primary-feed attribution index in FEED_STATS_SQL plan: $feedStatsPlan",
        )
        assertFalse(
            feedStatsPlan.any { "USE TEMP B-TREE FOR GROUP BY" in it },
            "Expected direct streaming GROUP BY without TEMP B-TREE in FEED_STATS_SQL plan: $feedStatsPlan",
        )
        assertFalse(
            feedStatsPlan.any { "SCAN entries" in it || "SCAN entry_state" in it },
            "Expected zero full scans of entries/entry_state in FEED_STATS_SQL plan: $feedStatsPlan",
        )

        val countUnreadPlan = explainPlan(conn, COUNT_VISIBLE_UNREAD_INBOX_SQL)
        assertFalse(
            countUnreadPlan.any { "SCAN entries" in it || "SCAN entry_state" in it },
            "Expected zero full table scans of entries/entry_state in COUNT_VISIBLE_UNREAD_INBOX_SQL: $countUnreadPlan",
        )

        val batchSummarySql =
            VISIBLE_UNREAD_BATCH_DISMISS_SUMMARY_SQL.replace(":formatMode", "'all'")
                .replace(":cutoff7dIso", "'2026-12-01T00:00:00Z'")
                .replace(":cutoff30dIso", "'2026-11-15T00:00:00Z'")
        val batchSummaryPlan = explainPlan(conn, batchSummarySql)
        assertTrue(
            batchSummaryPlan.any { "index_entry_state_progress_entryId" in it },
            "Expected covering progress index in VISIBLE_UNREAD_BATCH_DISMISS_SUMMARY_SQL: $batchSummaryPlan",
        )
        assertFalse(
            batchSummaryPlan.any { "SCAN entries" in it || "SCAN entry_state" in it },
            "Expected zero full table scans of entries/entry_state in VISIBLE_UNREAD_BATCH_DISMISS_SUMMARY_SQL: $batchSummaryPlan",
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

    private fun readSortTs(conn: SQLiteConnection, entryId: String): String =
        conn.prepare("SELECT `sortTs` FROM `entry_state` WHERE `entryId` = '$entryId'").use { stmt
            ->
            if (stmt.step()) stmt.getText(0) else ""
        }

    private fun readRevision(conn: SQLiteConnection, tableName: String): Long =
        conn
            .prepare("SELECT `revision` FROM `table_revisions` WHERE `tableName` = '$tableName'")
            .use { stmt -> if (stmt.step()) stmt.getLong(0) else -1L }

    private fun readPragmaInt(conn: SQLiteConnection, pragma: String): Int =
        readPragmaIntOrNull(conn, pragma) ?: Int.MIN_VALUE

    private fun readPragmaIntOrNull(conn: SQLiteConnection, pragma: String): Int? =
        conn.prepare(pragma).use { stmt -> if (stmt.step()) stmt.getInt(0) else null }

    private fun seedV27DatabaseOnDisk(dbFile: File) {
        val schemaFile = resolveSchemaV27File()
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
            conn.execSQL("PRAGMA user_version = 27")
            insertV27SampleRows(conn)
        }
    }

    private fun insertV27SampleRows(conn: SQLiteConnection) {
        conn.execSQL(
            "INSERT INTO `entries` (`id`, `kind`, `title`, `creatorsJson`, `url`, `publishedAt`, " +
                "`createdAt`, `updatedAt`, `hlc`, `isLocalDirty`, `hasDiscussions`, `metadataJson`) VALUES " +
                "('f-v27', 'publication', 'V27 Feed', '[]', 'https://v27.example.com/', NULL, " +
                "'$TS_CREATED_FALLBACK', '$TS_CREATED_FALLBACK', '$TEST_HLC', 0, 0, '{}'), " +
                "('e-pub', 'article', 'Published Article', '[]', 'https://example.com/pub', " +
                "'$TS_PUB_NEW', '$TS_CREATED_FALLBACK', '$TS_CREATED_FALLBACK', '$TEST_HLC', 0, 0, '{}'), " +
                "('e-created', 'article', 'Created Fallback', '[]', 'https://example.com/cr', NULL, " +
                "'$TS_CREATED_FALLBACK', '$TS_CREATED_FALLBACK', '$TEST_HLC', 0, 0, '{}'), " +
                "('e-dismissed', 'article', 'Dismissed Item', '[]', 'https://example.com/dis', " +
                "'$TS_DISMISSED', '$TS_DISMISSED', '$TS_DISMISSED', '$TEST_HLC', 0, 0, '{}'), " +
                "('e-prog', 'article', 'In Progress Item', '[]', 'https://example.com/prog', " +
                "'$TS_IN_PROGRESS', '$TS_IN_PROGRESS', '$TS_IN_PROGRESS', '$TEST_HLC', 0, 0, '{}')"
        )
        conn.execSQL(
            "INSERT INTO `entry_state` (`entryId`, `inboxState`, `progress`, `updatedAt`, " +
                "`isCachedOffline`, `hlc`, `isLocalDirty`) VALUES " +
                "('e-pub', 'unread', 0.0, '$TS_PUB_NEW', 0, '$TEST_HLC', 0), " +
                "('e-created', 'unread', 0.0, '$TS_CREATED_FALLBACK', 0, '$TEST_HLC', 0), " +
                "('e-dismissed', 'dismissed', 0.0, '$TS_DISMISSED', 0, '$TEST_HLC', 0), " +
                "('e-prog', 'unread', 0.45, '$TS_IN_PROGRESS', 0, '$TEST_HLC', 0)"
        )
        conn.execSQL(
            "INSERT INTO `feed_sources` (`collectionId`, `feedUrl`, `sourceType`, `pollInterval`, " +
                "`isActive`, `consecutiveFailures`, `autoDownloadEpisodes`, `skipIntroSecs`, " +
                "`skipEndingSecs`, `newEpisodesAction`, `includeFilter`, `excludeFilter`, `hlc`, " +
                "`isLocalDirty`, `includeShorts`, `fetchFullContent`, `showInInbox`) VALUES " +
                "('f-v27', 'https://v27.example.com/rss.xml', 'rss', 30, 1, 0, 0, 0, 0, 'inbox', " +
                "'', '', '$TEST_HLC', 0, 0, 0, 1)"
        )
        conn.execSQL(
            "INSERT INTO `collection_entries` (`collectionId`, `entryId`, `addedAt`, `hlc`, `isLocalDirty`) VALUES " +
                "('f-v27', 'e-pub', '$TS_PUB_NEW', '$TEST_HLC', 0), " +
                "('f-v27', 'e-created', '$TS_CREATED_FALLBACK', '$TEST_HLC', 0), " +
                "('f-v27', 'e-dismissed', '$TS_DISMISSED', '$TEST_HLC', 0), " +
                "('f-v27', 'e-prog', '$TS_IN_PROGRESS', '$TEST_HLC', 0)"
        )
    }

    private fun resolveSchemaV27File(): File {
        val candidates =
            listOf(
                File("schemas/com.grayvines.roche.data.local.RocheDatabase/27.json"),
                File("app/schemas/com.grayvines.roche.data.local.RocheDatabase/27.json"),
                File("android/app/schemas/com.grayvines.roche.data.local.RocheDatabase/27.json"),
            )
        return candidates.firstOrNull(File::isFile)
            ?: error("Could not locate 27.json schema from ${File("").absolutePath}")
    }

    private companion object {
        private const val TEST_HLC = "001796000001000-0000-peer"
        private const val TS_PUB_NEW = "2026-12-10T10:00:00Z"
        private const val TS_CREATED_FALLBACK = "2026-12-09T08:00:00Z"
        private const val TS_DISMISSED = "2026-12-08T08:00:00Z"
        private const val TS_IN_PROGRESS = "2026-12-07T08:00:00Z"
        private const val TS_TRIG_INITIAL = "2026-12-12T00:00:00Z"
        private const val TS_TRIG_CREATED = "2026-12-11T00:00:00Z"
        private const val TS_TRIG_UPDATED = "2026-12-15T00:00:00Z"
    }
}
