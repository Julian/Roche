@file:Suppress("StringLiteralDuplication")

package com.grayvines.roche.data

import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.decodeCreatorsJson
import com.grayvines.roche.core.deterministicBoardId
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardPromoteAction
import com.grayvines.roche.data.boards.BoardPromoteParams
import com.grayvines.roche.data.boards.HackerNewsSection
import com.grayvines.roche.data.boards.promoteBoardItemInTx
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.data.catalog.WantQueueSort
import com.grayvines.roche.data.catalog.computeRankedKindCounts
import com.grayvines.roche.data.catalog.loadCatalogOverviewSnapshot
import com.grayvines.roche.data.catalog.loadCollectionPageFromDao
import com.grayvines.roche.data.feeds.extractWebPageSnapshot
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.DocumentEnrichmentPatch
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.applyDocumentEnrichment
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.queue.buildWantMetaLine
import com.grayvines.roche.ui.queue.filterAndSortWantQueueEntries
import com.grayvines.roche.ui.queue.filterWantQueueEntries
import com.grayvines.roche.ui.queue.sortWantQueueEntries
import java.time.Instant
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private const val SAMPLE_BOARD_TS = "2026-12-05T10:00:00Z"
private const val SAMPLE_HLC = "001795500000000-0000-test"
private const val OLDER_ADDED_TS = "2026-11-01T10:00:00Z"
private const val NEWER_ADDED_TS = "2026-12-05T18:00:00Z"
private const val YEAR_1843 = 1843
private const val YEAR_1999 = 1999
private const val YEAR_2022 = 2022
private const val YEAR_2024 = 2024
private const val RANK_FIRST = 1
private const val RANK_SECOND = 2
private const val RANK_THIRD = 3
private const val SCORE_HIGH = 9.2
private const val SCORE_MID = 6.5
private const val SCORE_LOW = 4.1
private const val SAMPLE_POLL_MINUTES = 30
private const val SAMPLE_BOARD_SCORE = 120
private const val SAMPLE_COMMENT_COUNT = 42
private const val SAMPLE_VARIANCE = 0.25

class BoardAttributionAndQueueSortTest {

    @Test
    fun `finishing uncached HN board item never stores submitter and allows enrichment`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val board = seedHnBoard(dao)
                val hnItem =
                    sampleExternalBoardItem(
                        boardId = board.id,
                        externalId = "41001",
                        url = "https://blog.example.com/notes-on-the-engine",
                        title = "Notes on the Analytical Engine",
                        submitter = "pg",
                    )

                val commit =
                    dao.promoteBoardItemInTx(
                        BoardPromoteParams(
                            board = board,
                            item = hnItem,
                            action = BoardPromoteAction.FINISH,
                        )
                    )
                assertTrue(commit.needsHtmlEnrichment)

                val created = dao.getEntryById(commit.result.entryId)!!
                assertEquals("[]", created.creatorsJson)
                assertEquals(emptyList<String>(), decodeCreatorsJson(created.creatorsJson))
                assertNull(created.publishedAt)
                assertNull(created.releaseYear)

                val enriched =
                    dao.applyDocumentEnrichment(
                        DocumentEnrichmentPatch(
                            entryId = created.id,
                            authors = listOf("Ada Lovelace", "Alan Turing"),
                            publishedAt = "1843-09-01T00:00:00Z",
                            releaseYear = YEAR_1843,
                        )
                    )
                assertTrue(enriched)

                val updated = dao.getEntryById(created.id)!!
                assertEquals(
                    listOf("Ada Lovelace", "Alan Turing"),
                    decodeCreatorsJson(updated.creatorsJson),
                )
                assertEquals("1843-09-01T00:00:00Z", updated.publishedAt)
                assertEquals(YEAR_1843, updated.releaseYear)
            }
        }

    @Test
    fun `promoting with extracted authors and year preserves all authors and ignores submitter`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val board = seedHnBoard(dao)
                val html =
                    listOf(
                            "<html>",
                            "<head>",
                            "<title>Systems Essay</title>",
                            """<meta name="author" content="Ada Lovelace" />""",
                            """<meta name="author" content="Alan Turing" />""",
                            """<meta property="article:published_time" content="1999-05-01T00:00:00Z" />""",
                            "</head>",
                            "<body><article><p>Body content for reader.</p></article></body>",
                            "</html>",
                        )
                        .joinToString("\n")
                val snapshot = extractWebPageSnapshot(html, "https://essays.example.com/systems")
                assertEquals(listOf("Ada Lovelace", "Alan Turing"), snapshot.authors)
                assertEquals(YEAR_1999, snapshot.releaseYear)

                val hnItem =
                    sampleExternalBoardItem(
                        boardId = board.id,
                        externalId = "41002",
                        url = "https://essays.example.com/systems",
                        title = "Systems Essay",
                        submitter = "pg",
                    )
                val commit =
                    dao.promoteBoardItemInTx(
                        BoardPromoteParams(
                            board = board,
                            item = hnItem,
                            action = BoardPromoteAction.FINISH,
                            extractedHtml = snapshot.contentHtml,
                            extractedAuthors = snapshot.authors,
                            extractedPublishedAt = snapshot.publishedAt,
                            extractedReleaseYear = snapshot.releaseYear,
                        )
                    )

                val stored = dao.getEntryById(commit.result.entryId)!!
                assertEquals(
                    listOf("Ada Lovelace", "Alan Turing"),
                    decodeCreatorsJson(stored.creatorsJson),
                )
                assertEquals("1999-05-01T00:00:00Z", stored.publishedAt)
                assertEquals(YEAR_1999, stored.releaseYear)
            }
        }

    @Test
    fun `want queue page and home preview expose addedAt and default to addedAt descending`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val catalog = CatalogStore(dao = dao, writeLock = managed.database.writeLock)
                catalog.ensureSystemSeeded()
                seedTwoWantArticles(managed)
                // Prefer Alpha over Zebra in EP priority so priority order differs from addedAt
                // DESC.
                catalog.recordComparison(
                    ordering = listOf(listOf("entry-alpha"), listOf("entry-zebra")),
                    scopeCollectionId = WANT_TO_READ_COLLECTION_ID,
                )

                val wantSpec = dao.getCollectionSpecById(WANT_TO_READ_COLLECTION_ID)!!
                val page = loadCollectionPageFromDao(dao, wantSpec, epScoreCache = null)
                assertEquals(
                    listOf("Zebra Article", "Alpha Article"),
                    page.entries.map { it.entry.title },
                )
                assertEquals(
                    listOf(NEWER_ADDED_TS, OLDER_ADDED_TS),
                    page.entries.map { it.addedAt },
                )
                assertEquals(
                    listOf("Alpha Article", "Zebra Article"),
                    sortWantQueueEntries(page.entries, WantQueueSort.PRIORITY).map {
                        it.entry.title
                    },
                )

                val overview = loadCatalogOverviewSnapshot(dao)
                assertEquals(
                    listOf("Zebra Article", "Alpha Article"),
                    overview.wantToReadPreview.map { it.entry.title },
                )
                assertEquals(
                    listOf(NEWER_ADDED_TS, OLDER_ADDED_TS),
                    overview.wantToReadPreview.map { it.addedAt },
                )
            }
        }

    @Test
    fun `queue sort helpers order by recently added priority published and title`() {
        val entries = sampleRankedWantEntries()

        assertEquals(
            listOf("entry-zebra", "entry-middle", "entry-alpha"),
            sortWantQueueEntries(entries, WantQueueSort.RECENTLY_ADDED).map { it.entry.id },
        )
        assertEquals(
            listOf("entry-alpha", "entry-middle", "entry-zebra"),
            sortWantQueueEntries(entries, WantQueueSort.PRIORITY).map { it.entry.id },
        )
        assertEquals(
            listOf("entry-alpha", "entry-zebra", "entry-middle"),
            sortWantQueueEntries(entries, WantQueueSort.NEWEST_PUBLISHED).map { it.entry.id },
        )
        assertEquals(
            listOf("entry-alpha", "entry-middle", "entry-zebra"),
            sortWantQueueEntries(entries, WantQueueSort.TITLE_ASC).map { it.entry.id },
        )
    }

    @Test
    fun `queue filter helpers match title creator domain kind and format meta relative time`() {
        val entries = sampleRankedWantEntries()
        assertEquals(
            listOf(EntryKind.ARTICLE to 2, EntryKind.PAPER to 1),
            computeRankedKindCounts(entries),
        )
        assertEquals(
            listOf("entry-zebra"),
            filterWantQueueEntries(entries, query = "lovelace", selectedKind = null).map {
                it.entry.id
            },
        )
        assertEquals(
            listOf("entry-middle"),
            filterWantQueueEntries(entries, query = "arxiv.org", selectedKind = null).map {
                it.entry.id
            },
        )
        assertEquals(
            listOf("entry-alpha"),
            filterAndSortWantQueueEntries(
                    entries = entries,
                    sort = WantQueueSort.TITLE_ASC,
                    query = "alpha",
                    selectedKind = EntryKind.ARTICLE,
                )
                .map { it.entry.id },
        )
        val meta =
            buildWantMetaLine(
                item = entries.first { it.entry.id == "entry-zebra" },
                now = Instant.parse("2026-12-05T20:00:00Z"),
            )
        assertEquals("Ada Lovelace · notes.example.com · Article · 2h ago", meta)
    }

    private suspend fun seedHnBoard(dao: RocheDao): BoardEntity {
        val section = HackerNewsSection.TOP
        val board =
            BoardEntity(
                id =
                    deterministicBoardId(BoardAdapterType.HACKER_NEWS.wireValue, section.sourceKey),
                adapterType = BoardAdapterType.HACKER_NEWS.wireValue,
                sourceKey = section.sourceKey,
                sourceUrl = section.sourceUrl,
                sourceConfigJson = section.sourceConfigJson,
                title = section.defaultTitle,
                orderMode = section.orderMode.wireValue,
                pollInterval = SAMPLE_POLL_MINUTES,
                isActive = true,
                createdAt = SAMPLE_BOARD_TS,
                updatedAt = SAMPLE_BOARD_TS,
                hlc = SAMPLE_HLC,
            )
        dao.upsertBoard(board)
        return board
    }

    private fun sampleExternalBoardItem(
        boardId: String,
        externalId: String,
        url: String,
        title: String,
        submitter: String,
    ): BoardItemView =
        BoardItemView(
            boardId = boardId,
            externalId = externalId,
            rank = 1,
            title = title,
            url = url,
            discussionUrl = "https://news.ycombinator.com/item?id=$externalId",
            author = submitter,
            domain = "example.com",
            publishedAt = SAMPLE_BOARD_TS,
            score = SAMPLE_BOARD_SCORE,
            commentCount = SAMPLE_COMMENT_COUNT,
            summary = null,
            selfTextHtml = null,
            fetchedAt = SAMPLE_BOARD_TS,
        )

    private suspend fun seedTwoWantArticles(managed: ManagedTestDatabase) {
        val alpha =
            EntryEntity(
                id = "entry-alpha",
                kind = EntryKind.ARTICLE.wireValue,
                title = "Alpha Article",
                url = "https://alpha.example.com/post",
                createdAt = OLDER_ADDED_TS,
                updatedAt = OLDER_ADDED_TS,
                hlc = SAMPLE_HLC,
            )
        val zebra =
            EntryEntity(
                id = "entry-zebra",
                kind = EntryKind.ARTICLE.wireValue,
                title = "Zebra Article",
                url = "https://zebra.example.com/post",
                createdAt = NEWER_ADDED_TS,
                updatedAt = NEWER_ADDED_TS,
                hlc = SAMPLE_HLC,
            )
        managed.database.inWriteTx {
            managed.database.catalogEntryDao().upsertEntries(listOf(alpha, zebra))
            managed.database
                .collectionDao()
                .upsertCollectionEntries(
                    listOf(
                        CollectionEntryEntity(
                            collectionId = WANT_TO_READ_COLLECTION_ID,
                            entryId = alpha.id,
                            addedAt = OLDER_ADDED_TS,
                            hlc = SAMPLE_HLC,
                        ),
                        CollectionEntryEntity(
                            collectionId = WANT_TO_READ_COLLECTION_ID,
                            entryId = zebra.id,
                            addedAt = NEWER_ADDED_TS,
                            hlc = SAMPLE_HLC,
                        ),
                    )
                )
        }
    }

    private fun sampleRankedWantEntries(): List<RankedCatalogEntry> =
        listOf(
            rankedWantFixture(
                id = "entry-alpha",
                kind = EntryKind.ARTICLE,
                title = "Alpha Essay",
                creator = "Grace Hopper",
                url = "https://alpha.example.com/essay",
                publishedAt = "2024-08-10T00:00:00Z",
                releaseYear = YEAR_2024,
                rank = RANK_FIRST,
                scoreOutOfTen = SCORE_HIGH,
                addedAt = OLDER_ADDED_TS,
            ),
            rankedWantFixture(
                id = "entry-middle",
                kind = EntryKind.PAPER,
                title = "Middle Paper",
                creator = "Donald Knuth",
                url = "https://arxiv.org/abs/2301.00001",
                publishedAt = null,
                releaseYear = null,
                rank = RANK_SECOND,
                scoreOutOfTen = SCORE_MID,
                addedAt = "2026-11-20T12:00:00Z",
            ),
            rankedWantFixture(
                id = "entry-zebra",
                kind = EntryKind.ARTICLE,
                title = "Zebra Notes",
                creator = "Ada Lovelace",
                url = "https://notes.example.com/zebra",
                publishedAt = null,
                releaseYear = YEAR_2022,
                rank = RANK_THIRD,
                scoreOutOfTen = SCORE_LOW,
                addedAt = NEWER_ADDED_TS,
            ),
        )

    @Suppress("LongParameterList")
    private fun rankedWantFixture(
        id: String,
        kind: EntryKind,
        title: String,
        creator: String,
        url: String,
        publishedAt: String?,
        releaseYear: Int?,
        rank: Int,
        scoreOutOfTen: Double,
        addedAt: String,
    ): RankedCatalogEntry =
        RankedCatalogEntry(
            entry =
                CatalogEntryItem(
                    id = id,
                    kind = kind,
                    title = title,
                    creators = listOf(creator),
                    url = url,
                    publishedAt = publishedAt,
                    releaseYear = releaseYear,
                    summary = null,
                    thumbnailUrl = null,
                    identifiers = emptyList(),
                ),
            rank = rank,
            mean = (RANK_THIRD - rank).toDouble(),
            variance = SAMPLE_VARIANCE,
            scoreOutOfTen = scoreOutOfTen,
            tier = null,
            addedAt = addedAt,
        )
}
