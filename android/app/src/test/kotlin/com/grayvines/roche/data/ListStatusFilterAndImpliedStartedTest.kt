package com.grayvines.roche.data

import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.grayvines.roche.core.systemCollectionUuid
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.ListStatusFilter
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

private const val TEST_NOW = "2026-12-09T10:00:00Z"
private const val TEST_HLC = "001796810400000-0000-test"

class ListStatusFilterAndImpliedStartedTest {
    @TempDir lateinit var tempDir: File

    private var dbOrNull: RocheDatabase? = null

    private fun openDb(): RocheDatabase {
        val existing = dbOrNull
        if (existing != null) return existing
        val dbFile = File(tempDir, "list-status-test.db")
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
    fun `albums list defaults to engaged, implies started from tracks, and supports all filter`() =
        runTest {
            val db = openDb()
            val catalog = CatalogStore(dao = db.dao(), writeLock = db.writeLock)
            catalog.ensureSystemSeeded()
            seedAlbumFixture(db)

            val albumsId = systemCollectionUuid(EntryKind.ALBUM.systemListSlug)
            val engagedPage = catalog.loadCollectionPage(albumsId)
            assertEquals(ListStatusFilter.ENGAGED, engagedPage.defaultStatusFilter)
            assertEquals(ListStatusFilter.ENGAGED, engagedPage.statusFilter)
            assertEquals(3, engagedPage.totalCount)
            assertEquals(4, engagedPage.allTotalCount)
            assertEquals(
                setOf("alb-fin", "alb-start", "alb-track"),
                engagedPage.entries.map { it.entry.id }.toSet(),
            )

            val consumedPage =
                catalog.loadCollectionPage(albumsId, statusFilter = ListStatusFilter.CONSUMED)
            assertEquals(listOf("alb-fin"), consumedPage.entries.map { it.entry.id })

            val startedPage =
                catalog.loadCollectionPage(albumsId, statusFilter = ListStatusFilter.STARTED)
            assertEquals(
                setOf("alb-start", "alb-track"),
                startedPage.entries.map { it.entry.id }.toSet(),
            )

            val allPage = catalog.loadCollectionPage(albumsId, statusFilter = ListStatusFilter.ALL)
            assertEquals(4, allPage.filteredTotalCount)
            val unstartedRow = allPage.entries.first { it.entry.id == "alb-unstarted" }
            assertNull(unstartedRow.tier)
        }

    @Test
    fun `unstarted album appears in detail appearances and can be focus ranked`() = runTest {
        val db = openDb()
        val catalog = CatalogStore(dao = db.dao(), writeLock = db.writeLock)
        catalog.ensureSystemSeeded()
        seedAlbumFixture(db)

        val albumsId = systemCollectionUuid(EntryKind.ALBUM.systemListSlug)
        val detail = catalog.loadEntryDetail("alb-unstarted")
        val albumApp = detail?.appearances?.firstOrNull { it.collectionId == albumsId }
        assertTrue(albumApp != null, "Unstarted album should still appear under Albums")
        assertNull(albumApp?.rank)
        assertEquals(3, albumApp?.totalCount)

        val cluster =
            catalog.selectNextRankCluster(
                collectionIdOrSlug = albumsId,
                focusEntryId = "alb-unstarted",
                maxK = 3,
            )
        assertTrue(cluster.any { it.entryId == "alb-unstarted" })
    }

    private suspend fun seedAlbumFixture(db: RocheDatabase) {
        val dao = db.dao()
        db.inWriteTx {
            dao.upsertEntries(fixtureEntries())
            dao.upsertCollectionEntry(
                CollectionEntryEntity(
                    collectionId = "alb-track",
                    entryId = "song-1",
                    position = 1.0,
                    addedAt = TEST_NOW,
                    hlc = TEST_HLC,
                )
            )
            fixtureLogs().forEach { dao.upsertConsumptionLog(it) }
        }
    }

    private fun fixtureEntries(): List<EntryEntity> =
        listOf(
            albumEntry("alb-fin", "Kind of Blue"),
            albumEntry("alb-start", "In Rainbows"),
            albumEntry("alb-track", "Kid A"),
            albumEntry("alb-unstarted", "Amnesiac"),
            EntryEntity(
                id = "song-1",
                kind = EntryKind.SONG.wireValue,
                title = "Everything In Its Right Place",
                creatorsJson = """["Radiohead"]""",
                createdAt = TEST_NOW,
                updatedAt = TEST_NOW,
                hlc = TEST_HLC,
            ),
        )

    private fun fixtureLogs(): List<ConsumptionLogEntity> =
        listOf(
            logEntity("log-fin", "alb-fin", "consumed"),
            logEntity("log-start", "alb-start", "started"),
            logEntity("log-song", "song-1", "consumed"),
        )

    private fun logEntity(id: String, entryId: String, status: String): ConsumptionLogEntity =
        ConsumptionLogEntity(id, entryId, TEST_NOW, status, null, TEST_NOW, TEST_HLC)

    private fun albumEntry(id: String, title: String): EntryEntity =
        EntryEntity(
            id = id,
            kind = EntryKind.ALBUM.wireValue,
            title = title,
            creatorsJson = """["Radiohead"]""",
            createdAt = TEST_NOW,
            updatedAt = TEST_NOW,
            hlc = TEST_HLC,
        )
}
