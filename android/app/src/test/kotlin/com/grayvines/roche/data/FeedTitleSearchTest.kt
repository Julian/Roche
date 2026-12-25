package com.grayvines.roche.data

import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.data.catalog.WantQueueSort
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.buildSqlContainsPattern
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.ui.feeds.FeedSortOrder
import com.grayvines.roche.ui.feeds.FeedStatusFilter
import com.grayvines.roche.ui.feeds.FeedTypeFilter
import com.grayvines.roche.ui.feeds.filterAndSortFeeds
import com.grayvines.roche.ui.queue.filterAndSortWantQueueEntries
import com.grayvines.roche.ui.queue.resolveQueueEntryFeedTitle
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class FeedTitleSearchTest {
    @TempDir lateinit var tempDir: File

    private lateinit var env: TestRocheEnv

    @BeforeEach
    fun setUp() {
        env = TestRocheEnv(tempDir, "feed_title_search_settings.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        env.close()
    }

    @Test
    fun `searchAndRankFeeds orders exact prefix title-token and metadata tiers with active first`() {
        val exactArticleActive =
            sampleFeed(
                id = "f-exact-active",
                title = "The Verge",
                url = "https://theverge.com/rss",
                feedType = FeedType.RSS,
                isActive = true,
            )
        val exactPaused =
            sampleFeed(
                id = "f-exact-paused",
                title = "Verge",
                url = "https://verge-old.example/rss",
                feedType = FeedType.PODCAST,
                isActive = false,
            )
        val prefixActive =
            sampleFeed(
                id = "f-prefix",
                title = "Vergecast",
                url = "https://feeds.megaphone.fm/vergecast",
                feedType = FeedType.PODCAST,
                isActive = true,
            )
        val containsTitleActive =
            sampleFeed(
                id = "f-title-sub",
                title = "Tech on the Verge",
                url = "https://youtube.com/feeds/videos.xml?channel_id=UC123",
                feedType = FeedType.YOUTUBE,
                isActive = true,
            )
        val descriptionMatch =
            sampleFeed(
                id = "f-desc",
                title = "Daily Gadgets",
                url = "https://gadgets.example/rss",
                description = "Hardware coverage inspired by Verge editors",
                feedType = FeedType.RSS,
                isActive = true,
            )
        val domainMatch =
            sampleFeed(
                id = "f-domain",
                title = "Circuit Notes",
                url = "https://verge-notes.example/rss",
                siteUrl = "https://verge-notes.example",
                feedType = FeedType.ARXIV,
                isActive = true,
            )
        val unrelated =
            sampleFeed(
                id = "f-other",
                title = "Stratechery",
                url = "https://stratechery.com/feed/",
            )

        val ranked =
            searchAndRankFeeds(
                feeds =
                    listOf(
                        unrelated,
                        descriptionMatch,
                        domainMatch,
                        containsTitleActive,
                        prefixActive,
                        exactPaused,
                        exactArticleActive,
                    ),
                rawQuery = "  #verge\u0000 ",
            )

        assertEquals(
            listOf(
                "f-exact-active",
                "f-exact-paused",
                "f-prefix",
                "f-title-sub",
                "f-domain",
                "f-desc",
            ),
            ranked.map { it.id },
        )
    }

    @Test
    fun `feed search matches math-delimited titles substrings multi-word queries and descriptions`() {
        val mathFeed =
            sampleFeed(
                id = "f-math",
                title = "Research \$O(n)\$ Notes",
                url = "https://arxiv.org/rss/cs.DS",
                feedType = FeedType.ARXIV,
            )
        val substackFeed =
            sampleFeed(
                id = "f-substack",
                title = "Substack Engineering",
                url = "https://engineering.substack.com/feed",
            )
        val stratecheryFeed =
            sampleFeed(
                id = "f-stratechery",
                title = "Stratechery",
                url = "https://stratechery.com/feed/",
                description = "Weekly analysis of semiconductor and media strategy",
            )
        val rustWeeklyFeed =
            sampleFeed(
                id = "f-rust",
                title = "Rust Weekly",
                url = "https://this-week-in-rust.org/rss.xml",
            )
        val allFeeds = listOf(mathFeed, substackFeed, stratecheryFeed, rustWeeklyFeed)

        assertEquals(listOf("f-math"), searchAndRankFeeds(allFeeds, "O(n)").map { it.id })
        assertEquals(listOf("f-math"), searchAndRankFeeds(allFeeds, "research o(n)").map { it.id })
        assertEquals(listOf("f-substack"), searchAndRankFeeds(allFeeds, "stack").map { it.id })
        assertEquals(listOf("f-stratechery"), searchAndRankFeeds(allFeeds, "tech").map { it.id })
        assertEquals(
            listOf("f-rust"),
            searchAndRankFeeds(allFeeds, "rust weekly").map { it.id },
        )
        assertEquals(
            listOf("f-stratechery"),
            searchAndRankFeeds(allFeeds, "semiconductor stratechery").map { it.id },
        )
        assertTrue(searchAndRankFeeds(allFeeds, "   #\u0000  ").isEmpty())

        // FeedsScreen filterAndSortFeeds shares the exact same matcher (multi-token, math, desc).
        val screenFiltered =
            filterAndSortFeeds(
                activeFeeds = allFeeds,
                archivedFeeds = emptyList(),
                statusFilter = FeedStatusFilter.ALL,
                typeFilter = FeedTypeFilter.ALL,
                searchQuery = "semiconductor strategy",
                sortOrder = FeedSortOrder.ALPHABETICAL,
            )
        assertEquals(listOf("f-stratechery"), screenFiltered.map { it.id })
        val mathScreenFiltered =
            filterAndSortFeeds(
                activeFeeds = allFeeds,
                archivedFeeds = emptyList(),
                statusFilter = FeedStatusFilter.ALL,
                typeFilter = FeedTypeFilter.ALL,
                searchQuery = "O(n) notes",
                sortOrder = FeedSortOrder.ALPHABETICAL,
            )
        assertEquals(listOf("f-math"), mathScreenFiltered.map { it.id })
    }

    @Test
    fun `matchesSearchQuery supports multi-token cross-field queries across feedTitle and item fields`() {
        val entry =
            InboxEntry(
                id = "e-1",
                feedId = "f-stratechery",
                feedTitle = "Stratechery \$\\alpha\$",
                title = "Apple Silicon and \$O(n)\$ Economics",
                url = "https://stratechery.com/2026/apple-silicon",
                author = "Ben Thompson",
                summary = "Deep dive into foundries",
                contentText = "TSMC packaging notes",
                contentHtml = "<p>Advanced lithography details</p>",
                contentType = ContentType.ARTICLE,
                status = ItemStatus.UNREAD,
                isFavorite = false,
                isCachedOffline = false,
                publishedAt = "2026-10-01T12:00:00Z",
                createdAt = "2026-10-01T12:00:00Z",
                readProgress = 0.0,
                thumbnailMediaId = null,
                duration = null,
                tags = listOf("semiconductors"),
            )

        assertTrue(matchesSearchQuery(entry, "stratechery apple"))
        assertTrue(matchesSearchQuery(entry, "tech o(n)"))
        assertTrue(matchesSearchQuery(entry, "#semiconductors stratechery"))
        assertTrue(matchesSearchQuery(entry, "thompson lithography"))
        assertFalse(matchesSearchQuery(entry, "stratechery nonexistent"))
    }

    @Test
    fun `searchWorkspace finds items by feed title substring feedTitle column punctuation and cross-field tokens`() =
        runTest {
            val dao = env.database.dao()
            dao.upsertFeed(
                FeedRow(
                    id = "f-stratechery",
                    title = "Stratechery",
                    url = "https://stratechery.com/feed/",
                    siteUrl = "https://stratechery.com",
                    description = "Tech strategy newsletter",
                )
            )
            dao.upsertFeed(
                FeedRow(
                    id = "f-substack",
                    title = "Original Placeholder",
                    url = "https://notes.substack.com/feed",
                )
            )
            // Update feed_sources.feedTitle directly so it diverges from entries.title.
            val substackSource = requireNotNull(dao.getFeedSourceById("f-substack"))
            dao.upsertFeedSource(substackSource.copy(feedTitle = "Substack Dispatch"))
            dao.upsertFeed(
                FeedRow(
                    id = "f-cpp",
                    title = "Research \$O(n)\$ & C++",
                    url = "https://signals.example/rss",
                )
            )

            dao.upsertItem(
                sampleItemRow(
                    id = "item-strat-1",
                    feedId = "f-stratechery",
                    feedTitle = "Stratechery",
                    title = "Apple Silicon Roadmap",
                    url = "https://stratechery.com/apple-silicon",
                    publishedAt = "2026-11-01T10:00:00Z",
                )
            )
            dao.upsertItem(
                sampleItemRow(
                    id = "item-sub-1",
                    feedId = "f-substack",
                    feedTitle = "Substack Dispatch",
                    title = "Quarterly Letter",
                    url = "https://notes.substack.com/q4",
                    publishedAt = "2026-11-02T10:00:00Z",
                )
            )
            dao.upsertItem(
                sampleItemRow(
                    id = "item-cpp-1",
                    feedId = "f-cpp",
                    feedTitle = "Research \$O(n)\$ & C++",
                    title = "Briefing",
                    url = "https://signals.example/briefing",
                    publishedAt = "2026-11-03T10:00:00Z",
                )
            )

            // Substring queries still match feeds directly in matchedFeeds ("tech" ->
            // "Stratechery", "stack" -> "Substack Dispatch"), while word-start prefixes match both
            // items and feeds without mid-word item pollution.
            val techRes = env.repository.inbox.searchWorkspace("tech")
            assertEquals(listOf("f-stratechery"), techRes.matchedFeeds.map { it.id })
            assertEquals(1, techRes.matchedFeeds.single().unreadCount)
            assertTrue(techRes.entries.isEmpty())

            val stratRes = env.repository.inbox.searchWorkspace("strat")
            assertTrue("item-strat-1" in stratRes.entries.map { it.id })
            assertEquals(listOf("f-stratechery"), stratRes.matchedFeeds.map { it.id })

            val stackRes = env.repository.inbox.searchWorkspace("stack")
            assertEquals(listOf("f-substack"), stackRes.matchedFeeds.map { it.id })
            assertTrue(stackRes.entries.isEmpty())

            val subRes = env.repository.inbox.searchWorkspace("sub")
            assertTrue("item-sub-1" in subRes.entries.map { it.id })
            assertEquals(listOf("f-substack"), subRes.matchedFeeds.map { it.id })

            val dispatchRes = env.repository.inbox.searchWorkspace("dispatch")
            assertTrue("item-sub-1" in dispatchRes.entries.map { it.id })

            // Cross-field multi-word query: word-start feed prefix + item title token.
            val crossRes = env.repository.inbox.searchWorkspace("strat apple")
            assertEquals(listOf("item-strat-1"), crossRes.entries.map { it.id })

            // Math/punctuation-containing alphanumeric tokens match feed title cleanly.
            val cppRes = env.repository.inbox.searchWorkspace("c++")
            assertEquals(listOf("item-cpp-1"), cppRes.entries.map { it.id })
            assertEquals(listOf("f-cpp"), cppRes.matchedFeeds.map { it.id })

            // Punctuation-only queries return empty instead of flooding results.
            for (punctQuery in listOf("/", ":", "://", ".", "#", "+++")) {
                val empty = env.repository.inbox.searchWorkspace(punctQuery)
                assertTrue(empty.entries.isEmpty(), "Expected empty entries for '$punctQuery'")
                assertTrue(empty.matchedFeeds.isEmpty(), "Expected empty feeds for '$punctQuery'")
            }
        }

    @Test
    fun `multi-token feed title search is not starved by 650 newer body matches and includes saved feed items`() =
        runTest {
            val dao = env.database.dao()
            dao.upsertFeed(
                FeedRow(
                    id = "f-rust-weekly",
                    title = "Rust Weekly",
                    url = "https://this-week-in-rust.org/rss.xml",
                )
            )
            dao.upsertFeed(
                FeedRow(
                    id = "f-noise",
                    title = "General Noise",
                    url = "https://noise.example/rss",
                )
            )

            // Older inbox item from "Rust Weekly" whose title/body contain neither "rust" nor
            // "weekly".
            dao.upsertItem(
                sampleItemRow(
                    id = "item-rust-old",
                    feedId = "f-rust-weekly",
                    feedTitle = "Rust Weekly",
                    title = "Issue 512",
                    url = "https://this-week-in-rust.org/512",
                    publishedAt = "2026-01-01T00:00:00Z",
                    contentText = "Compiler diagnostics and cargo updates.",
                )
            )
            // Content-only live item (no entry_state unread row) belonging to "Rust Weekly".
            dao.upsertEntry(
                EntryEntity(
                    id = "item-rust-saved",
                    kind = "article",
                    title = "Issue 511",
                    url = "https://this-week-in-rust.org/511",
                    publishedAt = "2026-01-02T00:00:00Z",
                    createdAt = "2026-01-02T00:00:00Z",
                    updatedAt = "2026-01-02T00:00:00Z",
                )
            )
            dao.upsertEntryContent(
                EntryContentEntity(
                    entryId = "item-rust-saved",
                    contentType = "article",
                    contentText = "Borrow checker notes.",
                    contentHtml = "<p>Borrow checker notes.</p>",
                )
            )
            dao.upsertCollectionEntries(
                listOf(
                    CollectionEntryEntity(
                        collectionId = "f-rust-weekly",
                        entryId = "item-rust-saved",
                        addedAt = "2026-01-02T00:00:00Z",
                    )
                )
            )

            // Seed 650 newer items containing "weekly" in contentText to saturate a shared LIMIT
            // 600.
            dao.executeInTransaction {
                repeat(650) { idx ->
                    val ts =
                        "2026-06-%02dT%02d:%02d:00Z".format(1 + idx / 60, idx / 2 % 24, idx % 60)
                    val id = "noise-$idx"
                    dao.upsertEntry(
                        EntryEntity(
                            id = id,
                            kind = "article",
                            title = "Generic Post $idx",
                            url = "https://noise.example/post-$idx",
                            publishedAt = ts,
                            createdAt = ts,
                            updatedAt = ts,
                        )
                    )
                    dao.upsertEntryContent(
                        EntryContentEntity(
                            entryId = id,
                            contentType = "article",
                            contentText = "This body repeats the common word weekly everywhere.",
                            contentHtml = "<p>weekly</p>",
                        )
                    )
                }
            }

            val result = env.repository.inbox.searchWorkspace("rust weekly")
            val ids = result.entries.map { it.id }.toSet()
            assertTrue(
                "item-rust-old" in ids,
                "Expected older feed-title match to survive 650 body hits",
            )
            assertTrue("item-rust-saved" in ids, "Expected saved content-only feed item to match")
            assertEquals(listOf("f-rust-weekly"), result.matchedFeeds.map { it.id })
        }

    @Test
    fun `diary search matches logged feed entries by feed title while ignoring non-feed URLs`() =
        runTest {
            val dao = env.database.dao()
            dao.upsertFeed(
                FeedRow(
                    id = "f-stratechery",
                    title = "Stratechery",
                    url = "https://stratechery.com/feed/",
                )
            )
            dao.upsertItem(
                sampleItemRow(
                    id = "item-diary-feed",
                    feedId = "f-stratechery",
                    feedTitle = "Stratechery",
                    title = "Aggregation Theory",
                    url = "https://stratechery.com/aggregation-theory",
                    publishedAt = "2026-08-01T10:00:00Z",
                )
            )
            dao.insertConsumptionLogIgnore(
                ConsumptionLogEntity(
                    id = "log-feed-1",
                    entryId = "item-diary-feed",
                    ts = "2026-08-02T12:00:00Z",
                    status = "consumed",
                    createdAt = "2026-08-02T12:00:00Z",
                )
            )
            dao.upsertEntry(
                EntryEntity(
                    id = "book-url-only",
                    kind = "book",
                    title = "Unrelated Novel",
                    url = "https://unique-book-url-never-match.example/novel",
                    createdAt = "2026-08-01T10:00:00Z",
                    updatedAt = "2026-08-01T10:00:00Z",
                )
            )
            dao.insertConsumptionLogIgnore(
                ConsumptionLogEntity(
                    id = "log-book-1",
                    entryId = "book-url-only",
                    ts = "2026-08-03T12:00:00Z",
                    status = "consumed",
                    createdAt = "2026-08-03T12:00:00Z",
                )
            )

            // Full feed title FTS match
            val fullRes = env.repository.inbox.searchWorkspace("Stratechery")
            assertEquals(listOf("log-feed-1"), fullRes.matchedDiaryLogs.map { it.id })

            // Word-start feed title prefix matches diary logs cleanly without mid-word pollution.
            val prefixRes = env.repository.inbox.searchWorkspace("strat")
            assertEquals(listOf("log-feed-1"), prefixRes.matchedDiaryLogs.map { it.id })
            assertTrue(env.repository.inbox.searchWorkspace("tech").matchedDiaryLogs.isEmpty())

            // Direct LIKE fallback path matches feed title too
            val likeRows = dao.searchDiaryLogsByLike(buildSqlContainsPattern("tech"))
            assertEquals(listOf("log-feed-1"), likeRows.map { it.id })

            // Non-feed book URL-only token still does not match diary logs
            val urlOnlyRes = env.repository.inbox.searchWorkspace("unique-book-url-never-match")
            assertTrue(urlOnlyRes.matchedDiaryLogs.isEmpty())
        }

    @Test
    fun `want queue local filter matches feed titles and ignores synthetic Saved Link fallback`() {
        val stratItem =
            RankedCatalogEntry(
                entry =
                    CatalogEntryItem(
                        id = "q-1",
                        kind = EntryKind.ARTICLE,
                        title = "Apple Silicon",
                        creators = listOf("Ben Thompson"),
                        url = "https://example.com/1",
                        publishedAt = null,
                        releaseYear = null,
                        summary = null,
                        thumbnailUrl = null,
                        identifiers = emptyList(),
                    ),
                rank = 1,
                tier = null,
                mean = 0.0,
                variance = 1.0,
                scoreOutOfTen = 0.0,
            )
        val savedItem =
            RankedCatalogEntry(
                entry =
                    CatalogEntryItem(
                        id = "q-2",
                        kind = EntryKind.ARTICLE,
                        title = "Standalone Essay",
                        creators = emptyList(),
                        url = "https://standalone.example/2",
                        publishedAt = null,
                        releaseYear = null,
                        summary = null,
                        thumbnailUrl = null,
                        identifiers = emptyList(),
                    ),
                rank = 2,
                tier = null,
                mean = 0.0,
                variance = 1.0,
                scoreOutOfTen = 0.0,
            )
        val entryById =
            mapOf(
                "q-1" to
                    sampleInboxEntry(id = "q-1", feedId = "f-strat", feedTitle = "Stratechery"),
                "q-2" to sampleInboxEntry(id = "q-2", feedId = null, feedTitle = "Saved Link"),
            )

        assertEquals("Stratechery", resolveQueueEntryFeedTitle(entryById["q-1"]))
        assertNull(resolveQueueEntryFeedTitle(entryById["q-2"]))

        val byFeed =
            filterAndSortWantQueueEntries(
                entries = listOf(stratItem, savedItem),
                sort = WantQueueSort.PRIORITY,
                query = "tech apple",
                selectedKind = null,
                feedTitleProvider = { id -> resolveQueueEntryFeedTitle(entryById[id]) },
            )
        assertEquals(listOf("q-1"), byFeed.map { it.entry.id })

        val bySavedLink =
            filterAndSortWantQueueEntries(
                entries = listOf(stratItem, savedItem),
                sort = WantQueueSort.PRIORITY,
                query = "Saved Link",
                selectedKind = null,
                feedTitleProvider = { id -> resolveQueueEntryFeedTitle(entryById[id]) },
            )
        assertTrue(bySavedLink.isEmpty())
    }

    private fun sampleFeed(
        id: String,
        title: String,
        url: String,
        siteUrl: String? = null,
        feedType: FeedType = FeedType.RSS,
        isActive: Boolean = true,
        description: String? = null,
    ): FeedItem =
        FeedItem(
            id = id,
            title = title,
            url = url,
            siteUrl = siteUrl,
            feedType = feedType,
            unreadCount = 0,
            isActive = isActive,
            description = description,
        )

    private fun sampleItemRow(
        id: String,
        feedId: String,
        feedTitle: String,
        title: String,
        url: String,
        publishedAt: String,
        contentText: String = "Article body text.",
    ): InboxItemRow =
        InboxItemRow(
            id = id,
            feedId = feedId,
            feedTitle = feedTitle,
            title = title,
            url = url,
            author = null,
            summary = "Summary",
            contentText = contentText,
            contentHtml = "<p>$contentText</p>",
            contentType = "article",
            status = "unread",
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = publishedAt,
            createdAt = publishedAt,
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = null,
        )

    private fun sampleInboxEntry(id: String, feedId: String?, feedTitle: String): InboxEntry =
        InboxEntry(
            id = id,
            feedId = feedId,
            feedTitle = feedTitle,
            title = "Title $id",
            url = "https://example.com/$id",
            author = null,
            summary = null,
            contentText = null,
            contentHtml = null,
            contentType = ContentType.ARTICLE,
            status = ItemStatus.UNREAD,
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = null,
            createdAt = "2026-10-01T00:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = null,
            tags = emptyList(),
        )
}
