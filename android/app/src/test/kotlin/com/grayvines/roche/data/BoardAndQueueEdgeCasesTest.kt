@file:Suppress("StringLiteralDuplication")

package com.grayvines.roche.data

import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.decodeCreatorsJson
import com.grayvines.roche.core.deterministicBoardId
import com.grayvines.roche.core.encodeCreatorsJson
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardPromoteAction
import com.grayvines.roche.data.boards.BoardPromoteParams
import com.grayvines.roche.data.boards.HackerNewsSection
import com.grayvines.roche.data.boards.promoteBoardItemInTx
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.SMALL_COLLECTION_IN_MEMORY_LIMIT
import com.grayvines.roche.data.catalog.loadCollectionPageFromDao
import com.grayvines.roche.data.feeds.enrichWantToReadItemOnDevice
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.DocumentEnrichmentPatch
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.applyDocumentEnrichment
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import java.time.Instant
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private const val LARGE_WANT_COUNT = 505
private const val LARGE_PAGE_LIMIT = 50
private const val SECONDS_PER_MINUTE = 60L
private const val SAMPLE_POLL_MINUTES = 30
private const val SAMPLE_BOARD_SCORE = 95
private const val SAMPLE_COMMENT_COUNT = 28
private const val SAMPLE_HLC = "001795500000000-0000-test"
private const val SAMPLE_BOARD_TS = "2026-11-15T08:00:00Z"
private const val YEAR_1981 = 1981
private const val YEAR_2023 = 2023
private const val YEAR_2024 = 2024
private const val YEAR_2025 = 2025
private const val YEAR_2026 = 2026
private const val HTTP_OK = 200

class BoardAndQueueEdgeCasesTest {

    @Test
    fun `large want queue above in-memory limit returns addedAt DESC with addedAt populated`() =
        runTest {
            assertTrue(LARGE_WANT_COUNT > SMALL_COLLECTION_IN_MEMORY_LIMIT)
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val catalog = CatalogStore(dao = dao, writeLock = managed.database.writeLock)
                catalog.ensureSystemSeeded()
                val baseTime = Instant.parse("2026-01-01T00:00:00Z")
                val entries = ArrayList<EntryEntity>(LARGE_WANT_COUNT)
                val memberships = ArrayList<CollectionEntryEntity>(LARGE_WANT_COUNT)
                for (index in 0 until LARGE_WANT_COUNT) {
                    val ts = baseTime.plusSeconds(index * SECONDS_PER_MINUTE).toString()
                    val id = "want-large-%04d".format(index)
                    entries.add(
                        EntryEntity(
                            id = id,
                            kind = EntryKind.ARTICLE.wireValue,
                            title = "Large Queue Item $index",
                            url = "https://queue.example.com/$index",
                            createdAt = ts,
                            updatedAt = ts,
                            hlc = SAMPLE_HLC,
                        )
                    )
                    memberships.add(
                        CollectionEntryEntity(
                            collectionId = WANT_TO_READ_COLLECTION_ID,
                            entryId = id,
                            addedAt = ts,
                            hlc = SAMPLE_HLC,
                        )
                    )
                }
                managed.database.inWriteTx {
                    managed.database.catalogEntryDao().upsertEntries(entries)
                    managed.database.collectionDao().upsertCollectionEntries(memberships)
                }

                val wantSpec = dao.getCollectionSpecById(WANT_TO_READ_COLLECTION_ID)!!
                val page =
                    loadCollectionPageFromDao(
                        dao = dao,
                        spec = wantSpec,
                        epScoreCache = null,
                        limit = LARGE_PAGE_LIMIT,
                        offset = 0,
                    )

                assertEquals(LARGE_WANT_COUNT, page.totalCount)
                assertEquals(LARGE_PAGE_LIMIT, page.entries.size)
                assertTrue(page.hasMore)
                assertEquals("want-large-0504", page.entries.first().entry.id)
                assertEquals("want-large-0455", page.entries.last().entry.id)
                assertTrue(page.entries.all { !it.addedAt.isNullOrBlank() })
                assertTrue(
                    page.entries.zipWithNext().all { (newer, older) ->
                        newer.addedAt.orEmpty() > older.addedAt.orEmpty()
                    }
                )
            }
        }

    @Test
    fun `self-post promotion retains publishedAt and releaseYear with empty creators`() = runTest {
        ManagedTestDatabase().use { managed ->
            val dao = managed.database.dao()
            val board = seedHnBoard(dao)
            val selfUrl = "https://news.ycombinator.com/item?id=42001"
            val selfPost =
                BoardItemView(
                    boardId = board.id,
                    externalId = "42001",
                    rank = 1,
                    title = "Ask HN: Best systems papers?",
                    url = selfUrl,
                    discussionUrl = selfUrl,
                    author = "pg",
                    domain = "news.ycombinator.com",
                    publishedAt = SAMPLE_BOARD_TS,
                    score = SAMPLE_BOARD_SCORE,
                    commentCount = SAMPLE_COMMENT_COUNT,
                    summary = "Looking for classic systems papers.",
                    selfTextHtml = "<p>Looking for classic systems papers.</p>",
                    fetchedAt = SAMPLE_BOARD_TS,
                )
            assertTrue(selfPost.isSelfPost)

            val commit =
                dao.promoteBoardItemInTx(
                    BoardPromoteParams(
                        board = board,
                        item = selfPost,
                        action = BoardPromoteAction.FINISH,
                    )
                )

            assertFalse(commit.needsHtmlEnrichment)
            val created = dao.getEntryById(commit.result.entryId)!!
            assertEquals("[]", created.creatorsJson)
            assertEquals(SAMPLE_BOARD_TS, created.publishedAt)
            assertEquals(YEAR_2026, created.releaseYear)
        }
    }

    @Test
    fun `uncached pdf and arxiv finishes request enrichment and preserve finished state`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val board = seedHnBoard(dao)
                verifyUncachedFinishPreservesState(
                    dao = dao,
                    board = board,
                    externalId = "43001",
                    url = "https://docs.example.com/whitepaper.pdf",
                    patch =
                        DocumentEnrichmentPatch(
                            entryId = "",
                            authors = listOf("Leslie Lamport"),
                            publishedAt = "2023-04-01T00:00:00Z",
                            releaseYear = YEAR_2023,
                        ),
                    expectedAuthors = listOf("Leslie Lamport"),
                    expectedYear = YEAR_2023,
                )
                verifyUncachedFinishPreservesState(
                    dao = dao,
                    board = board,
                    externalId = "43002",
                    url = "https://arxiv.org/pdf/2401.12345v1.pdf",
                    patch =
                        DocumentEnrichmentPatch(
                            entryId = "",
                            authors = listOf("Grace Hopper", "Barbara Liskov"),
                            publishedAt = "2024-01-22T00:00:00Z",
                            releaseYear = YEAR_2024,
                        ),
                    expectedAuthors = listOf("Grace Hopper", "Barbara Liskov"),
                    expectedYear = YEAR_2024,
                )
            }
        }

    @Test
    fun `uncached video finish enriches metadata without html and preserves finished state`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val board = seedHnBoard(dao)
                val videoUrl = "https://www.youtube.com/watch?v=abc123XYZ89"
                val commit =
                    dao.promoteBoardItemInTx(
                        BoardPromoteParams(
                            board = board,
                            item =
                                sampleExternalItem(board.id, "43003", videoUrl, "Linear Algebra"),
                            action = BoardPromoteAction.FINISH,
                        )
                    )
                assertTrue(commit.needsHtmlEnrichment)
                val beforeState = dao.getEntryStateById(commit.result.entryId)!!
                val beforeLogs = dao.getConsumptionLogsForEntry(commit.result.entryId)
                assertNotNull(beforeState.readAt)
                assertEquals(1.0, beforeState.progress)
                assertEquals(1, beforeLogs.size)
                assertEquals(ConsumptionStatus.CONSUMED.wireValue, beforeLogs.single().status)

                val fetcher =
                    PublicWebFetcher(
                        HttpTransport {
                            HttpResponse(statusCode = HTTP_OK, body = sampleVideoWatchHtml())
                        }
                    )

                val enriched =
                    enrichWantToReadItemOnDevice(
                        dao = dao,
                        publicWebFetcher = fetcher,
                        itemId = commit.result.entryId,
                        url = videoUrl,
                        hasUserTitleOverride = true,
                        writeLock = managed.database.writeLock,
                    )
                assertTrue(enriched)

                val updated = dao.getEntryById(commit.result.entryId)!!
                assertEquals(listOf("3Blue1Brown"), decodeCreatorsJson(updated.creatorsJson))
                assertEquals(YEAR_2024, updated.releaseYear)
                assertNotNull(updated.publishedAt)
                assertEquals(
                    "https://i.ytimg.com/vi/abc123XYZ89/hqdefault.jpg",
                    updated.thumbnailUrl,
                )
                assertNull(dao.getEntryContentById(commit.result.entryId)?.contentHtml)

                val afterState = dao.getEntryStateById(commit.result.entryId)!!
                val afterLogs = dao.getConsumptionLogsForEntry(commit.result.entryId)
                assertEquals(beforeState.readAt, afterState.readAt)
                assertEquals(1.0, afterState.progress)
                assertEquals(beforeLogs.map { it.id }, afterLogs.map { it.id })
            }
        }

    @Test
    fun `existing entry promotion backfills empty creators and year with case-insensitive dedup`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val board = seedHnBoard(dao)
                val backfillUrl = "https://blog.example.com/backfill"
                val firstCommit =
                    dao.promoteBoardItemInTx(
                        BoardPromoteParams(
                            board = board,
                            item = sampleExternalItem(board.id, "44001", backfillUrl, "Backfill"),
                            action = BoardPromoteAction.QUEUE,
                        )
                    )
                val seeded = dao.getEntryById(firstCommit.result.entryId)!!
                dao.upsertEntry(
                    seeded.copy(
                        creatorsJson = "[]",
                        publishedAt = "2024-03-10T00:00:00Z",
                        releaseYear = null,
                    )
                )

                val backfillCommit =
                    dao.promoteBoardItemInTx(
                        BoardPromoteParams(
                            board = board,
                            item = sampleExternalItem(board.id, "44001", backfillUrl, "Backfill"),
                            action = BoardPromoteAction.FINISH,
                            extractedAuthors =
                                listOf("Ada Lovelace", "ada lovelace", "Alan Turing"),
                        )
                    )
                assertTrue(backfillCommit.result.wasExistingEntry)
                val backfilled = dao.getEntryById(firstCommit.result.entryId)!!
                assertEquals(
                    listOf("Ada Lovelace", "Alan Turing"),
                    decodeCreatorsJson(backfilled.creatorsJson),
                )
                assertEquals(YEAR_2024, backfilled.releaseYear)
            }
        }

    @Test
    fun `existing entry promotion does not clobber existing authors or year`() = runTest {
        ManagedTestDatabase().use { managed ->
            val dao = managed.database.dao()
            val board = seedHnBoard(dao)
            val preserveUrl = "https://blog.example.com/preserve"
            val initialCommit =
                dao.promoteBoardItemInTx(
                    BoardPromoteParams(
                        board = board,
                        item = sampleExternalItem(board.id, "44002", preserveUrl, "Preserve"),
                        action = BoardPromoteAction.QUEUE,
                    )
                )
            val existingAuthored = dao.getEntryById(initialCommit.result.entryId)!!
            dao.upsertEntry(
                existingAuthored.copy(
                    creatorsJson = encodeCreatorsJson(listOf("Grace Hopper")),
                    releaseYear = YEAR_1981,
                )
            )

            dao.promoteBoardItemInTx(
                BoardPromoteParams(
                    board = board,
                    item = sampleExternalItem(board.id, "44002", preserveUrl, "Preserve"),
                    action = BoardPromoteAction.FINISH,
                    extractedAuthors = listOf("Different Author"),
                    extractedReleaseYear = YEAR_2025,
                )
            )
            val preserved = dao.getEntryById(initialCommit.result.entryId)!!
            assertEquals(listOf("Grace Hopper"), decodeCreatorsJson(preserved.creatorsJson))
            assertEquals(YEAR_1981, preserved.releaseYear)
        }
    }

    @Test
    fun `finishing legacy entry polluted with board submitter scrubs submitter username`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val board = seedHnBoard(dao)
                val legacyUrl = "https://www.anthropic.com/news/joint-statement-cryptography"
                val hnItem =
                    sampleExternalItem(board.id, "50775641", legacyUrl, "Joint statement")
                        .copy(author = "aghuang")
                val initialCommit =
                    dao.promoteBoardItemInTx(
                        BoardPromoteParams(
                            board = board,
                            item = hnItem,
                            action = BoardPromoteAction.QUEUE,
                        )
                    )
                val legacy = dao.getEntryById(initialCommit.result.entryId)!!
                dao.upsertEntry(legacy.copy(creatorsJson = encodeCreatorsJson(listOf("aghuang"))))

                dao.promoteBoardItemInTx(
                    BoardPromoteParams(
                        board = board,
                        item = hnItem,
                        action = BoardPromoteAction.FINISH,
                    )
                )
                val cleaned = dao.getEntryById(initialCommit.result.entryId)!!
                assertTrue(decodeCreatorsJson(cleaned.creatorsJson).isEmpty())
            }
        }

    private fun sampleVideoWatchHtml(): String =
        listOf(
                "<html><head>",
                """<meta property="og:title" content="Essence of Linear Algebra" />""",
                """<meta property="og:description" content="Visual intuition for matrices." />""",
                """<meta property="og:image" content="https://i.ytimg.com/vi/abc123XYZ89/hqdefault.jpg" />""",
                """<meta itemprop="datePublished" content="2024-06-15" />""",
                "</head><body>",
                """<span itemprop="author"><link itemprop="name" content="3Blue1Brown" /></span>""",
                "<article><p>Should not be stored as reader HTML</p></article>",
                "</body></html>",
            )
            .joinToString("\n")

    @Suppress("LongParameterList")
    private suspend fun verifyUncachedFinishPreservesState(
        dao: RocheDao,
        board: BoardEntity,
        externalId: String,
        url: String,
        patch: DocumentEnrichmentPatch,
        expectedAuthors: List<String>,
        expectedYear: Int,
    ) {
        val commit =
            dao.promoteBoardItemInTx(
                BoardPromoteParams(
                    board = board,
                    item = sampleExternalItem(board.id, externalId, url, "Paper $externalId"),
                    action = BoardPromoteAction.FINISH,
                )
            )
        assertTrue(commit.needsHtmlEnrichment)
        val beforeState = dao.getEntryStateById(commit.result.entryId)!!
        val beforeLogs = dao.getConsumptionLogsForEntry(commit.result.entryId)
        assertNotNull(beforeState.readAt)
        assertEquals(1.0, beforeState.progress)
        assertEquals(1, beforeLogs.size)

        assertTrue(dao.applyDocumentEnrichment(patch.copy(entryId = commit.result.entryId)))

        val updated = dao.getEntryById(commit.result.entryId)!!
        assertEquals(expectedAuthors, decodeCreatorsJson(updated.creatorsJson))
        assertEquals(expectedYear, updated.releaseYear)
        val afterState = dao.getEntryStateById(commit.result.entryId)!!
        val afterLogs = dao.getConsumptionLogsForEntry(commit.result.entryId)
        assertEquals(beforeState.readAt, afterState.readAt)
        assertEquals(1.0, afterState.progress)
        assertEquals(beforeLogs.map { it.id }, afterLogs.map { it.id })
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

    private fun sampleExternalItem(
        boardId: String,
        externalId: String,
        url: String,
        title: String,
    ): BoardItemView =
        BoardItemView(
            boardId = boardId,
            externalId = externalId,
            rank = 1,
            title = title,
            url = url,
            discussionUrl = "https://news.ycombinator.com/item?id=$externalId",
            author = "submitter",
            domain = "example.com",
            publishedAt = SAMPLE_BOARD_TS,
            score = SAMPLE_BOARD_SCORE,
            commentCount = SAMPLE_COMMENT_COUNT,
            summary = null,
            selfTextHtml = null,
            fetchedAt = SAMPLE_BOARD_TS,
        )
}
