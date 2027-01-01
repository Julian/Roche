package com.grayvines.roche.data

import androidx.room3.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COMPARISON
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ENTRY
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_SLUG
import com.grayvines.roche.core.WANT_TO_READ_TITLE
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.coreJson
import com.grayvines.roche.core.deterministicComparisonId
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.core.systemCollectionUuid
import com.grayvines.roche.core.toSafeEpochMilli
import com.grayvines.roche.data.local.ConfiguredBundledSQLiteDriver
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
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class RocheDatabaseV29MigrationTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `MIGRATION_28_29 unifies legacy want collections, deduplicates memberships, rekeys comparisons, and cleans tombstones`() =
        runTest {
            val dbFile = File(tempDir, "migration_28_29.db")
            seedV28DatabaseOnDisk(dbFile) { conn -> insertLegacyWantFixturesV28(conn) }

            val roomScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val db = openMigratedDb(dbFile, roomScope)
            try {
                val dao = db.dao()
                val canonicalEntry = dao.getEntryById(WANT_TO_READ_COLLECTION_ID)
                assertNotNull(canonicalEntry)
                assertEquals(WANT_TO_READ_TITLE, canonicalEntry!!.title)
                val canonicalSpec = dao.getCollectionSpecById(WANT_TO_READ_COLLECTION_ID)
                assertNotNull(canonicalSpec)
                assertEquals(WANT_TO_READ_SLUG, canonicalSpec!!.slug)
                assertEquals("want", canonicalSpec.role)
                assertNull(canonicalSpec.ruleJson)

                // Only the canonical Queue want collection survives; legacy want specs/entries are
                // gone.
                val wantSpecs = dao.getWantCollectionSpecs()
                assertEquals(listOf(WANT_TO_READ_COLLECTION_ID), wantSpecs.map { it.collectionId })
                assertNull(dao.getEntryById(WANT_MOVIES_ID))
                assertNull(dao.getEntryById(WANT_VIDEOS_ID))
                assertNull(dao.getEntryById(CUSTOM_WANT_ID))
                assertNull(dao.getCollectionGenerator(WANT_VIDEOS_ID))

                // Memberships are deduplicated into canonical Queue (excluding self-containment).
                val members = dao.getCollectionMemberships(WANT_TO_READ_COLLECTION_ID)
                val byEntryId = members.associateBy { it.entryId }
                assertEquals(
                    setOf("art-1", "art-keep", "mov-1", "mov-2", "vid-1", "vid-2", "bk-custom"),
                    byEntryId.keys,
                )
                val mergedArt1 = byEntryId.getValue("art-1")
                assertEquals(HLC_NEW, mergedArt1.hlc)
                assertEquals(TS_NEW, mergedArt1.addedAt)
                assertEquals(2.5, mergedArt1.position)
                assertTrue(mergedArt1.isLocalDirty)

                // Comparisons are re-keyed to canonical Queue ID without creating comparison
                // tombstones.
                val expectedMoviesCompId =
                    deterministicComparisonId(
                        WANT_TO_READ_COLLECTION_ID,
                        parseIsoInstant(TS_COMP_MOVIES)!!.toSafeEpochMilli(),
                        listOf(listOf("mov-2"), listOf("mov-1")),
                    )
                val expectedVideosCompId =
                    deterministicComparisonId(
                        WANT_TO_READ_COLLECTION_ID,
                        parseIsoInstant(TS_COMP_VIDEOS)!!.toSafeEpochMilli(),
                        listOf(listOf("vid-1"), listOf("vid-2")),
                    )
                val scopedComps = dao.getScopedComparisonsIn(listOf(WANT_TO_READ_COLLECTION_ID))
                assertEquals(
                    setOf(expectedMoviesCompId, expectedVideosCompId),
                    scopedComps.map { it.id }.toSet(),
                )
                assertTrue(dao.getTombstoneNaturalKeysByType(TOMBSTONE_ENTITY_COMPARISON).isEmpty())

                // Legacy tombstones and stale canonical tombstones older than migrated live rows
                // are pruned;
                // newer tombstones for deleted items survive.
                val ceTombKeys =
                    dao.getTombstoneNaturalKeysByType(TOMBSTONE_ENTITY_COLLECTION_ENTRY).toSet()
                assertEquals(
                    setOf(collectionEntryNaturalKey(WANT_TO_READ_COLLECTION_ID, "deleted-item")),
                    ceTombKeys,
                )
                assertTrue(dao.getTombstoneNaturalKeysByType(TOMBSTONE_ENTITY_ENTRY).isEmpty())
            } finally {
                runBlocking { roomScope.coroutineContext[Job]?.cancelAndJoin() }
                db.close()
            }

            assertIntegrityAndForeignKeys(dbFile)
        }

    @Test
    fun `MIGRATION_28_29 creates canonical Queue when v28 database had only legacy split want collection`() =
        runTest {
            val dbFile = File(tempDir, "migration_28_29_no_canonical.db")
            seedV28DatabaseOnDisk(dbFile) { conn ->
                conn.execSQL(
                    "INSERT INTO `entries` (`id`, `kind`, `title`, `creatorsJson`, `createdAt`, " +
                        "`updatedAt`, `hlc`, `isLocalDirty`, `hasDiscussions`, `metadataJson`) VALUES " +
                        "('$WANT_VIDEOS_ID', 'collection', 'Want: Videos', '[]', '$TS_OLD', '$TS_OLD', '$HLC_OLD', 0, 0, '{}'), " +
                        "('vid-only', 'video', 'Solo Talk', '[]', '$TS_NEW', '$TS_NEW', '$HLC_NEW', 0, 0, '{}')"
                )
                conn.execSQL(
                    "INSERT INTO `collection_specs` (`collectionId`, `slug`, `role`) VALUES " +
                        "('$WANT_VIDEOS_ID', 'want:videos', 'want')"
                )
                conn.execSQL(
                    "INSERT INTO `collection_entries` (`collectionId`, `entryId`, `addedAt`, `hlc`, `isLocalDirty`) VALUES " +
                        "('$WANT_VIDEOS_ID', 'vid-only', '$TS_NEW', '$HLC_NEW', 0)"
                )
            }

            val roomScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val db = openMigratedDb(dbFile, roomScope)
            try {
                val dao = db.dao()
                assertEquals(
                    WANT_TO_READ_TITLE,
                    dao.getEntryById(WANT_TO_READ_COLLECTION_ID)?.title,
                )
                assertEquals(
                    WANT_TO_READ_SLUG,
                    dao.getCollectionSpecById(WANT_TO_READ_COLLECTION_ID)?.slug,
                )
                assertEquals(
                    1,
                    dao.hasCollectionMembership(WANT_TO_READ_COLLECTION_ID, "vid-only"),
                )
                assertNull(dao.getEntryById(WANT_VIDEOS_ID))
            } finally {
                runBlocking { roomScope.coroutineContext[Job]?.cancelAndJoin() }
                db.close()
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

    private fun insertLegacyWantFixturesV28(conn: SQLiteConnection) {
        conn.execSQL(
            "INSERT INTO `entries` (`id`, `kind`, `title`, `creatorsJson`, `createdAt`, " +
                "`updatedAt`, `hlc`, `isLocalDirty`, `hasDiscussions`, `metadataJson`) VALUES " +
                "('$WANT_TO_READ_COLLECTION_ID', 'collection', 'Want to Read', '[]', '$TS_OLD', '$TS_OLD', '$HLC_OLD', 0, 0, '{}'), " +
                "('$WANT_MOVIES_ID', 'collection', 'Want: Movies', '[]', '$TS_OLD', '$TS_OLD', '$HLC_OLD', 0, 0, '{}'), " +
                "('$WANT_VIDEOS_ID', 'collection', 'Want: Videos', '[]', '$TS_OLD', '$TS_OLD', '$HLC_OLD', 0, 0, '{}'), " +
                "('$CUSTOM_WANT_ID', 'collection', 'Weekend Watch', '[]', '$TS_OLD', '$TS_OLD', '$HLC_OLD', 0, 0, '{}'), " +
                "('art-1', 'article', 'Overlap Essay', '[]', '$TS_OLD', '$TS_OLD', '$HLC_OLD', 0, 0, '{}'), " +
                "('art-keep', 'article', 'Kept Essay', '[]', '$TS_OLD', '$TS_OLD', '$HLC_OLD', 0, 0, '{}'), " +
                "('mov-1', 'movie', 'Stalker', '[]', '$TS_OLD', '$TS_OLD', '$HLC_OLD', 0, 0, '{}'), " +
                "('mov-2', 'movie', 'Solaris', '[]', '$TS_OLD', '$TS_OLD', '$HLC_OLD', 0, 0, '{}'), " +
                "('vid-1', 'video', 'Talk One', '[]', '$TS_OLD', '$TS_OLD', '$HLC_OLD', 0, 0, '{}'), " +
                "('vid-2', 'video', 'Talk Two', '[]', '$TS_OLD', '$TS_OLD', '$HLC_OLD', 0, 0, '{}'), " +
                "('bk-custom', 'book', 'Piranesi', '[]', '$TS_OLD', '$TS_OLD', '$HLC_OLD', 0, 0, '{}')"
        )
        conn.execSQL(
            "INSERT INTO `collection_specs` (`collectionId`, `slug`, `role`) VALUES " +
                "('$WANT_TO_READ_COLLECTION_ID', 'want:read', 'want'), " +
                "('$WANT_MOVIES_ID', 'want:movies', 'want'), " +
                "('$WANT_VIDEOS_ID', 'want:videos', 'want'), " +
                "('$CUSTOM_WANT_ID', 'want:custom_weekend', 'want')"
        )
        conn.execSQL(
            "INSERT INTO `entry_identifiers` (`scheme`, `value`, `entryId`) VALUES " +
                "('slug', 'want:read', '$WANT_TO_READ_COLLECTION_ID'), " +
                "('slug', 'want:movies', '$WANT_MOVIES_ID'), " +
                "('slug', 'want:videos', '$WANT_VIDEOS_ID'), " +
                "('slug', 'want:custom_weekend', '$CUSTOM_WANT_ID')"
        )
        conn.execSQL(
            "INSERT INTO `collection_entries` (`collectionId`, `entryId`, `position`, `addedAt`, `hlc`, `isLocalDirty`) VALUES " +
                "('$WANT_TO_READ_COLLECTION_ID', 'art-1', 2.5, '$TS_OLD', '$HLC_OLD', 0), " +
                "('$WANT_TO_READ_COLLECTION_ID', 'art-keep', NULL, '$TS_OLD', '$HLC_OLD', 0), " +
                "('$WANT_MOVIES_ID', 'art-1', NULL, '$TS_NEW', '$HLC_NEW', 1), " +
                "('$WANT_MOVIES_ID', 'mov-1', 1.0, '$TS_NEW', '$HLC_NEW', 0), " +
                "('$WANT_MOVIES_ID', 'mov-2', NULL, '$TS_OLD', '$HLC_OLD', 0), " +
                "('$WANT_MOVIES_ID', '$WANT_TO_READ_COLLECTION_ID', NULL, '$TS_OLD', '$HLC_OLD', 0), " +
                "('$WANT_VIDEOS_ID', 'vid-1', NULL, '$TS_NEW', '$HLC_NEW', 0), " +
                "('$WANT_VIDEOS_ID', 'vid-2', NULL, '$TS_OLD', '$HLC_OLD', 0), " +
                "('$CUSTOM_WANT_ID', 'bk-custom', NULL, '$TS_NEW', '$HLC_NEW', 0)"
        )
        val moviesOrdering = """[["mov-2"],["mov-1"]]"""
        val videosOrdering = """[["vid-1"],["vid-2"]]"""
        conn.execSQL(
            "INSERT INTO `comparisons` (`id`, `ts`, `scopeCollectionId`, `orderingJson`, `createdAt`, `hlc`, `isLocalDirty`) VALUES " +
                "('old-comp-movies', '$TS_COMP_MOVIES', '$WANT_MOVIES_ID', '$moviesOrdering', '$TS_COMP_MOVIES', '$HLC_NEW', 1), " +
                "('old-comp-videos', '$TS_COMP_VIDEOS', '$WANT_VIDEOS_ID', '$videosOrdering', '$TS_COMP_VIDEOS', '$HLC_OLD', 0)"
        )
        conn.execSQL(
            "INSERT INTO `collection_generators` (`collectionId`, `enabled`, `currentEntryId`, `drawnAt`, `updatedAt`, `hlc`, `isLocalDirty`) VALUES " +
                "('$WANT_VIDEOS_ID', 1, 'vid-1', '$TS_OLD', '$TS_OLD', '$HLC_OLD', 0)"
        )
        insertLegacyTombstone(
            conn,
            TOMBSTONE_ENTITY_COLLECTION_ENTRY,
            "$WANT_VIDEOS_ID\u0000vid-1",
            HLC_NEW,
        )
        insertLegacyTombstone(
            conn,
            TOMBSTONE_ENTITY_COLLECTION_ENTRY,
            "$WANT_TO_READ_COLLECTION_ID\u0000mov-1",
            HLC_OLD,
        )
        insertLegacyTombstone(
            conn,
            TOMBSTONE_ENTITY_COLLECTION_ENTRY,
            "$WANT_TO_READ_COLLECTION_ID\u0000deleted-item",
            HLC_NEW,
        )
        insertLegacyTombstone(conn, TOMBSTONE_ENTITY_ENTRY, WANT_VIDEOS_ID, HLC_NEW)
    }

    private fun insertLegacyTombstone(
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
        private val WANT_VIDEOS_ID = systemCollectionUuid("want:videos")
        private const val CUSTOM_WANT_ID = "custom-want-collection-id"
        private const val HLC_OLD = "001796000001000-0000-peer"
        private const val HLC_NEW = "001796000009000-0000-peer"
        private const val TS_OLD = "2026-12-01T10:00:00Z"
        private const val TS_NEW = "2026-12-10T10:00:00Z"
        private const val TS_COMP_MOVIES = "2026-12-08T12:00:00Z"
        private const val TS_COMP_VIDEOS = "2026-12-09T12:00:00Z"
    }
}
