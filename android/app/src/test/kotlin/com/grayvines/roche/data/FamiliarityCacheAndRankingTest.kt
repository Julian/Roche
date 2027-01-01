package com.grayvines.roche.data

import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.grayvines.roche.core.coreJson
import com.grayvines.roche.core.formatUtcMillisIso
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.inferAlbumConsumptionSummary
import com.grayvines.roche.data.catalog.loadFamiliaritySignalsForCollection
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.ConfiguredBundledSQLiteDriver
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.MIGRATION_29_30
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.model.EntryKind
import java.io.File
import java.time.Instant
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
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

private const val FAM_TEST_HLC = "001796000000000-0000-test"
private const val HOUR_MS = 3_600_000L
private const val MIN_MS = 60_000L
private const val DAY_MS = 24L * HOUR_MS

class FamiliarityCacheAndRankingTest {
    @TempDir lateinit var tempDir: File

    private var managedDbOrNull: ManagedTestDatabase? = null
    private val database: RocheDatabase
        get() = (managedDbOrNull ?: ManagedTestDatabase().also { managedDbOrNull = it }).database

    @AfterEach
    fun tearDown() {
        managedDbOrNull?.close()
        managedDbOrNull = null
    }

    @Test
    fun `MIGRATION_29_30 creates familiarity cache tables and indices from v29 schema`() = runTest {
        val dbFile = File(tempDir, "migration_29_30.db")
        seedV29DatabaseOnDisk(dbFile)

        val roomScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val migrated =
            Room.databaseBuilder<RocheDatabase>(name = dbFile.absolutePath)
                .setDriver(ConfiguredBundledSQLiteDriver())
                .setQueryCoroutineContext(roomScope.coroutineContext)
                .addMigrations(MIGRATION_29_30)
                .addCallback(RocheDatabase.schemaCallback())
                .build()
        try {
            val dao = migrated.dao()
            assertEquals(null, dao.getFamiliarityMeta("album"))
            assertTrue(dao.getTopFamiliarIdsByKind("song", "all", null, 10).isEmpty())
        } finally {
            runBlocking { roomScope.coroutineContext[Job]?.cancelAndJoin() }
            migrated.close()
        }
    }

    @Test
    fun `familiarity cache reuses across comparisons and invalidates on new consumption log`() =
        runTest {
            val catalog = CatalogStore(database)
            catalog.ensureSystemSeeded()
            val dao = database.dao()
            val nowMs = System.currentTimeMillis()
            val baseMs = nowMs - 2 * DAY_MS

            dao.upsertEntries(
                listOf(
                    entryEntity("song-fav", EntryKind.SONG, "Favorite Track", baseMs),
                    entryEntity("song-one", EntryKind.SONG, "One-Off Track", baseMs),
                )
            )
            val logs = ArrayList<ConsumptionLogEntity>()
            for (i in 0..<5) {
                logs.add(consumedLog("log-fav-$i", "song-fav", baseMs + i * HOUR_MS))
            }
            logs.add(consumedLog("log-one-0", "song-one", baseMs))
            dao.upsertConsumptionLogs(logs)

            val memberIds = listOf("song-fav", "song-one")
            val first =
                loadFamiliaritySignalsForCollection(
                    dao = dao,
                    memberIds = memberIds,
                    knownKinds = listOf(EntryKind.SONG),
                    writeLock = database.writeLock,
                )
            assertEquals(5, first["song-fav"]?.playCount)
            assertEquals(1, first["song-one"]?.playCount)
            val revBefore = dao.getFamiliarityMeta("direct:song")?.sourceRevision
            assertNotNull(revBefore)

            // Recording a comparison must NOT invalidate the familiarity cache.
            catalog.recordComparison(listOf(listOf("song-fav"), listOf("song-one")))
            val second =
                loadFamiliaritySignalsForCollection(
                    dao = dao,
                    memberIds = memberIds,
                    knownKinds = listOf(EntryKind.SONG),
                    writeLock = database.writeLock,
                )
            assertEquals(first, second)
            assertEquals(revBefore, dao.getFamiliarityMeta("direct:song")?.sourceRevision)

            // Logging a new listen must invalidate and refresh.
            val newerMs = nowMs - HOUR_MS
            dao.upsertConsumptionLog(consumedLog("log-fav-5", "song-fav", newerMs))
            val third =
                loadFamiliaritySignalsForCollection(
                    dao = dao,
                    memberIds = memberIds,
                    knownKinds = listOf(EntryKind.SONG),
                    writeLock = database.writeLock,
                )
            assertEquals(6, third["song-fav"]?.playCount)
            assertEquals(newerMs, third["song-fav"]?.lastConsumedMs)
        }

    @Test
    fun `album familiarity imputes completions from child songs and guides album backlog selection`() =
        runTest {
            val catalog = CatalogStore(database)
            catalog.ensureSystemSeeded()
            val dao = database.dao()
            val nowMs = System.currentTimeMillis()
            val recentMs = nowMs - 4 * HOUR_MS
            val oldMs = nowMs - 600 * DAY_MS

            // 6 calibrated albums.
            val calIds = (0..<6).map { "cal-alb-$it" }
            dao.upsertEntries(calIds.map { entryEntity(it, EntryKind.ALBUM, "Cal $it", oldMs) })
            dao.upsertConsumptionLogs(calIds.map { consumedLog("cl-$it", it, oldMs) })
            catalog.recordComparison(calIds.map { listOf(it) })

            // Target album with 4 tracks in metadata and 3 tracks played in two sessions (zero
            // direct album logs).
            val deepAlbumId = "alb-deep"
            val tracksMeta =
                """{"tracks":[{"title":"T1"},{"title":"T2"},{"title":"T3"},{"title":"T4"}]}"""
            dao.upsertEntry(
                entryEntity(deepAlbumId, EntryKind.ALBUM, "Deeply Played LP", oldMs, tracksMeta)
            )
            for (t in 0..<3) {
                val trackId = "deep-track-$t"
                dao.upsertEntry(entryEntity(trackId, EntryKind.SONG, "Deep Track $t", oldMs))
                dao.upsertCollectionEntry(membership(deepAlbumId, trackId, oldMs))
                dao.upsertConsumptionLog(
                    consumedLog("deep-old-$t", trackId, oldMs + t * 4 * MIN_MS)
                )
                dao.upsertConsumptionLog(
                    consumedLog("deep-rec-$t", trackId, recentMs + t * 4 * MIN_MS)
                )
            }

            // 25 shuffle-only engaged albums (1 hit track repeated 10 times -> 0 album
            // completions).
            for (a in 0..<25) {
                val albId = "alb-shuffle-$a"
                val hitId = "hit-song-$a"
                dao.upsertEntry(entryEntity(albId, EntryKind.ALBUM, "Shuffle LP $a", oldMs))
                dao.upsertEntry(entryEntity(hitId, EntryKind.SONG, "Shuffle Hit $a", oldMs))
                dao.upsertCollectionEntry(membership(albId, hitId, oldMs))
                val repeatLogs =
                    (0..<10).map { r ->
                        consumedLog("shuf-$a-$r", hitId, recentMs + r * 3 * MIN_MS)
                    }
                dao.upsertConsumptionLogs(repeatLogs)
            }

            val summary = inferAlbumConsumptionSummary(dao, deepAlbumId)
            assertEquals(2u, summary.completionCount)
            assertTrue(summary.completions.all { !it.isDirectLog })

            var deepHits = 0
            for (trial in 0..<25) {
                val cluster =
                    catalog.selectNextRankCluster(
                        collectionIdOrSlug = "albums",
                        roundIndex = 2 + trial * 3,
                        maxK = 5,
                    )
                val seedId = cluster.minByOrNull { it.selectionPriority }?.entryId
                if (seedId == deepAlbumId) deepHits += 1
            }
            assertTrue(
                deepHits >= 15,
                "Expected imputed-completion album to dominate backlog over 25 single-track shuffle albums, got $deepHits/25",
            )
        }

    @Test
    fun `large banded song list surfaces high-play uncompared classics via familiarity cache`() =
        runTest {
            val catalog = CatalogStore(database)
            catalog.ensureSystemSeeded()
            val dao = database.dao()
            val nowMs = System.currentTimeMillis()
            val oldMs = nowMs - 800 * DAY_MS

            // Seed > 500 songs to trigger BandedRankingEngine (520 total): 6 calibrated + 4
            // heavily-played classics from 2+ years ago + 510 1-play songs from 2+ years ago.
            val entries = ArrayList<EntryEntity>(520)
            val logs = ArrayList<ConsumptionLogEntity>(620)
            val classicIds = (0..<4).map { "song-classic-$it" }.toSet()
            for (i in 0..<6) {
                val id = "song-cal-$i"
                entries.add(entryEntity(id, EntryKind.SONG, "Calibrated $i", oldMs))
                logs.add(consumedLog("cl-cal-$i", id, oldMs))
            }
            for ((idx, id) in classicIds.withIndex()) {
                entries.add(entryEntity(id, EntryKind.SONG, "Classic $idx", oldMs))
                for (p in 0..<40) {
                    logs.add(consumedLog("cl-cls-$idx-$p", id, oldMs + p * MIN_MS))
                }
            }
            for (i in 0..<510) {
                val id = "song-old-%04d".format(i)
                entries.add(entryEntity(id, EntryKind.SONG, "Old One-Off $i", oldMs))
                logs.add(consumedLog("cl-old-$i", id, oldMs))
            }
            dao.upsertEntries(entries)
            dao.upsertConsumptionLogs(logs)
            catalog.recordComparison((0..<6).map { listOf("song-cal-$it") })

            val snapshot = catalog.loadRankCandidatePoolSnapshot(collectionIdOrSlug = "songs")
            assertNotNull(snapshot)
            val snap = snapshot!!
            for (classicId in classicIds) {
                assertTrue(
                    classicId in snap.memberIdSet,
                    "Expected banded pool to include high-play classic $classicId",
                )
                assertEquals(40, snap.familiaritySignals[classicId]?.playCount)
            }
        }

    private fun entryEntity(
        id: String,
        kind: EntryKind,
        title: String,
        tsMs: Long,
        metadataJson: String = "{}",
    ): EntryEntity {
        val iso = formatUtcMillisIso(Instant.ofEpochMilli(tsMs))
        return EntryEntity(
            id = id,
            kind = kind.wireValue,
            title = title,
            createdAt = iso,
            updatedAt = iso,
            hlc = FAM_TEST_HLC,
            metadataJson = metadataJson,
        )
    }

    private fun consumedLog(id: String, entryId: String, tsMs: Long): ConsumptionLogEntity {
        val iso = formatUtcMillisIso(Instant.ofEpochMilli(tsMs))
        return ConsumptionLogEntity(
            id = id,
            entryId = entryId,
            ts = iso,
            status = "consumed",
            createdAt = iso,
            hlc = FAM_TEST_HLC,
        )
    }

    private fun membership(
        collectionId: String,
        entryId: String,
        tsMs: Long,
    ): CollectionEntryEntity =
        CollectionEntryEntity(
            collectionId = collectionId,
            entryId = entryId,
            addedAt = formatUtcMillisIso(Instant.ofEpochMilli(tsMs)),
            hlc = FAM_TEST_HLC,
        )

    private fun seedV29DatabaseOnDisk(dbFile: File) {
        val schemaFile =
            listOf(
                    File("schemas/com.grayvines.roche.data.local.RocheDatabase/29.json"),
                    File("app/schemas/com.grayvines.roche.data.local.RocheDatabase/29.json"),
                    File(
                        "android/app/schemas/com.grayvines.roche.data.local.RocheDatabase/29.json"
                    ),
                )
                .firstOrNull(File::isFile)
                ?: error("Could not locate 29.json schema from ${File("").absolutePath}")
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
            conn.execSQL("PRAGMA user_version = 29")
        }
    }
}
