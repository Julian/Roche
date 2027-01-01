package com.grayvines.roche.data

import androidx.room3.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.grayvines.roche.core.FLAG_LOCAL_HLC
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_GENERATOR
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_SLUG
import com.grayvines.roche.core.WANT_TO_READ_TITLE
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.compareHlc
import com.grayvines.roche.core.coreJson
import com.grayvines.roche.core.deterministicComparisonId
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.core.systemCollectionUuid
import com.grayvines.roche.core.toSafeEpochMilli
import com.grayvines.roche.data.local.ConfiguredBundledSQLiteDriver
import com.grayvines.roche.data.local.MIGRATION_28_29
import com.grayvines.roche.data.local.MIGRATION_29_30
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.migrateUnifyWantQueueV29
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
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class RocheDatabaseV29MigrationEdgeCasesTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `MIGRATION_28_29 cleans orphaned FKs, preserves want_read slug identifier, and passes foreign_key_check`() =
        runTest {
            val dbFile = File(tempDir, "migration_28_29_fk_edges.db")
            seedV28DatabaseOnDisk(dbFile) { conn ->
                conn.execSQL(
                    "INSERT INTO `entries` (`id`, `kind`, `title`, `creatorsJson`, `mergedIntoId`, " +
                        "`createdAt`, `updatedAt`, `hlc`, `isLocalDirty`, `hasDiscussions`, `metadataJson`) VALUES " +
                        "('$WANT_TO_READ_COLLECTION_ID', 'collection', 'Want to Read', '[]', NULL, '$TS_OLD', '$TS_OLD', '$HLC_OLD', 0, 0, '{}'), " +
                        "('$WANT_MOVIES_ID', 'collection', 'Want: Movies', '[]', NULL, '$TS_OLD', '$TS_OLD', '$HLC_OLD', 0, 0, '{}'), " +
                        "('$OTHER_LIST_ID', 'collection', 'Other List', '[]', NULL, '$TS_OLD', '$TS_OLD', '$HLC_OLD', 0, 0, '{}'), " +
                        "('dup-into-legacy', 'collection', 'Dup Want', '[]', '$WANT_MOVIES_ID', '$TS_OLD', '$TS_OLD', '$HLC_OLD', 0, 0, '{}'), " +
                        "('mov-1', 'movie', 'Stalker', '[]', NULL, '$TS_OLD', '$TS_OLD', '$HLC_OLD', 0, 0, '{}')"
                )
                conn.execSQL(
                    "INSERT INTO `collection_specs` (`collectionId`, `slug`, `role`) VALUES " +
                        "('$WANT_TO_READ_COLLECTION_ID', 'want:read', 'want'), " +
                        "('$WANT_MOVIES_ID', 'want:movies', 'want'), " +
                        "('$OTHER_LIST_ID', 'custom:other', 'list')"
                )
                // Legacy row owns ('slug', 'want:read') before migration!
                conn.execSQL(
                    "INSERT INTO `entry_identifiers` (`scheme`, `value`, `entryId`) VALUES " +
                        "('slug', 'want:read', '$WANT_MOVIES_ID')"
                )
                // Legacy want as entryId in another list + canonical self-membership.
                conn.execSQL(
                    "INSERT INTO `collection_entries` (`collectionId`, `entryId`, `addedAt`, `hlc`, `isLocalDirty`) VALUES " +
                        "('$OTHER_LIST_ID', '$WANT_MOVIES_ID', '$TS_OLD', '$HLC_OLD', 0), " +
                        "('$WANT_TO_READ_COLLECTION_ID', '$WANT_TO_READ_COLLECTION_ID', '$TS_OLD', '$HLC_OLD', 0), " +
                        "('$WANT_MOVIES_ID', 'mov-1', '$TS_NEW', '$HLC_NEW', 0)"
                )
                // Another collection's generator currently points at the legacy want entryId.
                conn.execSQL(
                    "INSERT INTO `collection_generators` (`collectionId`, `enabled`, `currentEntryId`, `drawnAt`, `updatedAt`, `hlc`, `isLocalDirty`) VALUES " +
                        "('$OTHER_LIST_ID', 1, '$WANT_MOVIES_ID', '$TS_OLD', '$TS_OLD', '$HLC_OLD', 0)"
                )
            }

            val roomScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val db = openMigratedDb(dbFile, roomScope)
            try {
                val dao = db.dao()
                assertNull(dao.getEntryById(WANT_MOVIES_ID))
                assertEquals(0, dao.hasCollectionMembership(OTHER_LIST_ID, WANT_MOVIES_ID))
                assertEquals(
                    0,
                    dao.hasCollectionMembership(
                        WANT_TO_READ_COLLECTION_ID,
                        WANT_TO_READ_COLLECTION_ID,
                    ),
                )
                assertEquals(1, dao.hasCollectionMembership(WANT_TO_READ_COLLECTION_ID, "mov-1"))
                assertEquals(
                    WANT_TO_READ_COLLECTION_ID,
                    dao.getEntryById("dup-into-legacy")?.mergedIntoId,
                )
                val otherGen = dao.getCollectionGenerator(OTHER_LIST_ID)
                assertNotNull(otherGen)
                assertNull(otherGen!!.currentEntryId)
                assertNull(otherGen.drawnAt)

                val canonicalIdents = dao.getIdentifiersForEntry(WANT_TO_READ_COLLECTION_ID)
                assertTrue(
                    canonicalIdents.any { it.scheme == "slug" && it.value == WANT_TO_READ_SLUG }
                )
            } finally {
                runBlocking { roomScope.coroutineContext[Job]?.cancelAndJoin() }
                db.close()
            }

            assertIntegrityAndForeignKeys(dbFile)
        }

    @Test
    fun `MIGRATION_28_29 merges colliding comparisons, rekeys canonical comparisons, and preserves malformed rows`() =
        runTest {
            val dbFile = File(tempDir, "migration_28_29_comparisons.db")
            val ordering = """[["mov-2"],["mov-1"]]"""
            val expectedCompId =
                deterministicComparisonId(
                    WANT_TO_READ_COLLECTION_ID,
                    parseIsoInstant(TS_COMP)!!.toSafeEpochMilli(),
                    listOf(listOf("mov-2"), listOf("mov-1")),
                )
            val canonicalNonCanonicalOrdering = """[["mov-1"],["mov-2"]]"""
            val expectedExistingCanonicalCompId =
                deterministicComparisonId(
                    WANT_TO_READ_COLLECTION_ID,
                    parseIsoInstant(TS_COMP_2)!!.toSafeEpochMilli(),
                    listOf(listOf("mov-1"), listOf("mov-2")),
                )

            seedV28DatabaseOnDisk(dbFile) { conn ->
                conn.execSQL(
                    "INSERT INTO `entries` (`id`, `kind`, `title`, `creatorsJson`, `createdAt`, " +
                        "`updatedAt`, `hlc`, `isLocalDirty`, `hasDiscussions`, `metadataJson`) VALUES " +
                        "('$WANT_TO_READ_COLLECTION_ID', 'collection', 'Want to Read', '[]', '$TS_OLD', '$TS_OLD', '$HLC_OLD', 0, 0, '{}'), " +
                        "('$WANT_MOVIES_ID', 'collection', 'Want: Movies', '[]', '$TS_OLD', '$TS_OLD', '$HLC_OLD', 0, 0, '{}'), " +
                        "('mov-1', 'movie', 'Stalker', '[]', '$TS_OLD', '$TS_OLD', '$HLC_OLD', 0, 0, '{}'), " +
                        "('mov-2', 'movie', 'Solaris', '[]', '$TS_OLD', '$TS_OLD', '$HLC_OLD', 0, 0, '{}')"
                )
                conn.execSQL(
                    "INSERT INTO `collection_specs` (`collectionId`, `slug`, `role`) VALUES " +
                        "('$WANT_TO_READ_COLLECTION_ID', 'want:read', 'want'), " +
                        "('$WANT_MOVIES_ID', 'want:movies', 'want')"
                )
                conn.execSQL(
                    "INSERT INTO `comparisons` (`id`, `ts`, `scopeCollectionId`, `orderingJson`, `createdAt`, `hlc`, `isLocalDirty`) VALUES " +
                        "('$expectedCompId', '$TS_COMP', '$WANT_TO_READ_COLLECTION_ID', '$ordering', '$TS_COMP', '$HLC_OLD', 0), " +
                        "('legacy-colliding-comp', '$TS_COMP', '$WANT_MOVIES_ID', '$ordering', '$TS_COMP', '$HLC_NEW', 1), " +
                        "('old-non-canonical-queue-id', '$TS_COMP_2', '$WANT_TO_READ_COLLECTION_ID', '$canonicalNonCanonicalOrdering', '$TS_COMP_2', '$HLC_OLD', 0), " +
                        "('malformed-legacy-comp', '$TS_COMP', '$WANT_MOVIES_ID', '{not-json', '$TS_COMP', '$HLC_OLD', 0)"
                )
            }

            val roomScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val db = openMigratedDb(dbFile, roomScope)
            try {
                val dao = db.dao()
                val merged = dao.getComparisonById(expectedCompId)
                assertNotNull(merged)
                assertEquals(WANT_TO_READ_COLLECTION_ID, merged!!.scopeCollectionId)
                assertEquals(HLC_NEW, merged.hlc)
                assertTrue(merged.isLocalDirty)
                assertNull(dao.getComparisonById("legacy-colliding-comp"))

                assertNull(dao.getComparisonById("old-non-canonical-queue-id"))
                val rekeyed = dao.getComparisonById(expectedExistingCanonicalCompId)
                assertNotNull(rekeyed)
                assertEquals(WANT_TO_READ_COLLECTION_ID, rekeyed!!.scopeCollectionId)

                val malformed = dao.getComparisonById("malformed-legacy-comp")
                assertNotNull(malformed)
                assertEquals(WANT_TO_READ_COLLECTION_ID, malformed!!.scopeCollectionId)
                assertEquals("{not-json", malformed.orderingJson)
            } finally {
                runBlocking { roomScope.coroutineContext[Job]?.cancelAndJoin() }
                db.close()
            }

            assertIntegrityAndForeignKeys(dbFile)
        }

    @Test
    fun `MIGRATION_28_29 bumps HLC on dominating canonical tombstone and removes generator tombstones`() =
        runTest {
            val dbFile = File(tempDir, "migration_28_29_tombstones.db")
            seedV28DatabaseOnDisk(dbFile) { conn ->
                conn.execSQL(
                    "INSERT INTO `entries` (`id`, `kind`, `title`, `creatorsJson`, `createdAt`, " +
                        "`updatedAt`, `hlc`, `isLocalDirty`, `hasDiscussions`, `metadataJson`) VALUES " +
                        "('$WANT_TO_READ_COLLECTION_ID', 'collection', 'Want to Read', '[]', '$TS_OLD', '$TS_OLD', '$HLC_OLD', 0, 0, '{}'), " +
                        "('$WANT_MOVIES_ID', 'collection', 'Want: Movies', '[]', '$TS_OLD', '$TS_OLD', '$HLC_OLD', 0, 0, '{}'), " +
                        "('mov-1', 'movie', 'Stalker', '[]', '$TS_OLD', '$TS_OLD', '$HLC_OLD', 0, 0, '{}')"
                )
                conn.execSQL(
                    "INSERT INTO `collection_specs` (`collectionId`, `slug`, `role`) VALUES " +
                        "('$WANT_TO_READ_COLLECTION_ID', 'want:read', 'want'), " +
                        "('$WANT_MOVIES_ID', 'want:movies', 'want')"
                )
                conn.execSQL(
                    "INSERT INTO `collection_entries` (`collectionId`, `entryId`, `addedAt`, `hlc`, `isLocalDirty`) VALUES " +
                        "('$WANT_MOVIES_ID', 'mov-1', '$TS_OLD', '$HLC_OLD', 0)"
                )
                insertTombstone(
                    conn,
                    TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                    collectionEntryNaturalKey(WANT_TO_READ_COLLECTION_ID, "mov-1"),
                    HLC_DOMINATING,
                )
                insertTombstone(
                    conn,
                    TOMBSTONE_ENTITY_COLLECTION_GENERATOR,
                    WANT_MOVIES_ID,
                    HLC_NEW,
                )
                insertTombstone(
                    conn,
                    TOMBSTONE_ENTITY_COLLECTION_GENERATOR,
                    "unrelated-list-id",
                    HLC_NEW,
                )
            }

            val roomScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val db = openMigratedDb(dbFile, roomScope)
            try {
                val dao = db.dao()
                val membership = dao.getCollectionEntry(WANT_TO_READ_COLLECTION_ID, "mov-1")
                assertNotNull(membership)
                assertTrue(compareHlc(membership!!.hlc, HLC_DOMINATING) > 0)
                assertTrue(membership.isLocalDirty)

                val flagHlc = dao.getLocalSyncFlag(FLAG_LOCAL_HLC)
                assertNotNull(flagHlc)
                assertTrue(compareHlc(flagHlc, HLC_DOMINATING) > 0)

                assertTrue(
                    dao.getTombstoneNaturalKeysByType(TOMBSTONE_ENTITY_COLLECTION_ENTRY).isEmpty()
                )
                assertEquals(
                    listOf("unrelated-list-id"),
                    dao.getTombstoneNaturalKeysByType(TOMBSTONE_ENTITY_COLLECTION_GENERATOR),
                )
            } finally {
                runBlocking { roomScope.coroutineContext[Job]?.cancelAndJoin() }
                db.close()
            }

            assertIntegrityAndForeignKeys(dbFile)
        }

    @Test
    fun `MIGRATION_28_29 handles clean v28 database and is idempotent when re-run`() = runTest {
        val dbFile = File(tempDir, "migration_28_29_clean_idempotent.db")
        seedV28DatabaseOnDisk(dbFile) { conn ->
            conn.execSQL(
                "INSERT INTO `entries` (`id`, `kind`, `title`, `creatorsJson`, `createdAt`, " +
                    "`updatedAt`, `hlc`, `isLocalDirty`, `hasDiscussions`, `metadataJson`) VALUES " +
                    "('art-clean', 'article', 'Clean Essay', '[]', '$TS_NEW', '$TS_NEW', '$HLC_NEW', 0, 0, '{}')"
            )
        }

        val roomScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val db = openMigratedDb(dbFile, roomScope)
        try {
            val dao = db.dao()
            assertEquals(WANT_TO_READ_TITLE, dao.getEntryById(WANT_TO_READ_COLLECTION_ID)?.title)
            assertEquals(
                listOf(WANT_TO_READ_COLLECTION_ID),
                dao.getWantCollectionSpecs().map { it.collectionId },
            )
            assertNotNull(dao.getEntryById("art-clean"))
        } finally {
            runBlocking { roomScope.coroutineContext[Job]?.cancelAndJoin() }
            db.close()
        }

        // Re-running migration directly on already-migrated DB must be an idempotent no-op.
        ConfiguredBundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
            migrateUnifyWantQueueV29(conn)
        }
        assertIntegrityAndForeignKeys(dbFile)
    }

    private fun openMigratedDb(dbFile: File, scope: CoroutineScope): RocheDatabase =
        Room.databaseBuilder<RocheDatabase>(name = dbFile.absolutePath)
            .setDriver(ConfiguredBundledSQLiteDriver())
            .setQueryCoroutineContext(scope.coroutineContext)
            .addMigrations(MIGRATION_28_29, MIGRATION_29_30)
            .addCallback(RocheDatabase.schemaCallback())
            .build()

    private fun insertTombstone(
        conn: SQLiteConnection,
        entityType: String,
        naturalKey: String,
        hlc: String,
    ) {
        conn
            .prepare(
                "INSERT INTO `sync_tombstones` (`entityType`, `naturalKey`, `deletedAt`, `hlc`, `isLocalDirty`) " +
                    "VALUES (?, ?, ?, ?, 0)"
            )
            .use { stmt ->
                stmt.bindText(1, entityType)
                stmt.bindText(2, naturalKey)
                stmt.bindText(3, TS_NEW)
                stmt.bindText(4, hlc)
                stmt.step()
            }
    }

    private fun assertIntegrityAndForeignKeys(dbFile: File) {
        ConfiguredBundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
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
        }
    }

    private fun seedV28DatabaseOnDisk(dbFile: File, populate: (SQLiteConnection) -> Unit) {
        val schemaFile = resolveSchemaV28File()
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
            conn.execSQL("PRAGMA user_version = 28")
            populate(conn)
        }
    }

    private fun resolveSchemaV28File(): File {
        val candidates =
            listOf(
                File("schemas/com.grayvines.roche.data.local.RocheDatabase/28.json"),
                File("app/schemas/com.grayvines.roche.data.local.RocheDatabase/28.json"),
                File("android/app/schemas/com.grayvines.roche.data.local.RocheDatabase/28.json"),
            )
        return candidates.firstOrNull(File::isFile)
            ?: error("Could not locate 28.json schema from ${File("").absolutePath}")
    }

    private companion object {
        private val WANT_MOVIES_ID = systemCollectionUuid("want:movies")
        private const val OTHER_LIST_ID = "custom-other-list-id"
        private const val HLC_OLD = "001796000001000-0000-peer"
        private const val HLC_NEW = "001796000009000-0000-peer"
        private const val HLC_DOMINATING = "001796999999000-0005-peer"
        private const val TS_OLD = "2026-12-01T10:00:00Z"
        private const val TS_NEW = "2026-12-10T10:00:00Z"
        private const val TS_COMP = "2026-12-08T12:00:00Z"
        private const val TS_COMP_2 = "2026-12-09T12:00:00Z"
    }
}
