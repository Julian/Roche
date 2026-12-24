package com.grayvines.roche.data

import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.grayvines.roche.core.systemCollectionUuid
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ComparisonEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.ListStatusFilter
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

private const val EDGE_TS_T1 = "2026-12-01T10:00:00Z"
private const val EDGE_TS_T2 = "2026-12-02T10:00:00Z"
private const val EDGE_HLC = "001796810400000-0000-edge"

class LargeListStatusAndEdgeCasesTest {
    @TempDir lateinit var tempDir: File

    private var dbOrNull: RocheDatabase? = null

    private fun openDb(): RocheDatabase {
        val existing = dbOrNull
        if (existing != null) return existing
        val built =
            Room.databaseBuilder<RocheDatabase>(File(tempDir, "large-status-test.db").absolutePath)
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
    fun `consumed track plus consumed album, merged track, and abandoned status obey SQL rules`() =
        runTest {
            val db = openDb()
            val catalog = CatalogStore(db)
            catalog.ensureSystemSeeded()
            seedEdgeAlbumFixture(db)

            val albumsId = systemCollectionUuid(EntryKind.ALBUM.systemListSlug)
            val engaged = catalog.loadCollectionPage(albumsId)
            assertEquals(setOf("alb-both"), engaged.entries.map { it.entry.id }.toSet())
            assertEquals(3, engaged.allTotalCount)

            val started =
                catalog.loadCollectionPage(albumsId, statusFilter = ListStatusFilter.STARTED)
            assertTrue(started.entries.isEmpty())

            val consumed =
                catalog.loadCollectionPage(albumsId, statusFilter = ListStatusFilter.CONSUMED)
            assertEquals(listOf("alb-both"), consumed.entries.map { it.entry.id })

            val all = catalog.loadCollectionPage(albumsId, statusFilter = ListStatusFilter.ALL)
            assertEquals(3, all.filteredTotalCount)
            assertFalse(all.entries.first { it.entry.id == "alb-both" }.isUnranked)
            assertTrue(all.entries.first { it.entry.id == "alb-abandoned" }.isUnranked)
            assertTrue(all.entries.first { it.entry.id == "alb-merged-host" }.isUnranked)

            // Multiselect New-only (UNENGAGED) returns only unengaged entries
            val newOnly =
                catalog.loadCollectionPage(albumsId, statusFilter = ListStatusFilter.UNENGAGED)
            assertEquals(
                setOf("alb-abandoned", "alb-merged-host"),
                newOnly.entries.map { it.entry.id }.toSet(),
            )
            // New & Finished returns engaged-finished plus unengaged entries
            val newOrFinished =
                catalog.loadCollectionPage(
                    albumsId,
                    statusFilter = ListStatusFilter.NEW_OR_FINISHED,
                )
            assertEquals(3, newOrFinished.filteredTotalCount)
            // New & Started excludes Finished-only items
            val notFinished =
                catalog.loadCollectionPage(albumsId, statusFilter = ListStatusFilter.NOT_FINISHED)
            assertEquals(
                setOf("alb-abandoned", "alb-merged-host"),
                notFinished.entries.map { it.entry.id }.toSet(),
            )
            assertEquals(
                ListStatusFilter.UNENGAGED,
                ListStatusFilter.fromSelection(
                    includeNew = true,
                    includeStarted = false,
                    includeFinished = false,
                ),
            )
            assertEquals(
                ListStatusFilter.NOT_FINISHED,
                ListStatusFilter.fromSelection(
                    includeNew = true,
                    includeStarted = true,
                    includeFinished = false,
                ),
            )
            assertEquals(
                ListStatusFilter.NEW_OR_FINISHED,
                ListStatusFilter.fromSelection(
                    includeNew = true,
                    includeStarted = false,
                    includeFinished = true,
                ),
            )
        }

    @Test
    fun `large consumed dynamic list and large manual list obey status filter semantics`() =
        runTest {
            val db = openDb()
            val catalog = CatalogStore(db)
            catalog.ensureSystemSeeded()
            seedLargeCollectionsFixture(db)

            val consumedDyn = catalog.loadCollectionPage("custom-consumed-movies")
            assertEquals(ListStatusFilter.ALL, consumedDyn.defaultStatusFilter)
            assertEquals(505, consumedDyn.totalCount)
            assertEquals(505, consumedDyn.allTotalCount)

            val consumedDynStarted =
                catalog.loadCollectionPage(
                    "custom-consumed-movies",
                    statusFilter = ListStatusFilter.STARTED,
                )
            assertEquals(0, consumedDynStarted.filteredTotalCount)
            assertTrue(consumedDynStarted.entries.isEmpty())

            val manualEngaged =
                catalog.loadCollectionPage(
                    "large-manual-col",
                    statusFilter = ListStatusFilter.ENGAGED,
                    limit = 20,
                )
            assertEquals(ListStatusFilter.ALL, manualEngaged.defaultStatusFilter)
            assertEquals(2, manualEngaged.filteredTotalCount)
            assertEquals(
                setOf("mov-unlogged-compared-a", "mov-unlogged-compared-b"),
                manualEngaged.entries.map { it.entry.id }.toSet(),
            )
        }

    @Test
    fun `large banded lists obey multiselect unengaged not finished and new or finished filters`() =
        runTest {
            val db = openDb()
            val catalog = CatalogStore(db)
            catalog.ensureSystemSeeded()
            seedLargeCollectionsFixture(db)
            val moviesId = systemCollectionUuid(EntryKind.MOVIE.systemListSlug)

            val p1 =
                catalog.loadCollectionPage(
                    moviesId,
                    statusFilter = ListStatusFilter.UNENGAGED,
                    limit = 20,
                    offset = 0,
                )
            val p2 =
                catalog.loadCollectionPage(
                    moviesId,
                    statusFilter = ListStatusFilter.UNENGAGED,
                    limit = 20,
                    offset = 20,
                )
            assertEquals(505, p1.filteredTotalCount)
            assertEquals(20, p1.entries.size)
            assertTrue(p1.hasMore)
            assertTrue(p1.entries.all { it.isUnranked && it.entry.id.startsWith("mov-u-") })
            assertEquals(20, p2.entries.size)
            assertTrue(
                p1.entries.map { it.entry.id }.none { id -> p2.entries.any { it.entry.id == id } }
            )

            val notFinished =
                catalog.loadCollectionPage(
                    moviesId,
                    statusFilter = ListStatusFilter.NOT_FINISHED,
                    limit = 20,
                )
            assertEquals(505, notFinished.filteredTotalCount)

            val boundary =
                catalog.loadCollectionPage(
                    moviesId,
                    statusFilter = ListStatusFilter.NEW_OR_FINISHED,
                    limit = 20,
                    offset = 500,
                )
            assertEquals(1010, boundary.filteredTotalCount)
            assertEquals(20, boundary.entries.size)
            assertTrue(boundary.entries.take(5).all { !it.isUnranked })
            assertTrue(boundary.entries.drop(5).all { it.isUnranked })

            val manualNew =
                catalog.loadCollectionPage(
                    "large-manual-col",
                    statusFilter = ListStatusFilter.UNENGAGED,
                    limit = 15,
                    offset = 15,
                )
            assertEquals(505, manualNew.filteredTotalCount)
            assertEquals(15, manualNew.entries.size)
            assertTrue(manualNew.entries.all { it.entry.id.startsWith("mov-u-") })
        }

    @Test
    fun `seeder migrates legacy consumed kind list rules with arbitrary JSON spacing`() = runTest {
        val db = openDb()
        val dao = db.dao()
        val albumsId = systemCollectionUuid(EntryKind.ALBUM.systemListSlug)
        db.inWriteTx {
            dao.upsertEntry(entryEntity(albumsId, EntryKind.COLLECTION, "Albums"))
            dao.upsertCollectionSpec(
                CollectionSpecEntity(
                    collectionId = albumsId,
                    slug = "albums",
                    role = CollectionRole.LIST.wireValue,
                    ruleJson = """{ "consumed" : true, "kind" : "album" }""",
                )
            )
        }
        val catalog = CatalogStore(db)
        catalog.ensureSystemSeeded()
        val migrated = dao.getAllCollectionSpecs().firstOrNull { it.collectionId == albumsId }
        assertEquals("""{"kind":"album"}""", migrated?.ruleJson)
        assertNull(dao.getEntryById("non-existent"))
    }

    private suspend fun seedEdgeAlbumFixture(db: RocheDatabase) {
        val dao = db.dao()
        db.inWriteTx {
            dao.upsertEntries(
                listOf(
                    entryEntity("alb-both", EntryKind.ALBUM, "Both Consumed"),
                    entryEntity("alb-abandoned", EntryKind.ALBUM, "Started Then Abandoned"),
                    entryEntity("alb-merged-host", EntryKind.ALBUM, "Merged Track Host"),
                    entryEntity("song-live", EntryKind.SONG, "Live Track"),
                    entryEntity(
                        "song-merged",
                        EntryKind.SONG,
                        "Merged Track",
                        mergedIntoId = "song-live",
                    ),
                )
            )
            dao.upsertCollectionEntry(
                CollectionEntryEntity("alb-both", "song-live", 1.0, EDGE_TS_T1, EDGE_HLC)
            )
            dao.upsertCollectionEntry(
                CollectionEntryEntity("alb-merged-host", "song-merged", 1.0, EDGE_TS_T1, EDGE_HLC)
            )
            dao.upsertConsumptionLog(log("l-1", "song-live", "consumed", EDGE_TS_T1))
            dao.upsertConsumptionLog(log("l-2", "alb-both", "consumed", EDGE_TS_T1))
            dao.upsertConsumptionLog(log("l-3", "alb-abandoned", "started", EDGE_TS_T1))
            dao.upsertConsumptionLog(log("l-4", "alb-abandoned", "abandoned", EDGE_TS_T2))
            dao.upsertConsumptionLog(log("l-5", "song-merged", "consumed", EDGE_TS_T1))
        }
    }

    private suspend fun seedLargeCollectionsFixture(db: RocheDatabase) {
        val dao = db.dao()
        val (entries, logs, memberships) = buildLargeCollectionsBatch()
        db.inWriteTx {
            dao.upsertEntries(entries)
            dao.upsertCollectionSpecs(largeCollectionSpecs())
            memberships.forEach { dao.upsertCollectionEntry(it) }
            logs.forEach { dao.upsertConsumptionLog(it) }
            dao.insertComparisonIgnore(
                ComparisonEntity(
                    id = "cmp-unlogged",
                    ts = EDGE_TS_T1,
                    scopeCollectionId = null,
                    orderingJson = """[["mov-unlogged-compared-a"],["mov-unlogged-compared-b"]]""",
                    createdAt = EDGE_TS_T1,
                    hlc = EDGE_HLC,
                )
            )
        }
    }

    private fun buildLargeCollectionsBatch():
        Triple<List<EntryEntity>, List<ConsumptionLogEntity>, List<CollectionEntryEntity>> {
        val entries = ArrayList<EntryEntity>(520)
        val logs = ArrayList<ConsumptionLogEntity>(510)
        val memberships = ArrayList<CollectionEntryEntity>(510)
        entries.add(entryEntity("custom-consumed-movies", EntryKind.COLLECTION, "Consumed Movies"))
        entries.add(entryEntity("large-manual-col", EntryKind.COLLECTION, "Large Manual"))
        entries.add(entryEntity("mov-unlogged-compared-a", EntryKind.MOVIE, "Compared A"))
        entries.add(entryEntity("mov-unlogged-compared-b", EntryKind.MOVIE, "Compared B"))
        memberships.add(membership("large-manual-col", "mov-unlogged-compared-a"))
        memberships.add(membership("large-manual-col", "mov-unlogged-compared-b"))
        for (i in 0 until 505) {
            val id = "mov-c-$i"
            entries.add(entryEntity(id, EntryKind.MOVIE, "Movie C $i"))
            logs.add(log("lc-$i", id, "consumed", EDGE_TS_T1))
        }
        for (i in 0 until 505) {
            val id = "mov-u-$i"
            entries.add(entryEntity(id, EntryKind.MOVIE, "Movie U $i"))
            memberships.add(membership("large-manual-col", id))
        }
        return Triple(entries, logs, memberships)
    }

    private fun largeCollectionSpecs(): List<CollectionSpecEntity> =
        listOf(
            CollectionSpecEntity(
                "custom-consumed-movies",
                "custom-consumed-movies",
                CollectionRole.LIST.wireValue,
                """{"kind":"movie","consumed":true}""",
            ),
            CollectionSpecEntity(
                "large-manual-col",
                "large-manual-col",
                CollectionRole.LIST.wireValue,
                null,
            ),
        )

    private fun membership(colId: String, entryId: String): CollectionEntryEntity =
        CollectionEntryEntity(colId, entryId, null, EDGE_TS_T1, EDGE_HLC)

    private fun entryEntity(
        id: String,
        kind: EntryKind,
        title: String,
        mergedIntoId: String? = null,
    ): EntryEntity =
        EntryEntity(
            id = id,
            kind = kind.wireValue,
            title = title,
            mergedIntoId = mergedIntoId,
            createdAt = EDGE_TS_T1,
            updatedAt = EDGE_TS_T1,
            hlc = EDGE_HLC,
        )

    private fun log(id: String, entryId: String, status: String, ts: String): ConsumptionLogEntity =
        ConsumptionLogEntity(id, entryId, ts, status, null, ts, EDGE_HLC)
}
