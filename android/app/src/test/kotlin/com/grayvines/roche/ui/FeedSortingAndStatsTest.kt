package com.grayvines.roche.ui

import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.buildSnapshot
import com.grayvines.roche.data.loadFeedsAndTagsDomainData
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.ui.feeds.FeedSortOrder
import com.grayvines.roche.ui.feeds.FeedStatusFilter
import com.grayvines.roche.ui.feeds.FeedTypeFilter
import com.grayvines.roche.ui.feeds.filterAndSortFeeds
import com.grayvines.roche.ui.feeds.formatFeedRowSubtitle
import com.grayvines.roche.ui.feeds.sortFeeds
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class FeedSortingAndStatsTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `filterAndSortFeeds defaults to MOST_CONSUMED with entryCount and alpha tie-breakers`() {
        val feeds =
            listOf(
                sampleFeed("zero", "alpha zero", consumedCount = 0, entryCount = 0),
                sampleFeed("tie-b", "beta tie", consumedCount = 4, entryCount = 12),
                sampleFeed("tie-a", "Alpha Tie", consumedCount = 4, entryCount = 12),
                sampleFeed("few", "Aardvark Few", consumedCount = 4, entryCount = 5),
                sampleFeed("top", "Zebra Top", consumedCount = 10, entryCount = 10),
            )

        val sorted =
            filterAndSortFeeds(
                activeFeeds = feeds,
                archivedFeeds = emptyList(),
                statusFilter = FeedStatusFilter.ALL,
                typeFilter = FeedTypeFilter.ALL,
            )

        assertEquals(listOf("top", "tie-a", "tie-b", "few", "zero"), sorted.map(FeedItem::id))
    }

    @Test
    fun `sortFeeds supports MOST_ENTRIES ALPHABETICAL and UNREAD_FIRST tie-breakers`() {
        val feeds =
            listOf(
                sampleFeed("a", "Alpha", unreadCount = 3, consumedCount = 1, entryCount = 20),
                sampleFeed("b", "beta", unreadCount = 3, consumedCount = 5, entryCount = 20),
                sampleFeed("c", "Charlie", unreadCount = 8, consumedCount = 0, entryCount = 50),
                sampleFeed("d", "Delta", unreadCount = 0, consumedCount = 9, entryCount = 10),
            )

        assertEquals(
            listOf("c", "b", "a", "d"),
            sortFeeds(feeds, FeedSortOrder.MOST_ENTRIES).map(FeedItem::id),
        )
        assertEquals(
            listOf("a", "b", "c", "d"),
            sortFeeds(feeds, FeedSortOrder.ALPHABETICAL).map(FeedItem::id),
        )
        assertEquals(
            listOf("c", "b", "a", "d"),
            sortFeeds(feeds, FeedSortOrder.UNREAD_FIRST).map(FeedItem::id),
        )
    }

    @Test
    fun `RECENTLY_UPDATED orders by ISO instant desc nulls last with lastPolled and alpha tie-breakers`() {
        val feeds =
            listOf(
                sampleFeed("none-b", "Beta Never", latestEntryAt = null, lastPolled = null),
                sampleFeed("none-a", "Alpha Never", latestEntryAt = null, lastPolled = null),
                sampleFeed(
                    "polled-only",
                    "Polled Only",
                    latestEntryAt = null,
                    lastPolled = "2026-05-01T12:00:00Z",
                ),
                sampleFeed(
                    "malformed",
                    "Malformed Date",
                    latestEntryAt = "not-a-timestamp",
                    lastPolled = "2026-04-01T12:00:00Z",
                ),
                sampleFeed(
                    "older-offset",
                    "Older Offset",
                    latestEntryAt = "2026-05-02T13:30:00+02:00",
                ),
                sampleFeed("newer-utc", "Newer UTC", latestEntryAt = "2026-05-02T12:00:00Z"),
                sampleFeed(
                    "same-ts-poll-old",
                    "Same TS Old Poll",
                    latestEntryAt = "2026-05-02T12:00:00Z",
                    lastPolled = "2026-05-02T12:05:00Z",
                ),
                sampleFeed(
                    "same-ts-poll-new",
                    "Same TS New Poll",
                    latestEntryAt = "2026-05-02T12:00:00Z",
                    lastPolled = "2026-05-02T12:30:00Z",
                ),
            )

        assertEquals(
            listOf(
                "same-ts-poll-new",
                "same-ts-poll-old",
                "newer-utc",
                "older-offset",
                "polled-only",
                "malformed",
                "none-a",
                "none-b",
            ),
            sortFeeds(feeds, FeedSortOrder.RECENTLY_UPDATED).map(FeedItem::id),
        )
    }

    @Test
    fun `filterAndSortFeeds keeps active feeds above archived and sorts each group`() {
        val active =
            listOf(
                sampleFeed("act-low", "Active Low", consumedCount = 1, entryCount = 4),
                sampleFeed("act-high", "Active High", consumedCount = 7, entryCount = 9),
            )
        val archived =
            listOf(
                sampleFeed(
                    "arc-low",
                    "Archived Low",
                    consumedCount = 2,
                    entryCount = 5,
                    isActive = false,
                ),
                sampleFeed(
                    "arc-high",
                    "Archived High",
                    consumedCount = 50,
                    entryCount = 80,
                    isActive = false,
                ),
            )

        val sorted =
            filterAndSortFeeds(
                activeFeeds = active,
                archivedFeeds = archived,
                statusFilter = FeedStatusFilter.ALL,
                typeFilter = FeedTypeFilter.ALL,
                sortOrder = FeedSortOrder.MOST_CONSUMED,
                showArchived = true,
            )

        assertEquals(
            listOf("act-high", "act-low", "arc-high", "arc-low"),
            sorted.map(FeedItem::id),
        )
    }

    @Test
    fun `formatFeedRowSubtitle omits zero stats and formats non-zero stats cleanly`() {
        val emptyStats = sampleFeed("f1", "arXiv", url = "https://arxiv.org/rss", unreadCount = 3)
        assertEquals("arxiv.org", formatFeedRowSubtitle(emptyStats, includeUnread = false))
        assertEquals("arxiv.org · 3 new", formatFeedRowSubtitle(emptyStats, includeUnread = true))

        val entriesOnly = emptyStats.copy(entryCount = 1)
        assertEquals("arxiv.org · 1 entry", formatFeedRowSubtitle(entriesOnly))

        val populated = emptyStats.copy(consumedCount = 12, entryCount = 1250)
        assertEquals(
            "arxiv.org · 12 consumed · 1,250 entries",
            formatFeedRowSubtitle(populated, includeUnread = false),
        )
        assertEquals(
            "arxiv.org · 3 new · 12 consumed · 1,250 entries",
            formatFeedRowSubtitle(populated, includeUnread = true),
        )
    }

    @Test
    fun `buildSnapshot hydrates consumedCount entryCount and latestEntryAt accurately`() {
        val feeds =
            listOf(
                FeedRow(id = "f1", title = "Feed 1", url = "https://f1.example/rss"),
                FeedRow(id = "f-empty", title = "Empty Feed", url = "https://empty.example/rss"),
            )
        val rows =
            listOf(
                sampleInboxRow(
                    id = "i1",
                    feedId = "f1",
                    status = "archived",
                    inboxState = "dismissed",
                    isFinished = true,
                    publishedAt = "2026-04-01T10:00:00Z",
                    createdAt = "2026-04-01T10:00:00Z",
                ),
                sampleInboxRow(
                    id = "i2",
                    feedId = "f1",
                    status = "archived",
                    inboxState = "dismissed",
                    isFinished = false,
                    publishedAt = "2026-04-03T10:00:00Z",
                    createdAt = "2026-04-02T10:00:00Z",
                ),
                sampleInboxRow(
                    id = "i3",
                    feedId = "f1",
                    status = "unread",
                    inboxState = "unread",
                    isFinished = false,
                    publishedAt = null,
                    createdAt = "2026-04-05T08:00:00Z",
                ),
            )

        val snapshot =
            buildSnapshot(
                items = rows,
                feeds = feeds,
                tags = emptyList(),
                itemTags = emptyList(),
            )
        val f1 = snapshot.feeds.first { it.id == "f1" }
        val fEmpty = snapshot.feeds.first { it.id == "f-empty" }

        assertEquals(1, f1.unreadCount)
        assertEquals(1, f1.consumedCount)
        assertEquals(3, f1.entryCount)
        assertEquals("2026-04-05T08:00:00Z", f1.latestEntryAt)

        assertEquals(0, fEmpty.unreadCount)
        assertEquals(0, fEmpty.consumedCount)
        assertEquals(0, fEmpty.entryCount)
        assertNull(fEmpty.latestEntryAt)
    }

    @Test
    fun `getFeedStats and loadFeedsAndTagsDomainData count distinct consumed live entries accurately`() =
        runTest {
            val env = TestRocheEnv(tempDir, "feed_stats_test.preferences_pb")
            try {
                val dao = env.database.dao()
                dao.upsertFeed(
                    FeedRow(id = "feed-a", title = "Feed A", url = "https://a.example/rss")
                )
                dao.upsertFeed(
                    FeedRow(id = "feed-b", title = "Feed B", url = "https://b.example/rss")
                )

                seedFeedEntry(
                    dao = dao,
                    feedId = "feed-a",
                    entryId = "e-consumed-twice",
                    publishedAt = "2026-04-01T10:00:00Z",
                    createdAt = "2026-04-01T10:00:00Z",
                    inboxState = "dismissed",
                    addedAt = "2026-04-01T10:00:00Z",
                )
                seedFeedEntry(
                    dao = dao,
                    feedId = "feed-a",
                    entryId = "e-dismissed",
                    publishedAt = "2026-04-02T10:00:00Z",
                    createdAt = "2026-04-02T10:00:00Z",
                    inboxState = "dismissed",
                    addedAt = "2026-04-02T10:00:00Z",
                )
                seedFeedEntry(
                    dao = dao,
                    feedId = "feed-a",
                    entryId = "e-unread",
                    publishedAt = null,
                    createdAt = "2026-04-04T15:30:00.500Z",
                    inboxState = "unread",
                    addedAt = "2026-04-04T15:30:00.500Z",
                )
                seedFeedEntry(
                    dao = dao,
                    feedId = "feed-a",
                    entryId = "e-deleted",
                    publishedAt = "2026-04-20T00:00:00Z",
                    createdAt = "2026-04-20T00:00:00Z",
                    inboxState = "deleted",
                    addedAt = "2026-04-20T00:00:00Z",
                )
                seedFeedEntry(
                    dao = dao,
                    feedId = "feed-a",
                    entryId = "e-merged",
                    publishedAt = "2026-04-25T00:00:00Z",
                    createdAt = "2026-04-25T00:00:00Z",
                    inboxState = "unread",
                    addedAt = "2026-04-25T00:00:00Z",
                    mergedIntoId = "e-consumed-twice",
                )

                // Two consumed logs on the same entry must count once; started/deleted must not.
                dao.upsertConsumptionLogs(
                    listOf(
                        ConsumptionLogEntity(
                            id = "log-1",
                            entryId = "e-consumed-twice",
                            ts = "2026-04-01T12:00:00Z",
                            status = "consumed",
                            createdAt = "2026-04-01T12:00:00Z",
                        ),
                        ConsumptionLogEntity(
                            id = "log-2",
                            entryId = "e-consumed-twice",
                            ts = "2026-04-02T12:00:00Z",
                            status = "consumed",
                            createdAt = "2026-04-02T12:00:00Z",
                        ),
                        ConsumptionLogEntity(
                            id = "log-3",
                            entryId = "e-dismissed",
                            ts = "2026-04-02T13:00:00Z",
                            status = "started",
                            createdAt = "2026-04-02T13:00:00Z",
                        ),
                        ConsumptionLogEntity(
                            id = "log-4",
                            entryId = "e-deleted",
                            ts = "2026-04-20T01:00:00Z",
                            status = "consumed",
                            createdAt = "2026-04-20T01:00:00Z",
                        ),
                    )
                )

                val domain = loadFeedsAndTagsDomainData(dao)
                val feedA = domain.feeds.first { it.id == "feed-a" }
                val feedB = domain.feeds.first { it.id == "feed-b" }

                assertEquals(1, feedA.unreadCount)
                assertEquals(1, feedA.consumedCount)
                assertEquals(3, feedA.entryCount)
                assertEquals("2026-04-04T15:30:00.500Z", feedA.latestEntryAt)

                assertEquals(0, feedB.unreadCount)
                assertEquals(0, feedB.consumedCount)
                assertEquals(0, feedB.entryCount)
                assertNull(feedB.latestEntryAt)
            } finally {
                env.close()
            }
        }

    @Test
    fun `buildSnapshot ignores blank and malformed publishedAt without poisoning latestEntryAt`() {
        val feeds = listOf(FeedRow(id = "f1", title = "Feed 1", url = "https://f1.example/rss"))
        val rows =
            listOf(
                sampleInboxRow(
                    id = "i-valid",
                    feedId = "f1",
                    status = "unread",
                    inboxState = "unread",
                    isFinished = false,
                    publishedAt = "2026-04-05T10:00:00Z",
                    createdAt = "2026-04-01T00:00:00Z",
                ),
                sampleInboxRow(
                    id = "i-malformed-pub",
                    feedId = "f1",
                    status = "unread",
                    inboxState = "unread",
                    isFinished = false,
                    publishedAt = "not-a-date",
                    createdAt = "2026-04-08T12:00:00Z",
                ),
                sampleInboxRow(
                    id = "i-blank-pub",
                    feedId = "f1",
                    status = "unread",
                    inboxState = "unread",
                    isFinished = false,
                    publishedAt = "   ",
                    createdAt = "2026-04-02T00:00:00Z",
                ),
                sampleInboxRow(
                    id = "i-both-invalid",
                    feedId = "f1",
                    status = "unread",
                    inboxState = "unread",
                    isFinished = false,
                    publishedAt = "Wed, bad date",
                    createdAt = "also-not-a-date",
                ),
            )

        val snapshot =
            buildSnapshot(
                items = rows,
                feeds = feeds,
                tags = emptyList(),
                itemTags = emptyList(),
            )
        val f1 = snapshot.feeds.first { it.id == "f1" }

        assertEquals(4, f1.entryCount)
        assertEquals("2026-04-08T12:00:00Z", f1.latestEntryAt)
    }

    @Test
    fun `getFeedStats ignores blank and malformed publishedAt and falls back to createdAt`() =
        runTest {
            val env = TestRocheEnv(tempDir, "feed_stats_malformed_dates.preferences_pb")
            try {
                val dao = env.database.dao()
                dao.upsertFeed(
                    FeedRow(id = "feed-m", title = "Malformed", url = "https://m.example/rss")
                )

                seedFeedEntry(
                    dao = dao,
                    feedId = "feed-m",
                    entryId = "e-valid",
                    publishedAt = "2026-04-05T10:00:00Z",
                    createdAt = "2026-04-01T00:00:00Z",
                    inboxState = "unread",
                    addedAt = "2026-04-01T00:00:00Z",
                )
                seedFeedEntry(
                    dao = dao,
                    feedId = "feed-m",
                    entryId = "e-empty-pub",
                    publishedAt = "",
                    createdAt = "2026-04-02T00:00:00Z",
                    inboxState = "unread",
                    addedAt = "2026-04-02T00:00:00Z",
                )
                seedFeedEntry(
                    dao = dao,
                    feedId = "feed-m",
                    entryId = "e-malformed-pub",
                    publishedAt = "not-a-date",
                    createdAt = "2026-04-09T14:15:00Z",
                    inboxState = "unread",
                    addedAt = "2026-04-09T14:15:00Z",
                )
                seedFeedEntry(
                    dao = dao,
                    feedId = "feed-m",
                    entryId = "e-both-malformed",
                    publishedAt = "Wed, bad date",
                    createdAt = "still-not-a-date",
                    inboxState = "unread",
                    addedAt = "2026-04-10T00:00:00Z",
                )

                val stats = dao.getFeedStats().single { it.id == "feed-m" }
                assertEquals(4, stats.entryCount)
                assertEquals("2026-04-09T14:15:00.000Z", stats.latestEntryAt)
            } finally {
                env.close()
            }
        }

    private suspend fun seedFeedEntry(
        dao: RocheDao,
        feedId: String,
        entryId: String,
        publishedAt: String?,
        createdAt: String,
        inboxState: String,
        addedAt: String,
        mergedIntoId: String? = null,
    ) {
        dao.upsertEntry(
            EntryEntity(
                id = entryId,
                kind = "article",
                title = "Title $entryId",
                url = "https://a.example/$entryId",
                publishedAt = publishedAt,
                mergedIntoId = mergedIntoId,
                createdAt = createdAt,
                updatedAt = createdAt,
            )
        )
        dao.upsertEntryContent(EntryContentEntity(entryId = entryId, contentType = "article"))
        dao.upsertEntryState(
            EntryStateEntity(
                entryId = entryId,
                inboxState = inboxState,
                updatedAt = createdAt,
            )
        )
        dao.upsertCollectionEntry(
            CollectionEntryEntity(collectionId = feedId, entryId = entryId, addedAt = addedAt)
        )
    }

    private fun sampleFeed(
        id: String,
        title: String,
        url: String = "https://example.org/$id.xml",
        unreadCount: Int = 0,
        consumedCount: Int = 0,
        entryCount: Int = 0,
        latestEntryAt: String? = null,
        lastPolled: String? = null,
        isActive: Boolean = true,
    ): FeedItem =
        FeedItem(
            id = id,
            title = title,
            url = url,
            siteUrl = null,
            feedType = FeedType.RSS,
            unreadCount = unreadCount,
            lastPolled = lastPolled,
            isActive = isActive,
            consumedCount = consumedCount,
            entryCount = entryCount,
            latestEntryAt = latestEntryAt,
        )

    private fun sampleInboxRow(
        id: String,
        feedId: String?,
        status: String,
        inboxState: String,
        isFinished: Boolean,
        publishedAt: String?,
        createdAt: String,
    ): InboxItemRow =
        InboxItemRow(
            id = id,
            feedId = feedId,
            feedTitle = "Feed 1",
            title = "Item $id",
            url = "https://f1.example/$id",
            author = null,
            summary = null,
            contentText = null,
            contentHtml = null,
            contentType = "article",
            status = status,
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = publishedAt,
            createdAt = createdAt,
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = null,
            inboxState = inboxState,
            isFinished = isFinished,
        )
}
