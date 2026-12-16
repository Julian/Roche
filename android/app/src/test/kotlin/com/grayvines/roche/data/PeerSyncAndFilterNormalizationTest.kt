package com.grayvines.roche.data

import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.data.catalog.WantQueueSort
import com.grayvines.roche.data.catalog.sortItemsByScoreAndTitle
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncBoardDto
import com.grayvines.roche.data.remote.SyncBoardItemDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncFeedSourceDto
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.ranking.EpRankingEngine
import com.grayvines.roche.ui.boards.formatBoardStoryMetadata
import com.grayvines.roche.ui.boards.matchesBoardFilterQuery
import com.grayvines.roche.ui.queue.filterAndSortWantQueueEntries
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private const val SYNC_TS = "2026-06-01T12:00:00Z"
private const val SYNC_HLC = "001780315200000-0000-peer-a"

class PeerSyncAndFilterNormalizationTest {
    @Test
    fun `peer sync normalizes entry, feed, and board fields while respecting editedHlc and paragraph breaks`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val multiParaSummary =
                    "<p>In <i>Nature</i>, we prove \$x < y\$ &amp; &alpha;-synuclein.</p>\n\n" +
                        "Second paragraph with Vec<T> &mdash; details."
                val uneditedEntry =
                    SyncEntryRecordDto(
                        id = "entry-catalog-1",
                        kind = "paper",
                        title = """<span class="j"><em>Nature</em></span> &mdash; Study""",
                        url = "https://example.org/paper/1",
                        summary = multiParaSummary,
                        createdAt = SYNC_TS,
                        updatedAt = SYNC_TS,
                        hlc = SYNC_HLC,
                    )
                val editedEntry =
                    SyncEntryRecordDto(
                        id = "entry-edited-1",
                        kind = "book",
                        title = """Custom <span class="raw">Title</span>""",
                        url = "https://example.org/book/1",
                        summary = multiParaSummary,
                        metadata = buildJsonObject { put("edited_hlc", SYNC_HLC) },
                        createdAt = SYNC_TS,
                        updatedAt = SYNC_TS,
                        hlc = SYNC_HLC,
                    )
                val feedEntry =
                    SyncEntryRecordDto(
                        id = "feed-norm-1",
                        kind = "collection",
                        title = "<i>Nature</i> &amp; Science",
                        url = "https://example.org/rss.xml",
                        createdAt = SYNC_TS,
                        updatedAt = SYNC_TS,
                        hlc = SYNC_HLC,
                        feedSource =
                            SyncFeedSourceDto(
                                feedUrl = "https://example.org/rss.xml",
                                sourceType = "rss",
                                feedTitle = "<b>Nature</b> &mdash; Briefing",
                                hlc = SYNC_HLC,
                            ),
                    )
                val boardDto =
                    SyncBoardDto(
                        id = "board-hn-norm",
                        adapterType = "hacker_news",
                        sourceKey = "top",
                        sourceUrl = "https://news.ycombinator.com/",
                        title = "<i>Hacker</i> &amp; News",
                        snapshotFetchedAt = SYNC_TS,
                        snapshotHlc = SYNC_HLC,
                        createdAt = SYNC_TS,
                        updatedAt = SYNC_TS,
                        hlc = SYNC_HLC,
                        snapshotItems =
                            listOf(
                                SyncBoardItemDto(
                                    externalId = "42",
                                    rank = 1,
                                    title =
                                        """<span class="x"><em>Nature</em></span> H<sub>2</sub>O""",
                                    url = "https://example.org/hn/42",
                                    author = "<b>Ada</b> &amp; Co",
                                    summary = "<p>See <i>Nature</i> &mdash; Vec<T></p>",
                                    fetchedAt = SYNC_TS,
                                )
                            ),
                    )

                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "srv",
                            syncTimestamp = SYNC_TS,
                            entries = listOf(uneditedEntry, editedEntry, feedEntry),
                            boards = listOf(boardDto),
                        ),
                )

                val savedUnedited = checkNotNull(dao.getEntryById("entry-catalog-1"))
                assertEquals("<i>Nature</i> — Study", savedUnedited.title)
                assertEquals(
                    "In Nature, we prove \$x < y\$ & α-synuclein.\n\nSecond paragraph with Vec<T> — details.",
                    savedUnedited.summary,
                )

                val savedEdited = checkNotNull(dao.getEntryById("entry-edited-1"))
                assertEquals("""Custom <span class="raw">Title</span>""", savedEdited.title)
                assertEquals(
                    "In Nature, we prove \$x < y\$ & α-synuclein.\n\nSecond paragraph with Vec<T> — details.",
                    savedEdited.summary,
                )

                val savedFeed =
                    checkNotNull(
                        dao.getAllFeeds().firstOrNull { it.url == "https://example.org/rss.xml" }
                    )
                assertEquals("Nature — Briefing", savedFeed.title)

                val savedBoard = checkNotNull(dao.getBoardBySourceKey("hacker_news", "top"))
                assertEquals("Hacker & News", savedBoard.title)
                val savedBoardItem = dao.getBoardItemsForBoard(savedBoard.id).single()
                assertEquals("<i>Nature</i> H<sub>2</sub>O", savedBoardItem.title)
                assertEquals("Ada & Co", savedBoardItem.author)
                assertEquals("See Nature — Vec<T>", savedBoardItem.summary)
            }
        }

    @Test
    fun `local search and A-Z sorting strip inline HTML and math tags consistently`() {
        val inboxItem =
            InboxEntry(
                id = "in-1",
                feedId = "f-1",
                feedTitle = "<i>Nature</i>",
                title = """H<sub>2</sub>O and ${'$'}o(n \log n)${'$'}""",
                url = "https://example.org/1",
                author = "<b>Ada</b>",
                summary = "Study of <em>synuclein</em>",
                contentText = null,
                contentHtml = null,
                contentType = ContentType.ARTICLE,
                status = ItemStatus.UNREAD,
                isFavorite = false,
                isCachedOffline = false,
                publishedAt = null,
                createdAt = SYNC_TS,
                readProgress = 0.0,
                thumbnailMediaId = null,
                duration = null,
                tags = emptyList(),
            )
        assertTrue(matchesSearchQuery(inboxItem, "h2o"))
        assertTrue(matchesSearchQuery(inboxItem, "o(n log n)"))
        assertTrue(matchesSearchQuery(inboxItem, "nature"))

        val entryAardvark = catalogItem("a", "<i>Aardvark</i>")
        val entryBanana = catalogItem("b", "Banana")
        val entryWater = catalogItem("w", "H<sub>2</sub>O")
        val rankedQueue =
            listOf(
                ranked(entryBanana, rank = 1),
                ranked(entryAardvark, rank = 2),
                ranked(entryWater, rank = 3),
            )
        val filteredWater =
            filterAndSortWantQueueEntries(rankedQueue, WantQueueSort.TITLE_ASC, "h2o", null)
        assertEquals(listOf("w"), filteredWater.map { it.entry.id })

        val sortedQueue =
            filterAndSortWantQueueEntries(rankedQueue, WantQueueSort.TITLE_ASC, "", null)
        assertEquals(listOf("a", "b", "w"), sortedQueue.map { it.entry.id })

        val equalScores =
            mapOf(
                "a" to EpRankingEngine.Score(mean = 1.0, variance = 0.2),
                "b" to EpRankingEngine.Score(mean = 1.0, variance = 0.2),
                "z" to EpRankingEngine.Score(mean = 1.0, variance = 0.2),
            )
        val entryZebra = catalogItem("z", "<i>Zebra</i>")
        val sortedTie =
            sortItemsByScoreAndTitle(
                items = listOf(entryZebra, entryBanana, entryAardvark),
                scores = equalScores,
                idOf = { it.id },
                titleOf = { it.title },
            )
        assertEquals(listOf("a", "b", "z"), sortedTie.map { it.id })

        val boardItem =
            BoardItemView(
                boardId = "b-1",
                externalId = "1",
                rank = 1,
                title = "Liquid H<sub>2</sub>O",
                url = "https://example.org/water",
                discussionUrl = null,
                author = "<i>Ada</i>",
                domain = "example.org",
                publishedAt = null,
                score = 12,
                commentCount = 3,
                summary = "Notes on <b>water</b>",
                selfTextHtml = null,
            )
        assertTrue(matchesBoardFilterQuery(boardItem, "h2o"))
        assertTrue(matchesBoardFilterQuery(boardItem, "ada"))
        assertTrue("by Ada" in formatBoardStoryMetadata(boardItem))
    }

    private fun catalogItem(id: String, title: String): CatalogEntryItem =
        CatalogEntryItem(
            id = id,
            kind = EntryKind.BOOK,
            title = title,
            creators = emptyList(),
            url = null,
            publishedAt = null,
            releaseYear = null,
            summary = null,
            thumbnailUrl = null,
            identifiers = emptyList(),
        )

    private fun ranked(entry: CatalogEntryItem, rank: Int): RankedCatalogEntry =
        RankedCatalogEntry(
            entry = entry,
            rank = rank,
            mean = 0.0,
            variance = 1.0,
            scoreOutOfTen = 5.0,
            tier = null,
        )
}
