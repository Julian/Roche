package com.grayvines.roche.data

import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COMPARISON
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ENTRY
import com.grayvines.roche.core.coreJson
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.local.BoardItemStateEntity
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionGeneratorEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ComparisonEntity
import com.grayvines.roche.data.local.ConfiguredBundledSQLiteDriver
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.MIGRATION_22_23
import com.grayvines.roche.data.local.MIGRATION_23_24
import com.grayvines.roche.data.local.MIGRATION_24_25
import com.grayvines.roche.data.local.MIGRATION_25_26
import com.grayvines.roche.data.local.MIGRATION_26_27
import com.grayvines.roche.data.local.MIGRATION_27_28
import com.grayvines.roche.data.local.MIGRATION_28_29
import com.grayvines.roche.data.local.MIGRATION_29_30
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.sync.MembershipDigestCache
import com.grayvines.roche.data.sync.PullResyncResult
import com.grayvines.roche.data.sync.ReconcileContext
import com.grayvines.roche.data.sync.ReconcileHooks
import com.grayvines.roche.data.sync.computeMembershipsDigest
import com.grayvines.roche.data.sync.reconcileMembershipsIfNeeded
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

private val ALL_TRACKED_TABLES: List<String> =
    listOf(
        "entries",
        "entry_identifiers",
        "collection_specs",
        "collection_entries",
        "collection_generators",
        "consumption_log",
        "comparisons",
        "entry_state",
        "entry_content",
        "feed_sources",
        "boards",
        "board_items",
        "board_item_states",
    )

class RocheDatabaseV23AndReaderTxTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `MIGRATION_22_23 updates indexes, narrows triggers, preserves data, and satisfies query plans`() =
        runTest {
            val dbFile = File(tempDir, "migration_22_23.db")
            seedV22DatabaseOnDisk(dbFile)

            val roomScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val migratedDb =
                Room.databaseBuilder<RocheDatabase>(name = dbFile.absolutePath)
                    .setDriver(ConfiguredBundledSQLiteDriver())
                    .setQueryCoroutineContext(roomScope.coroutineContext)
                    .addMigrations(
                        MIGRATION_22_23,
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
                assertMigratedV22RowsPreserved(migratedDb.dao())
            } finally {
                runBlocking { roomScope.coroutineContext[Job]?.cancelAndJoin() }
                migratedDb.close()
            }

            BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
                assertV23IndicesState(conn)
                assertAllUpdateTriggersNarrowed(conn)
                assertV23QueryPlans(conn)
            }
        }

    @Test
    fun `narrowed update triggers ignore dirty-only updates and bump on non-dirty column updates`() =
        runTest {
            val dbFile = File(tempDir, "narrowed_triggers.db")
            val roomScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val db = openFileDatabase(dbFile, roomScope)
            try {
                val dao = db.dao()
                seedFullTrackedGraph(dao)

                val stampBeforeDirtyFlip = dao.getRepositoryStamp()
                flipAllDirtyFlagsOnly(dao)
                assertEquals(stampBeforeDirtyFlip, dao.getRepositoryStamp())
            } finally {
                runBlocking { roomScope.coroutineContext[Job]?.cancelAndJoin() }
                db.close()
            }

            BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
                assertDirectSqlDirtyUpdatesDoNotBump(conn)
                assertDirectSqlVisibleUpdatesBumpAllTrackedTables(conn)
            }
        }

    @Test
    fun `onOpen heals outdated wide update triggers into narrowed column-scoped triggers`() =
        runTest {
            val dbFile = File(tempDir, "heal_wide_triggers.db")
            val firstScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val firstDb = openFileDatabase(dbFile, firstScope)
            try {
                assertNotNull(firstDb.dao().getRepositoryStamp())
            } finally {
                runBlocking { firstScope.coroutineContext[Job]?.cancelAndJoin() }
                firstDb.close()
            }

            BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
                conn.execSQL("DROP TRIGGER IF EXISTS `tr_rev_entries_au`")
                conn.execSQL(
                    "CREATE TRIGGER `tr_rev_entries_au` AFTER UPDATE ON `entries` BEGIN " +
                        "INSERT INTO `table_revisions` (`tableName`, `revision`) " +
                        "VALUES ('entries', 1) ON CONFLICT(`tableName`) " +
                        "DO UPDATE SET `revision` = `revision` + 1; END"
                )
            }

            val secondScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val reopenedDb = openFileDatabase(dbFile, secondScope)
            try {
                assertNotNull(reopenedDb.dao().getRepositoryStamp())
            } finally {
                runBlocking { secondScope.coroutineContext[Job]?.cancelAndJoin() }
                reopenedDb.close()
            }

            BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
                assertAllUpdateTriggersNarrowed(conn)
            }
        }

    @Test
    fun `MembershipDigestCache invalidates cleanly when isLocalDirty flips without revision bump`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                seedManualListPair(dao, dirty = true)
                val cache = MembershipDigestCache()
                val serverPairs = listOf(TEST_LIST_ID to TEST_ENTRY_A)
                val serverDigest = computeMembershipsDigest(serverPairs)
                var snapshotCalls = 0
                val ctx =
                    buildReconcileContext(managed.database, cache) {
                        snapshotCalls += 1
                        HttpResponse(
                            statusCode = 200,
                            body =
                                """{"sync_seq":10,"digest":"$serverDigest","collections":[{"collection_id":"$TEST_LIST_ID","entry_ids":["$TEST_ENTRY_A"]}]}""",
                        )
                    }

                // 1. Dirty membership causes anti-entropy to skip without poisoning cache.
                val outcomeWhileDirty = reconcileMembershipsIfNeeded(ctx, serverDigest)
                assertEquals(0, outcomeWhileDirty.prunedCount)
                assertEquals(0, snapshotCalls)
                assertEquals(0, cache.missCount)

                // 2. Sync ACK clears ONLY isLocalDirty (1 -> 0) without bumping table_revisions.
                val stampBeforeAck = dao.getRepositoryStamp()
                dao.clearMembershipsDirtyForCollection(
                    TEST_LIST_ID,
                    listOf(TEST_ENTRY_A, TEST_ENTRY_B),
                )
                assertEquals(stampBeforeAck, dao.getRepositoryStamp())

                // 3. Anti-entropy now observes clean state, fetches snapshot, and prunes stale B.
                val outcomeAfterAck = reconcileMembershipsIfNeeded(ctx, serverDigest)
                assertEquals(1, outcomeAfterAck.prunedCount)
                assertEquals(1, snapshotCalls)
                assertNull(dao.getCollectionEntry(TEST_LIST_ID, TEST_ENTRY_B))
                assertNotNull(dao.getCollectionEntry(TEST_LIST_ID, TEST_ENTRY_A))

                // 4. Subsequent sync with matching digest hits the Clean cache entry.
                val hitsBefore = cache.hitCount
                reconcileMembershipsIfNeeded(ctx, serverDigest)
                assertEquals(hitsBefore + 1, cache.hitCount)
                assertEquals(1, snapshotCalls)

                // 5. Re-marking ONLY isLocalDirty (0 -> 1) bypasses cached Clean and protects row.
                val stampBeforeMark = dao.getRepositoryStamp()
                dao.markMembershipsDirtyForCollection(TEST_LIST_ID, listOf(TEST_ENTRY_A))
                assertEquals(stampBeforeMark, dao.getRepositoryStamp())
                val emptyDigest = computeMembershipsDigest(emptyList())
                val outcomeAfterRemark = reconcileMembershipsIfNeeded(ctx, emptyDigest)
                assertEquals(0, outcomeAfterRemark.prunedCount)
                assertEquals(1, snapshotCalls)
                assertNotNull(dao.getCollectionEntry(TEST_LIST_ID, TEST_ENTRY_A))
            }
        }

    @Test
    fun `deleteTombstonesByTypeAndKeys deletes only targeted type and natural keys`() = runTest {
        ManagedTestDatabase().use { managed ->
            val dao = managed.database.dao()
            dao.upsertTombstones(
                listOf(
                    TombstoneEntity(TOMBSTONE_ENTITY_ENTRY, "e-1", TEST_TS, TEST_HLC_1, true),
                    TombstoneEntity(TOMBSTONE_ENTITY_ENTRY, "e-2", TEST_TS, TEST_HLC_1, true),
                    TombstoneEntity(TOMBSTONE_ENTITY_ENTRY, "e-keep", TEST_TS, TEST_HLC_1, true),
                    TombstoneEntity(TOMBSTONE_ENTITY_COMPARISON, "e-1", TEST_TS, TEST_HLC_1, true),
                )
            )

            dao.deleteTombstonesByTypeAndKeys(TOMBSTONE_ENTITY_ENTRY, listOf("e-1", "e-2"))

            assertNull(dao.getTombstone(TOMBSTONE_ENTITY_ENTRY, "e-1"))
            assertNull(dao.getTombstone(TOMBSTONE_ENTITY_ENTRY, "e-2"))
            assertNotNull(dao.getTombstone(TOMBSTONE_ENTITY_ENTRY, "e-keep"))
            assertNotNull(dao.getTombstone(TOMBSTONE_ENTITY_COMPARISON, "e-1"))
        }
    }

    @Test
    fun `inReadTx runs concurrently with active writer, pins snapshot, and sees nested uncommitted writes`() =
        runBlocking {
            val dbFile = File(tempDir, "reader_tx_wal.db")
            val roomScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val db =
                Room.databaseBuilder<RocheDatabase>(name = dbFile.absolutePath)
                    .setDriver(ConfiguredBundledSQLiteDriver())
                    .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
                    .setQueryCoroutineContext(roomScope.coroutineContext)
                    .addCallback(RocheDatabase.schemaCallback())
                    .build()
            try {
                db.dao().upsertEntry(sampleEntry("seed-1", "Seed One"))
                assertConcurrentReaderNotBlockedByWriter(this, db)
                assertDeferredReadSnapshotIsolation(this, db)
                assertNestedReadInsideWriteSeesUncommitted(db)
            } finally {
                roomScope.coroutineContext[Job]?.cancelAndJoin()
                db.close()
            }
        }

    private suspend fun assertConcurrentReaderNotBlockedByWriter(
        scope: CoroutineScope,
        db: RocheDatabase,
    ) {
        val dao = db.dao()
        val writerEntered = CompletableDeferred<Unit>()
        val releaseWriter = CompletableDeferred<Unit>()
        val writerJob =
            scope.async(Dispatchers.IO) {
                db.inWriteTx {
                    dao.upsertEntry(sampleEntry("uncommitted-2", "Uncommitted Two"))
                    writerEntered.complete(Unit)
                    releaseWriter.await()
                }
            }
        try {
            withTimeout(CONCURRENCY_TIMEOUT_MS) {
                writerEntered.await()
                val countSeenByReader = dao.executeInReadTransaction {
                    val first = dao.countAllEntries()
                    val entry = dao.getEntryById("seed-1")
                    assertEquals("Seed One", entry?.title)
                    first
                }
                assertEquals(1, countSeenByReader)
                releaseWriter.complete(Unit)
                writerJob.await()
            }
            assertEquals(2, dao.countAllEntries())
        } finally {
            releaseWriter.complete(Unit)
            writerJob.cancel()
        }
    }

    private suspend fun assertDeferredReadSnapshotIsolation(
        scope: CoroutineScope,
        db: RocheDatabase,
    ) {
        val dao = db.dao()
        val readerStartedSnapshot = CompletableDeferred<Unit>()
        val writerCommitted = CompletableDeferred<Unit>()
        val readerJob =
            scope.async(Dispatchers.IO) {
                dao.executeInReadTransaction {
                    val firstCount = dao.countAllEntries()
                    readerStartedSnapshot.complete(Unit)
                    writerCommitted.await()
                    val secondCount = dao.countAllEntries()
                    firstCount to secondCount
                }
            }
        try {
            withTimeout(CONCURRENCY_TIMEOUT_MS) {
                readerStartedSnapshot.await()
                db.inWriteTx { dao.upsertEntry(sampleEntry("concurrent-3", "Concurrent Three")) }
                writerCommitted.complete(Unit)
                val (firstCount, secondCount) = readerJob.await()
                assertEquals(2, firstCount)
                assertEquals(2, secondCount)
            }
            assertEquals(3, dao.countAllEntries())
        } finally {
            writerCommitted.complete(Unit)
            readerJob.cancel()
        }
    }

    private suspend fun assertNestedReadInsideWriteSeesUncommitted(db: RocheDatabase) {
        val dao = db.dao()
        val nestedTitle = db.inWriteTx {
            dao.upsertEntry(sampleEntry("nested-4", "Nested Uncommitted"))
            dao.executeInReadTransaction { dao.getEntryById("nested-4")?.title }
        }
        assertEquals("Nested Uncommitted", nestedTitle)
    }

    private fun openFileDatabase(dbFile: File, roomScope: CoroutineScope): RocheDatabase =
        Room.databaseBuilder<RocheDatabase>(name = dbFile.absolutePath)
            .setDriver(ConfiguredBundledSQLiteDriver())
            .setQueryCoroutineContext(roomScope.coroutineContext)
            .addCallback(RocheDatabase.schemaCallback())
            .build()

    private suspend fun assertMigratedV22RowsPreserved(dao: RocheDao) {
        assertEquals("V22 Entry", dao.getEntryById("e-v22")?.title)
        assertEquals("<p>V22</p>", dao.getEntryContentById("e-v22")?.contentHtml)
        assertEquals("unread", dao.getEntryStateById("e-v22")?.inboxState)
        assertEquals("https://v22.example.com/rss.xml", dao.getFeedSourceById("f-v22")?.feedUrl)
        assertEquals("list", dao.getCollectionSpecById("c-v22")?.role)
        assertNotNull(dao.getCollectionEntry("c-v22", "e-v22"))
        assertEquals("e-v22", dao.getCollectionGenerator("c-v22")?.currentEntryId)
        assertEquals("consumed", dao.getConsumptionLogById("l-v22")?.status)
        assertNotNull(dao.getComparisonById("cmp-v22"))
        assertNotNull(dao.getTombstone(TOMBSTONE_ENTITY_ENTRY, "t-v22"))
        assertEquals("HN V22", dao.getBoardById("b-v22")?.title)
        assertEquals("Story V22", dao.getBoardItem("b-v22", "ext-v22")?.title)
        assertEquals(TEST_TS, dao.getBoardItemState("b-v22", "ext-v22")?.seenAt)
    }

    private fun assertV23IndicesState(conn: SQLiteConnection) {
        val existingIndices = HashSet<String>()
        conn.prepare("SELECT `name` FROM `sqlite_master` WHERE `type` = 'index'").use { stmt ->
            while (stmt.step()) {
                existingIndices.add(stmt.getText(0))
            }
        }
        val expectedDropped =
            listOf(
                "index_entries_publishedAt_createdAt",
                "index_entries_createdAt",
                "index_entries_isLocalDirty",
                "index_entry_content_contentType",
                "index_entry_state_isCachedOffline",
                "index_collection_entries_addedAt",
                "index_collection_entries_isLocalDirty",
                "index_consumption_log_createdAt",
                "index_consumption_log_isLocalDirty",
                "index_comparisons_createdAt",
                "index_comparisons_isLocalDirty",
                "index_board_items_url",
            )
        for (dropped in expectedDropped) {
            assertFalse(dropped in existingIndices, "Expected dropped index $dropped to be absent")
        }
        val expectedCreated =
            listOf(
                "index_entries_isLocalDirty_updatedAt",
                "index_collection_entries_isLocalDirty_hlc",
                "index_collection_generators_currentEntryId",
                "index_collection_generators_isLocalDirty",
                "index_consumption_log_isLocalDirty_hlc",
                "index_comparisons_isLocalDirty_hlc",
                "index_sync_tombstones_isLocalDirty_entityType",
            )
        for (created in expectedCreated) {
            assertTrue(created in existingIndices, "Expected created index $created to exist")
        }
    }

    private fun assertAllUpdateTriggersNarrowed(conn: SQLiteConnection) {
        val updateTriggers = HashMap<String, String>()
        conn
            .prepare(
                "SELECT `name`, COALESCE(`sql`, '') FROM `sqlite_master` " +
                    "WHERE `type` = 'trigger' AND `name` LIKE 'tr_rev_%_au'"
            )
            .use { stmt ->
                while (stmt.step()) {
                    updateTriggers[stmt.getText(0)] = stmt.getText(1)
                }
            }
        val currentTrackedTables =
            ALL_TRACKED_TABLES +
                listOf("feed_links", "entry_links", "rebroadcast_links", "rebroadcast_cues")
        assertEquals(currentTrackedTables.size, updateTriggers.size)
        for (table in currentTrackedTables) {
            val sql = updateTriggers["tr_rev_${table}_au"]
            assertNotNull(sql, "Missing update trigger for $table")
            assertTrue(
                sql!!.contains("AFTER UPDATE OF "),
                "Trigger for $table should use AFTER UPDATE OF: $sql",
            )
            assertFalse(
                sql.contains("`isLocalDirty`") || sql.contains("`is_local_dirty`"),
                "Trigger for $table must exclude dirty flag: $sql",
            )
            assertFalse(
                sql.contains("`isSnapshotDirty`"),
                "Trigger for $table must exclude isSnapshotDirty: $sql",
            )
        }
    }

    private fun assertV23QueryPlans(conn: SQLiteConnection) {
        assertPlanUsesIndex(
            conn,
            "SELECT 1 FROM sync_tombstones " +
                "WHERE isLocalDirty = 1 AND entityType IN ('collection_entry', 'entry')",
            "index_sync_tombstones_isLocalDirty_entityType",
        )
        assertPlanUsesIndex(
            conn,
            "SELECT 1 FROM sync_tombstones WHERE isLocalDirty = 1",
            "index_sync_tombstones_isLocalDirty_entityType",
        )
        assertPlanUsesIndex(
            conn,
            "SELECT naturalKey FROM sync_tombstones " +
                "WHERE entityType = 'entry' AND isLocalDirty = 1",
            "index_sync_tombstones_isLocalDirty_entityType",
        )
        assertPlanUsesIndex(
            conn,
            "SELECT 1 FROM collection_generators WHERE currentEntryId = 'e-v22'",
            "index_collection_generators_currentEntryId",
        )
        assertPlanUsesIndex(
            conn,
            "SELECT 1 FROM collection_generators WHERE isLocalDirty = 1",
            "index_collection_generators_isLocalDirty",
        )
        assertPlanUsesIndexWithoutTempSort(
            conn,
            "SELECT * FROM entries WHERE isLocalDirty = 1 ORDER BY updatedAt DESC LIMIT 50",
            "index_entries_isLocalDirty_updatedAt",
        )
        assertPlanUsesIndexWithoutTempSort(
            conn,
            "SELECT * FROM collection_entries WHERE isLocalDirty = 1 ORDER BY hlc ASC LIMIT 50",
            "index_collection_entries_isLocalDirty_hlc",
        )
        assertPlanUsesIndexWithoutTempSort(
            conn,
            "SELECT * FROM consumption_log WHERE isLocalDirty = 1 ORDER BY hlc ASC LIMIT 50",
            "index_consumption_log_isLocalDirty_hlc",
        )
        assertPlanUsesIndexWithoutTempSort(
            conn,
            "SELECT * FROM comparisons WHERE isLocalDirty = 1 ORDER BY hlc ASC LIMIT 50",
            "index_comparisons_isLocalDirty_hlc",
        )
    }

    private fun assertPlanUsesIndex(
        conn: SQLiteConnection,
        sql: String,
        expectedIndex: String,
    ) {
        val plan = explainPlan(conn, sql)
        assertTrue(
            plan.any { expectedIndex in it },
            "Expected $expectedIndex in query plan for [$sql], got: $plan",
        )
    }

    private fun assertPlanUsesIndexWithoutTempSort(
        conn: SQLiteConnection,
        sql: String,
        expectedIndex: String,
    ) {
        val plan = explainPlan(conn, sql)
        assertTrue(
            plan.any { expectedIndex in it },
            "Expected $expectedIndex in query plan for [$sql], got: $plan",
        )
        assertFalse(
            plan.any { "USE TEMP B-TREE" in it },
            "Unexpected temp B-tree sort for [$sql], got: $plan",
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

    private suspend fun seedFullTrackedGraph(dao: RocheDao) {
        dao.upsertEntries(
            listOf(
                sampleEntry(TEST_ENTRY_A, "Entry A", dirty = true),
                sampleEntry(TEST_ENTRY_B, "Entry B", dirty = true),
                sampleEntry(TEST_LIST_ID, "My List", kind = "collection", dirty = true),
                sampleEntry(TEST_FEED_ID, "My Feed", kind = "publication", dirty = true),
            )
        )
        dao.upsertEntryContent(
            EntryContentEntity(
                entryId = TEST_ENTRY_A,
                contentType = "article",
                contentHtml = "<p>Initial</p>",
            )
        )
        dao.upsertEntryState(
            EntryStateEntity(
                entryId = TEST_ENTRY_A,
                inboxState = "unread",
                updatedAt = TEST_TS,
                hlc = TEST_HLC_1,
                isLocalDirty = true,
            )
        )
        dao.upsertEntryIdentifier(
            EntryIdentifierEntity("url", "https://example.com/a", TEST_ENTRY_A)
        )
        dao.upsertCollectionSpec(CollectionSpecEntity(TEST_LIST_ID, "my-list", "list"))
        dao.upsertCollectionSpec(CollectionSpecEntity(TEST_FEED_ID, null, "feed"))
        dao.upsertFeedSource(
            FeedSourceEntity(
                collectionId = TEST_FEED_ID,
                feedUrl = "https://example.com/rss.xml",
                hlc = TEST_HLC_1,
                isLocalDirty = true,
            )
        )
        dao.upsertCollectionEntry(
            CollectionEntryEntity(
                collectionId = TEST_LIST_ID,
                entryId = TEST_ENTRY_A,
                addedAt = TEST_TS,
                hlc = TEST_HLC_1,
                isLocalDirty = true,
            )
        )
        dao.upsertCollectionGenerator(
            CollectionGeneratorEntity(
                collectionId = TEST_LIST_ID,
                enabled = true,
                currentEntryId = TEST_ENTRY_A,
                drawnAt = TEST_TS,
                updatedAt = TEST_TS,
                hlc = TEST_HLC_1,
                isLocalDirty = true,
            )
        )
        dao.upsertConsumptionLog(
            ConsumptionLogEntity(
                id = "log-1",
                entryId = TEST_ENTRY_A,
                ts = TEST_TS,
                status = "consumed",
                createdAt = TEST_TS,
                hlc = TEST_HLC_1,
                isLocalDirty = true,
            )
        )
        dao.insertComparisonIgnore(
            ComparisonEntity(
                id = "cmp-1",
                ts = TEST_TS,
                scopeCollectionId = null,
                orderingJson = """[["$TEST_ENTRY_A"],["$TEST_ENTRY_B"]]""",
                createdAt = TEST_TS,
                hlc = TEST_HLC_1,
                isLocalDirty = true,
            )
        )
        dao.upsertBoard(
            BoardEntity(
                id = TEST_BOARD_ID,
                adapterType = "hacker_news",
                sourceKey = "top",
                sourceUrl = "https://news.ycombinator.com/",
                title = "HN Top",
                snapshotHlc = TEST_HLC_1,
                createdAt = TEST_TS,
                updatedAt = TEST_TS,
                hlc = TEST_HLC_1,
                isLocalDirty = true,
                isSnapshotDirty = true,
            )
        )
        dao.insertBoardItems(
            listOf(
                BoardItemEntity(
                    boardId = TEST_BOARD_ID,
                    externalId = "ext-1",
                    rank = 1,
                    title = "Story 1",
                    url = "https://example.com/story-1",
                    fetchedAt = TEST_TS,
                )
            )
        )
        dao.upsertBoardItemState(
            BoardItemStateEntity(
                boardId = TEST_BOARD_ID,
                externalId = "ext-1",
                seenAt = TEST_TS,
                lastSeenInSnapshotAt = TEST_TS,
                updatedAt = TEST_TS,
                hlc = TEST_HLC_1,
                isLocalDirty = true,
            )
        )
    }

    private suspend fun flipAllDirtyFlagsOnly(dao: RocheDao) {
        dao.clearEntriesDirtyByIds(listOf(TEST_ENTRY_A))
        dao.markEntriesDirty(listOf(TEST_ENTRY_A))
        dao.clearEntryStatesDirtyByIds(listOf(TEST_ENTRY_A))
        dao.markEntryStatesDirtyForEntries(listOf(TEST_ENTRY_A))
        dao.clearFeedSourcesDirtyByIds(listOf(TEST_FEED_ID))
        dao.markFeedSourcesDirtyForEntries(listOf(TEST_FEED_ID))
        dao.clearMembershipsDirtyForCollection(TEST_LIST_ID, listOf(TEST_ENTRY_A))
        dao.markMembershipsDirtyForCollection(TEST_LIST_ID, listOf(TEST_ENTRY_A))
        dao.clearGeneratorsDirtyByIds(listOf(TEST_LIST_ID))
        dao.markGeneratorsDirty(listOf(TEST_LIST_ID))
        dao.clearLogsDirtyByIds(listOf("log-1"))
        dao.markConsumptionLogsDirty(listOf("log-1"))
        dao.clearComparisonsDirtyByIds(listOf("cmp-1"))
        dao.markComparisonsDirty(listOf("cmp-1"))
        dao.clearBoardsDirtyByIds(listOf(TEST_BOARD_ID))
        dao.markBoardsDirty(listOf(TEST_BOARD_ID))
        dao.clearBoardSnapshotsDirtyByIds(listOf(TEST_BOARD_ID))
        dao.markBoardSnapshotsDirty(listOf(TEST_BOARD_ID))
        dao.clearBoardItemStatesDirtyForBoard(TEST_BOARD_ID, listOf("ext-1"))
        dao.markBoardItemStatesDirtyForBoard(TEST_BOARD_ID, listOf("ext-1"))
    }

    private fun assertDirectSqlDirtyUpdatesDoNotBump(conn: SQLiteConnection) {
        val before = readAllRevisions(conn)
        val dirtyOnlyUpdates =
            listOf(
                "UPDATE `entries` SET `isLocalDirty` = 0 WHERE `id` = '$TEST_ENTRY_A'",
                "UPDATE `entry_state` SET `isLocalDirty` = 0 WHERE `entryId` = '$TEST_ENTRY_A'",
                "UPDATE `feed_sources` SET `isLocalDirty` = 0 WHERE `collectionId` = '$TEST_FEED_ID'",
                "UPDATE `collection_entries` SET `isLocalDirty` = 0 WHERE `collectionId` = '$TEST_LIST_ID'",
                "UPDATE `collection_generators` SET `isLocalDirty` = 0 WHERE `collectionId` = '$TEST_LIST_ID'",
                "UPDATE `consumption_log` SET `isLocalDirty` = 0 WHERE `id` = 'log-1'",
                "UPDATE `comparisons` SET `isLocalDirty` = 0 WHERE `id` = 'cmp-1'",
                "UPDATE `boards` SET `isLocalDirty` = 0 WHERE `id` = '$TEST_BOARD_ID'",
                "UPDATE `boards` SET `isSnapshotDirty` = 0 WHERE `id` = '$TEST_BOARD_ID'",
                "UPDATE `board_item_states` SET `isLocalDirty` = 0 WHERE `boardId` = '$TEST_BOARD_ID'",
            )
        for (sql in dirtyOnlyUpdates) {
            conn.execSQL(sql)
        }
        assertEquals(before, readAllRevisions(conn))
    }

    private fun assertDirectSqlVisibleUpdatesBumpAllTrackedTables(conn: SQLiteConnection) {
        val visibleUpdates: List<Pair<String, String>> =
            listOf(
                "entries" to
                    "UPDATE `entries` SET `title` = 'Entry A2' WHERE `id` = '$TEST_ENTRY_A'",
                "entry_identifiers" to
                    "UPDATE `entry_identifiers` SET `entryId` = '$TEST_ENTRY_B' " +
                        "WHERE `scheme` = 'url' AND `value` = 'https://example.com/a'",
                "collection_specs" to
                    "UPDATE `collection_specs` SET `color` = '#112233' " +
                        "WHERE `collectionId` = '$TEST_LIST_ID'",
                "collection_entries" to
                    "UPDATE `collection_entries` SET `addedAt` = '$TEST_TS_2' " +
                        "WHERE `collectionId` = '$TEST_LIST_ID' AND `entryId` = '$TEST_ENTRY_A'",
                "collection_generators" to
                    "UPDATE `collection_generators` SET `enabled` = 0 " +
                        "WHERE `collectionId` = '$TEST_LIST_ID'",
                "consumption_log" to
                    "UPDATE `consumption_log` SET `notes` = 'Updated' WHERE `id` = 'log-1'",
                "comparisons" to
                    """UPDATE `comparisons` SET `orderingJson` = '[["$TEST_ENTRY_B"],["$TEST_ENTRY_A"]]' """ +
                        "WHERE `id` = 'cmp-1'",
                "entry_state" to
                    "UPDATE `entry_state` SET `inboxState` = 'dismissed' " +
                        "WHERE `entryId` = '$TEST_ENTRY_A'",
                "entry_content" to
                    "UPDATE `entry_content` SET `contentHtml` = '<p>Updated</p>' " +
                        "WHERE `entryId` = '$TEST_ENTRY_A'",
                "feed_sources" to
                    "UPDATE `feed_sources` SET `lastPolledAt` = '$TEST_TS_2' " +
                        "WHERE `collectionId` = '$TEST_FEED_ID'",
                "boards" to
                    "UPDATE `boards` SET `snapshotHlc` = '$TEST_HLC_2' WHERE `id` = '$TEST_BOARD_ID'",
                "board_items" to
                    "UPDATE `board_items` SET `rank` = 2 " +
                        "WHERE `boardId` = '$TEST_BOARD_ID' AND `externalId` = 'ext-1'",
                "board_item_states" to
                    "UPDATE `board_item_states` SET `seenAt` = '$TEST_TS_2' " +
                        "WHERE `boardId` = '$TEST_BOARD_ID' AND `externalId` = 'ext-1'",
            )
        for ((table, sql) in visibleUpdates) {
            val beforeRev = readAllRevisions(conn).getValue(table)
            conn.execSQL(sql)
            val afterRev = readAllRevisions(conn).getValue(table)
            assertEquals(
                beforeRev + 1L,
                afterRev,
                "Expected visible UPDATE on $table to increment revision",
            )
        }
    }

    private fun readAllRevisions(conn: SQLiteConnection): Map<String, Long> {
        val out = HashMap<String, Long>()
        conn.prepare("SELECT `tableName`, `revision` FROM `table_revisions`").use { stmt ->
            while (stmt.step()) {
                out[stmt.getText(0)] = stmt.getLong(1)
            }
        }
        return out
    }

    private suspend fun seedManualListPair(dao: RocheDao, dirty: Boolean) {
        dao.upsertEntries(
            listOf(
                sampleEntry(TEST_LIST_ID, "Manual List", kind = "collection", dirty = false),
                sampleEntry(TEST_ENTRY_A, "Book A", kind = "book", dirty = false),
                sampleEntry(TEST_ENTRY_B, "Book B", kind = "book", dirty = false),
            )
        )
        dao.upsertCollectionSpec(CollectionSpecEntity(TEST_LIST_ID, "manual-list", "list"))
        dao.upsertCollectionEntries(
            listOf(
                CollectionEntryEntity(
                    collectionId = TEST_LIST_ID,
                    entryId = TEST_ENTRY_A,
                    addedAt = TEST_TS,
                    hlc = TEST_HLC_1,
                    isLocalDirty = dirty,
                ),
                CollectionEntryEntity(
                    collectionId = TEST_LIST_ID,
                    entryId = TEST_ENTRY_B,
                    addedAt = TEST_TS,
                    hlc = TEST_HLC_1,
                    isLocalDirty = dirty,
                ),
            )
        )
    }

    private fun buildReconcileContext(
        db: RocheDatabase,
        cache: MembershipDigestCache,
        onSnapshotFetch: () -> HttpResponse,
    ): ReconcileContext =
        ReconcileContext(
            dao = db.dao(),
            writeLock = db.writeLock,
            serverApi = tailnetServerApi { onSnapshotFetch() },
            settings =
                Settings(
                    serverUrl = "https://roche.tail1234.ts.net",
                    bearerToken = "tok",
                    peerId = "peer-test",
                    lastPeerSyncCursor = "10",
                ),
            hooks =
                ReconcileHooks(
                    onDeltaCatchup = { PullResyncResult(caughtUp = true, syncSeq = 10L) },
                    onFullPullResync = { PullResyncResult(caughtUp = true, syncSeq = 10L) },
                ),
            digestCache = cache,
        )

    private fun sampleEntry(
        id: String,
        title: String,
        kind: String = "article",
        dirty: Boolean = false,
    ): EntryEntity =
        EntryEntity(
            id = id,
            kind = kind,
            title = title,
            url = if (kind == "article") "https://example.com/$id" else null,
            createdAt = TEST_TS,
            updatedAt = TEST_TS,
            hlc = TEST_HLC_1,
            isLocalDirty = dirty,
        )

    private fun seedV22DatabaseOnDisk(dbFile: File) {
        val schemaFile = resolveSchemaV22File()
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
            installLegacyV22WideTriggers(conn)
            conn.execSQL("PRAGMA user_version = 22")
            insertV22SampleRows(conn)
        }
    }

    private fun installLegacyV22WideTriggers(conn: SQLiteConnection) {
        for (table in ALL_TRACKED_TABLES) {
            conn.execSQL(
                "INSERT OR IGNORE INTO `table_revisions` (`tableName`, `revision`) " +
                    "VALUES ('$table', 0)"
            )
            val bumpSql =
                "INSERT INTO `table_revisions` (`tableName`, `revision`) VALUES ('$table', 1) " +
                    "ON CONFLICT(`tableName`) DO UPDATE SET `revision` = `revision` + 1"
            conn.execSQL(
                "CREATE TRIGGER IF NOT EXISTS `tr_rev_${table}_ai` " +
                    "AFTER INSERT ON `$table` BEGIN $bumpSql; END"
            )
            conn.execSQL(
                "CREATE TRIGGER IF NOT EXISTS `tr_rev_${table}_au` " +
                    "AFTER UPDATE ON `$table` BEGIN $bumpSql; END"
            )
            conn.execSQL(
                "CREATE TRIGGER IF NOT EXISTS `tr_rev_${table}_ad` " +
                    "AFTER DELETE ON `$table` BEGIN $bumpSql; END"
            )
        }
    }

    private fun insertV22SampleRows(conn: SQLiteConnection) {
        conn.execSQL(
            "INSERT INTO `entries` (`id`, `kind`, `title`, `creatorsJson`, `url`, `metadataJson`, " +
                "`createdAt`, `updatedAt`, `hlc`, `isLocalDirty`) VALUES " +
                "('e-v22', 'article', 'V22 Entry', '[]', 'https://example.com/v22', '{}', '$TEST_TS', '$TEST_TS', '$TEST_HLC_1', 1), " +
                "('c-v22', 'collection', 'V22 List', '[]', NULL, '{}', '$TEST_TS', '$TEST_TS', '$TEST_HLC_1', 0), " +
                "('f-v22', 'publication', 'V22 Feed', '[]', 'https://v22.example.com/', '{}', '$TEST_TS', '$TEST_TS', '$TEST_HLC_1', 0)"
        )
        conn.execSQL(
            "INSERT INTO `entry_content` (`entryId`, `contentType`, `contentHtml`) " +
                "VALUES ('e-v22', 'article', '<p>V22</p>')"
        )
        conn.execSQL(
            "INSERT INTO `entry_state` (`entryId`, `inboxState`, `progress`, `updatedAt`, " +
                "`isCachedOffline`, `hlc`, `isLocalDirty`) " +
                "VALUES ('e-v22', 'unread', 0.0, '$TEST_TS', 0, '$TEST_HLC_1', 1)"
        )
        conn.execSQL(
            "INSERT INTO `feed_sources` (`collectionId`, `feedUrl`, `sourceType`, `pollInterval`, " +
                "`isActive`, `consecutiveFailures`, `autoDownloadEpisodes`, `skipIntroSecs`, " +
                "`skipEndingSecs`, `newEpisodesAction`, `includeFilter`, `excludeFilter`, `hlc`, " +
                "`isLocalDirty`, `includeShorts`, `fetchFullContent`, `showInInbox`) VALUES " +
                "('f-v22', 'https://v22.example.com/rss.xml', 'rss', 30, 1, 0, 0, 0, 0, 'inbox', '', '', '$TEST_HLC_1', 0, 0, 0, 1)"
        )
        conn.execSQL(
            "INSERT INTO `collection_specs` (`collectionId`, `slug`, `role`) " +
                "VALUES ('c-v22', 'v22-list', 'list')"
        )
        conn.execSQL(
            "INSERT INTO `collection_entries` (`collectionId`, `entryId`, `addedAt`, `hlc`, `isLocalDirty`) " +
                "VALUES ('c-v22', 'e-v22', '$TEST_TS', '$TEST_HLC_1', 1)"
        )
        conn.execSQL(
            "INSERT INTO `collection_generators` (`collectionId`, `enabled`, `currentEntryId`, " +
                "`drawnAt`, `updatedAt`, `hlc`, `isLocalDirty`) " +
                "VALUES ('c-v22', 1, 'e-v22', '$TEST_TS', '$TEST_TS', '$TEST_HLC_1', 1)"
        )
        conn.execSQL(
            "INSERT INTO `consumption_log` (`id`, `entryId`, `ts`, `status`, `createdAt`, `hlc`, `isLocalDirty`) " +
                "VALUES ('l-v22', 'e-v22', '$TEST_TS', 'consumed', '$TEST_TS', '$TEST_HLC_1', 1)"
        )
        conn.execSQL(
            "INSERT INTO `comparisons` (`id`, `ts`, `scopeCollectionId`, `orderingJson`, `createdAt`, `hlc`, `isLocalDirty`) " +
                "VALUES ('cmp-v22', '$TEST_TS', NULL, '[[\"e-v22\"]]', '$TEST_TS', '$TEST_HLC_1', 1)"
        )
        conn.execSQL(
            "INSERT INTO `sync_tombstones` (`entityType`, `naturalKey`, `deletedAt`, `hlc`, `isLocalDirty`) " +
                "VALUES ('$TOMBSTONE_ENTITY_ENTRY', 't-v22', '$TEST_TS', '$TEST_HLC_1', 1)"
        )
        conn.execSQL(
            "INSERT INTO `boards` (`id`, `adapterType`, `sourceKey`, `sourceUrl`, `sourceConfigJson`, " +
                "`title`, `orderMode`, `pollInterval`, `isActive`, `consecutiveFailures`, `snapshotHlc`, " +
                "`createdAt`, `updatedAt`, `hlc`, `isLocalDirty`, `isSnapshotDirty`) VALUES " +
                "('b-v22', 'hacker_news', 'top', 'https://news.ycombinator.com/', '{}', 'HN V22', " +
                "'ranked', 30, 1, 0, '$TEST_HLC_1', '$TEST_TS', '$TEST_TS', '$TEST_HLC_1', 1, 1)"
        )
        conn.execSQL(
            "INSERT INTO `board_items` (`boardId`, `externalId`, `rank`, `title`, `url`, `metadataJson`, `fetchedAt`) " +
                "VALUES ('b-v22', 'ext-v22', 1, 'Story V22', 'https://example.com/story', '{}', '$TEST_TS')"
        )
        conn.execSQL(
            "INSERT INTO `board_item_states` (`boardId`, `externalId`, `seenAt`, `lastSeenInSnapshotAt`, " +
                "`updatedAt`, `hlc`, `isLocalDirty`) " +
                "VALUES ('b-v22', 'ext-v22', '$TEST_TS', '$TEST_TS', '$TEST_TS', '$TEST_HLC_1', 1)"
        )
    }

    private fun resolveSchemaV22File(): File {
        val candidates =
            listOf(
                File("schemas/com.grayvines.roche.data.local.RocheDatabase/22.json"),
                File("app/schemas/com.grayvines.roche.data.local.RocheDatabase/22.json"),
                File("android/app/schemas/com.grayvines.roche.data.local.RocheDatabase/22.json"),
            )
        return candidates.firstOrNull(File::isFile)
            ?: error("Could not locate 22.json schema from ${File("").absolutePath}")
    }

    private companion object {
        private const val TEST_TS = "2026-12-01T00:00:00Z"
        private const val TEST_TS_2 = "2026-12-02T00:00:00Z"
        private const val TEST_HLC_1 = "001796000001000-0000-peer"
        private const val TEST_HLC_2 = "001796000002000-0000-peer"
        private const val TEST_LIST_ID = "list-v23"
        private const val TEST_FEED_ID = "feed-v23"
        private const val TEST_ENTRY_A = "entry-a"
        private const val TEST_ENTRY_B = "entry-b"
        private const val TEST_BOARD_ID = "board-v23"
        private const val CONCURRENCY_TIMEOUT_MS = 5_000L
    }
}
