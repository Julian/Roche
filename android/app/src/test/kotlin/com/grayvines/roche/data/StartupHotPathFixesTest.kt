package com.grayvines.roche.data

import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.data.boards.RawBoardTables
import com.grayvines.roche.data.boards.projectBoardsSnapshot
import com.grayvines.roche.data.catalog.CatalogSeeder
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.EpScoreCache
import com.grayvines.roche.data.catalog.UpsertCatalogEntryInput
import com.grayvines.roche.data.catalog.decodeCanonicalOrderings
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.ComparisonEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.MergeRedirectIndex
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class StartupHotPathFixesTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `CatalogSeeder ensureSystemSeeded acquires writeLock zero times on already seeded DB`() =
        runBlocking {
            ManagedTestDatabase().use { managed ->
                val db = managed.database
                val initialSeeder = CatalogSeeder(db.dao(), db.writeLock)
                initialSeeder.ensureSystemSeeded()
                assertEquals(1, initialSeeder.writeLockAcquisitions)

                val coldStartSeeder = CatalogSeeder(db.dao(), db.writeLock)
                val lockHeld = CompletableDeferred<Unit>()
                val releaseLock = CompletableDeferred<Unit>()
                val writerJob =
                    async(Dispatchers.Default) {
                        db.writeLock.withLock {
                            lockHeld.complete(Unit)
                            releaseLock.await()
                        }
                    }
                try {
                    lockHeld.await()
                    withTimeout(2_000L) { coldStartSeeder.ensureSystemSeeded() }
                    assertEquals(
                        0,
                        coldStartSeeder.writeLockAcquisitions,
                        "Already-seeded cold launch must not acquire writeLock",
                    )
                } finally {
                    releaseLock.complete(Unit)
                    writerJob.await()
                }
            }
        }

    @Test
    fun `CatalogSeeder falls back to writeLock when a system collection is missing`() = runTest {
        ManagedTestDatabase().use { managed ->
            val db = managed.database
            val dao = db.dao()
            CatalogSeeder(dao, db.writeLock).ensureSystemSeeded()
            dao.deleteCollectionSpec(STARRED_COLLECTION_ID)

            val repairSeeder = CatalogSeeder(dao, db.writeLock)
            repairSeeder.ensureSystemSeeded()

            assertEquals(1, repairSeeder.writeLockAcquisitions)
            assertEquals("list", dao.getCollectionSpecById(STARRED_COLLECTION_ID)?.role)
        }
    }

    @Test
    fun `Want-to-Read EP scores persist to ep_component_cache across cold restarts`() = runTest {
        ManagedTestDatabase().use { managed ->
            val db = managed.database
            val catalog = CatalogStore(db)
            val idA =
                catalog.wantEntry(
                    UpsertCatalogEntryInput(kind = EntryKind.ARTICLE, title = "WTR A")
                )
            val idB =
                catalog.wantEntry(
                    UpsertCatalogEntryInput(kind = EntryKind.ARTICLE, title = "WTR B")
                )
            catalog.recordComparison(
                ordering = listOf(listOf(idA), listOf(idB)),
                scopeCollectionId = WANT_TO_READ_COLLECTION_ID,
            )

            catalog.getSnapshot()
            assertTrue(
                db.dao().countEpComponentCacheEntries() > 0,
                "Expected Want-to-Read EP component to be persisted in ep_component_cache",
            )

            val coldCache = EpScoreCache(writeLock = db.writeLock)
            coldCache.prewarmLocalFromDao(db.dao(), WANT_TO_READ_COLLECTION_ID)
            assertEquals(
                0,
                coldCache.stats.componentSolves,
                "Cold start should reuse persisted Want-to-Read EP scores without re-solving",
            )
        }
    }

    @Test
    fun `decodeCanonicalOrderings batch FFI matches redirect dedup and filters invalid rows`() {
        val comparisons =
            listOf(
                ComparisonEntity(
                    id = "c1",
                    ts = TEST_TS,
                    orderingJson = """[["a-old","b"],["c"]]""",
                    createdAt = TEST_TS,
                ),
                ComparisonEntity(
                    id = "c2",
                    ts = TEST_TS,
                    orderingJson = """[["a-old"],["a-canon"]]""",
                    createdAt = TEST_TS,
                ),
                ComparisonEntity(
                    id = "c3-dup",
                    ts = TEST_TS,
                    orderingJson = """[["x","x"],["y"]]""",
                    createdAt = TEST_TS,
                ),
                ComparisonEntity(
                    id = "c4-bad",
                    ts = TEST_TS,
                    orderingJson = "not-json",
                    createdAt = TEST_TS,
                ),
            )
        val redirects = MergeRedirectIndex(mapOf("a-old" to "a-canon"))
        val decoded = decodeCanonicalOrderings(comparisons, redirects)
        assertEquals(listOf(listOf(listOf("a-canon", "b"), listOf("c"))), decoded)
    }

    @Test
    fun `BoardSnapshotProjector batch match key lookup links entries without duplicate FFI misses`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                dao.upsertEntry(
                    EntryEntity(
                        id = "entry-linked",
                        kind = "article",
                        title = "Linked Story",
                        url = "https://example.com/story?utm_source=hn",
                        createdAt = TEST_TS,
                        updatedAt = TEST_TS,
                    )
                )
                dao.upsertEntry(
                    EntryEntity(
                        id = "entry-arxiv",
                        kind = "paper",
                        title = "Paper",
                        url = "https://arxiv.org/abs/2501.00001",
                        createdAt = TEST_TS,
                        updatedAt = TEST_TS,
                    )
                )
                dao.insertEntryIdentifierIgnore(
                    EntryIdentifierEntity("arxiv", "2501.00001", "entry-arxiv")
                )
                val board =
                    BoardEntity(
                        id = "board-1",
                        adapterType = "hacker_news",
                        sourceKey = "top",
                        sourceUrl = "https://news.ycombinator.com/",
                        title = "HN Top",
                        createdAt = TEST_TS,
                        updatedAt = TEST_TS,
                    )
                val items =
                    listOf(
                        BoardItemEntity(
                            boardId = "board-1",
                            externalId = "101",
                            rank = 1,
                            title = "Linked Story",
                            url = "https://example.com/story",
                            fetchedAt = TEST_TS,
                            urlMatchKey = null,
                        ),
                        BoardItemEntity(
                            boardId = "board-1",
                            externalId = "102",
                            rank = 2,
                            title = "ArXiv Paper",
                            url = "https://arxiv.org/pdf/2501.00001.pdf",
                            fetchedAt = TEST_TS,
                            urlMatchKey = null,
                        ),
                    )

                val projected =
                    projectBoardsSnapshot(
                        dao = dao,
                        boardTables = RawBoardTables(boards = listOf(board), boardItems = items),
                    )
                val views = projected.boardItems["board-1"].orEmpty()
                assertEquals("entry-linked", views[0].linkedEntryId)
                assertEquals("entry-arxiv", views[1].linkedEntryId)
            }
        }

    @Test
    fun `CatalogOverviewLoader single-pass fallback populates thumbnails across multiple kinds`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val catalog = CatalogStore(managed.database)
                catalog.logEntry(
                    UpsertCatalogEntryInput(
                        kind = EntryKind.BOOK,
                        title = "Book One",
                        thumbnailUrl = "https://img.example.com/book1.jpg",
                    ),
                    ConsumptionStatus.CONSUMED,
                )
                catalog.logEntry(
                    UpsertCatalogEntryInput(
                        kind = EntryKind.MOVIE,
                        title = "Movie One",
                        thumbnailUrl = "https://img.example.com/movie1.jpg",
                    ),
                    ConsumptionStatus.CONSUMED,
                )
                val songId =
                    catalog.logEntry(
                        UpsertCatalogEntryInput(kind = EntryKind.SONG, title = "Track 1"),
                        ConsumptionStatus.STARTED,
                    )
                val albumId =
                    catalog.upsertEntry(
                        UpsertCatalogEntryInput(
                            kind = EntryKind.ALBUM,
                            title = "Album One",
                            thumbnailUrl = "https://img.example.com/album1.jpg",
                        )
                    )
                managed.database
                    .dao()
                    .upsertCollectionEntry(
                        CollectionEntryEntity(
                            collectionId = albumId,
                            entryId = songId,
                            addedAt = TEST_TS,
                        )
                    )

                val snap = catalog.getSnapshot()
                val bookThumbs =
                    snap.lists
                        .first { it.slug == "books" }
                        .previewThumbnails
                        .map { it.thumbnailUrl }
                val movieThumbs =
                    snap.lists
                        .first { it.slug == "movies" }
                        .previewThumbnails
                        .map {
                            it.thumbnailUrl
                        }
                val albumThumbs =
                    snap.lists
                        .first { it.slug == "albums" }
                        .previewThumbnails
                        .map {
                            it.thumbnailUrl
                        }
                assertEquals(listOf("https://img.example.com/book1.jpg"), bookThumbs)
                assertEquals(listOf("https://img.example.com/movie1.jpg"), movieThumbs)
                assertEquals(listOf("https://img.example.com/album1.jpg"), albumThumbs)
            }
        }

    private companion object {
        private const val TEST_TS = "2026-12-01T00:00:00Z"
    }
}
