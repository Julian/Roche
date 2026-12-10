package com.grayvines.roche.data

import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.grayvines.roche.core.systemCollectionUuid
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionGeneratorEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.ListStatusFilter
import com.grayvines.roche.ui.catalog.formatListContextCountSubtitle
import com.grayvines.roche.ui.catalog.formatListOverviewCountLabel
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

private const val OVW_T1 = "2026-12-09T10:00:00Z"
private const val OVW_T2 = "2026-12-09T11:00:00Z"
private const val OVW_T3 = "2026-12-09T12:00:00Z"
private const val OVW_T4 = "2026-12-09T13:00:00Z"
private const val OVW_HLC = "001796810400000-0001-srv"

class GeneratorOverviewAndSyncFixesTest {
    @TempDir lateinit var tempDir: File

    private var dbOrNull: RocheDatabase? = null

    private fun openDb(): RocheDatabase {
        val existing = dbOrNull
        if (existing != null) return existing
        val dbFile = File(tempDir, "gen-overview-fixes.db")
        val built =
            Room.databaseBuilder<RocheDatabase>(dbFile.absolutePath)
                .setDriver(BundledSQLiteDriver())
                .build()
        dbOrNull = built
        return built
    }

    @AfterEach
    fun tearDown() {
        dbOrNull?.close()
        dbOrNull = null
    }

    @Test
    fun `generator overview produces distinct poolCompletedCount, poolRemainingCount, and entryCount`() =
        runTest {
            val db = openDb()
            val catalog = CatalogStore(dao = db.dao(), writeLock = db.writeLock)
            catalog.ensureSystemSeeded()
            seedDistinctGeneratorFixture(db)

            val summary = catalog.getSnapshot().lists.first { it.collectionId == "col-1001" }
            assertEquals(7, summary.poolTotalCount)
            assertEquals(2, summary.poolCompletedCount)
            assertEquals(5, summary.poolRemainingCount)
            assertEquals(3, summary.entryCount)
            assertNotEquals(summary.poolCompletedCount, summary.entryCount)
            assertEquals(
                summary.poolTotalCount,
                summary.poolCompletedCount + summary.poolRemainingCount,
            )
            assertEquals("2 / 7", formatListOverviewCountLabel(summary))
            assertEquals("2 / 7 completed", formatListContextCountSubtitle(summary))
        }

    @Test
    fun `generator overview handles paused, empty, completed, and consumed-plus-abandoned pools`() =
        runTest {
            val db = openDb()
            val catalog = CatalogStore(dao = db.dao(), writeLock = db.writeLock)
            catalog.ensureSystemSeeded()
            seedEdgeCaseGenerators(db)

            val listsById = catalog.getSnapshot().lists.associateBy { it.collectionId }
            val empty = listsById.getValue("col-empty")
            assertTrue(empty.hasGenerator)
            assertEquals(0, empty.poolTotalCount)
            assertEquals("0", formatListOverviewCountLabel(empty))
            assertEquals("0 entries", formatListContextCountSubtitle(empty))

            val paused = listsById.getValue("col-paused")
            assertTrue(paused.hasGenerator)
            assertFalse(paused.generatorEnabled)
            assertEquals(1, paused.poolCompletedCount)
            assertEquals(1, paused.poolTotalCount)
            assertEquals(0, paused.poolRemainingCount)
            assertEquals("1 / 1", formatListOverviewCountLabel(paused))
            assertEquals("1 / 1 completed", formatListContextCountSubtitle(paused))
        }

    @Test
    fun `abandoned album with consumed child song stays excluded until explicitly re-engaged`() =
        runTest {
            val db = openDb()
            val catalog = CatalogStore(dao = db.dao(), writeLock = db.writeLock)
            catalog.ensureSystemSeeded()
            db.inWriteTx {
                val dao = db.dao()
                dao.upsertEntries(
                    listOf(
                        entry("alb-skip", EntryKind.ALBUM, "Skipped Album"),
                        entry("song-skip-1", EntryKind.SONG, "Track 1"),
                    )
                )
                dao.upsertCollectionEntry(member("alb-skip", "song-skip-1"))
                dao.upsertConsumptionLog(log("l-song-before", "song-skip-1", "consumed", OVW_T1))
                dao.upsertConsumptionLog(log("l-ab", "alb-skip", "abandoned", OVW_T2))
                dao.upsertConsumptionLog(log("l-song-after", "song-skip-1", "consumed", OVW_T3))
            }

            val albumsId = systemCollectionUuid(EntryKind.ALBUM.systemListSlug)
            assertEquals(0, catalog.loadCollectionPage(albumsId).totalCount)
            assertEquals(1, catalog.loadCollectionPage(albumsId).allTotalCount)
            assertEquals(
                0,
                catalog
                    .loadCollectionPage(albumsId, statusFilter = ListStatusFilter.STARTED)
                    .filteredTotalCount,
            )

            db.inWriteTx {
                db.dao().upsertConsumptionLog(log("l-restart", "alb-skip", "started", OVW_T4))
            }
            assertEquals(1, catalog.loadCollectionPage(albumsId).totalCount)
            assertEquals(
                1,
                catalog
                    .loadCollectionPage(albumsId, statusFilter = ListStatusFilter.STARTED)
                    .filteredTotalCount,
            )
        }

    @Test
    fun `format helpers clamp out-of-range generator counts and preserve manual list labels`() {
        val clamped =
            CatalogListSummary(
                collectionId = "g-1",
                slug = "g-1",
                title = "Draw",
                isDynamic = false,
                role = CollectionRole.LIST,
                entryCount = 419,
                isPriorityScoped = false,
                hasGenerator = true,
                generatorEnabled = true,
                poolCompletedCount = 1500,
                poolTotalCount = 1101,
                poolRemainingCount = 0,
            )
        assertEquals("1,101 / 1,101", formatListOverviewCountLabel(clamped))
        assertEquals("1,101 / 1,101 completed", formatListContextCountSubtitle(clamped))

        val manualSingle =
            clamped.copy(hasGenerator = false, generatorEnabled = false, entryCount = 1)
        assertEquals("1", formatListOverviewCountLabel(manualSingle))
        assertEquals("1 entry", formatListContextCountSubtitle(manualSingle))
    }

    private suspend fun seedDistinctGeneratorFixture(db: RocheDatabase) {
        val dao = db.dao()
        db.inWriteTx {
            dao.upsertEntries(
                listOf(
                    entry("col-1001", EntryKind.COLLECTION, "1001 Albums"),
                    entry("alb-1", EntryKind.ALBUM, "Finished Album"),
                    entry("alb-2", EntryKind.ALBUM, "Abandoned Album"),
                    entry("alb-3", EntryKind.ALBUM, "Track-Listened Album A"),
                    entry("alb-4", EntryKind.ALBUM, "Track-Listened Album B"),
                    entry("alb-5", EntryKind.ALBUM, "Untouched A"),
                    entry("alb-6", EntryKind.ALBUM, "Untouched B"),
                    entry("alb-7", EntryKind.ALBUM, "Untouched C"),
                    entry("song-alb-3", EntryKind.SONG, "Played Track A"),
                    entry("song-alb-4", EntryKind.SONG, "Played Track B"),
                )
            )
            dao.upsertCollectionSpec(listSpec("col-1001", "1001-albums"))
            dao.upsertCollectionGenerator(
                CollectionGeneratorEntity(
                    collectionId = "col-1001",
                    enabled = true,
                    currentEntryId = "alb-3",
                    drawnAt = OVW_T1,
                    updatedAt = OVW_T1,
                    hlc = OVW_HLC,
                )
            )
            (1..7).forEach { idx -> dao.upsertCollectionEntry(member("col-1001", "alb-$idx")) }
            dao.upsertCollectionEntry(member("alb-3", "song-alb-3"))
            dao.upsertCollectionEntry(member("alb-4", "song-alb-4"))
            dao.upsertConsumptionLog(log("log-1", "alb-1", "consumed", OVW_T1))
            dao.upsertConsumptionLog(log("log-2", "alb-2", "abandoned", OVW_T1))
            dao.upsertConsumptionLog(log("log-3", "song-alb-3", "consumed", OVW_T1))
            dao.upsertConsumptionLog(log("log-4", "song-alb-4", "consumed", OVW_T1))
        }
    }

    private suspend fun seedEdgeCaseGenerators(db: RocheDatabase) {
        val dao = db.dao()
        db.inWriteTx {
            dao.upsertEntries(
                listOf(
                    entry("col-empty", EntryKind.COLLECTION, "Empty Draw"),
                    entry("col-paused", EntryKind.COLLECTION, "Paused Draw"),
                    entry("alb-both", EntryKind.ALBUM, "Consumed And Abandoned"),
                )
            )
            dao.upsertCollectionSpec(listSpec("col-empty", "empty-draw"))
            dao.upsertCollectionSpec(listSpec("col-paused", "paused-draw"))
            dao.upsertCollectionGenerator(
                CollectionGeneratorEntity(
                    collectionId = "col-empty",
                    enabled = true,
                    currentEntryId = null,
                    drawnAt = null,
                    updatedAt = OVW_T1,
                    hlc = OVW_HLC,
                )
            )
            dao.upsertCollectionGenerator(
                CollectionGeneratorEntity(
                    collectionId = "col-paused",
                    enabled = false,
                    currentEntryId = null,
                    drawnAt = null,
                    updatedAt = OVW_T1,
                    hlc = OVW_HLC,
                )
            )
            dao.upsertCollectionEntry(member("col-paused", "alb-both"))
            dao.upsertConsumptionLog(log("log-both-1", "alb-both", "abandoned", OVW_T1))
            dao.upsertConsumptionLog(log("log-both-2", "alb-both", "consumed", OVW_T2))
        }
    }

    private fun entry(id: String, kind: EntryKind, title: String): EntryEntity =
        EntryEntity(
            id = id,
            kind = kind.wireValue,
            title = title,
            creatorsJson = """["Artist"]""",
            createdAt = OVW_T1,
            updatedAt = OVW_T1,
            hlc = OVW_HLC,
        )

    private fun listSpec(id: String, slug: String): CollectionSpecEntity =
        CollectionSpecEntity(
            collectionId = id,
            slug = slug,
            role = CollectionRole.LIST.wireValue,
            ruleJson = null,
            color = null,
        )

    private fun member(colId: String, entryId: String): CollectionEntryEntity =
        CollectionEntryEntity(
            collectionId = colId,
            entryId = entryId,
            position = null,
            addedAt = OVW_T1,
            hlc = OVW_HLC,
        )

    private fun log(id: String, entryId: String, status: String, ts: String): ConsumptionLogEntity =
        ConsumptionLogEntity(id, entryId, ts, status, null, ts, OVW_HLC)
}
