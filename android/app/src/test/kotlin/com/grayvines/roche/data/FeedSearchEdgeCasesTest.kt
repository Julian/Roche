package com.grayvines.roche.data

import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class FeedSearchEdgeCasesTest {
    @TempDir lateinit var tempDir: File

    private lateinit var env: TestRocheEnv

    @BeforeEach
    fun setUp() {
        env = TestRocheEnv(tempDir, "feed_search_edge_cases.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        env.close()
    }

    @Test
    fun `diacritics quotes mid-query hash scheme stripping punctuation and placeholder titles work consistently`() {
        val cafeFeed =
            sampleFeed(
                id = "f-cafe",
                title = "CAFÉ WEEKLY",
                url = "https://cafe-journal.example/rss",
                description = "Essays on Straße and Łódź architecture",
            )
        val vergePodcast =
            sampleFeed(
                id = "f-verge",
                title = "The Verge",
                url = "https://feeds.megaphone.fm/verge",
                description = "Weekly podcast on consumer tech",
                feedType = FeedType.PODCAST,
            )
        val placeholderUrlFeed =
            sampleFeed(
                id = "f-placeholder",
                title = "https://verge-mirror.example/rss.xml",
                url = "https://verge-mirror.example/rss.xml",
            )
        val realPrefixFeed =
            sampleFeed(
                id = "f-prefix",
                title = "Verge-mirror Digest",
                url = "https://digest.example/rss",
            )
        val feeds = listOf(cafeFeed, vergePodcast, placeholderUrlFeed, realPrefixFeed)

        // Diacritic folding + ligatures/specials
        assertEquals(listOf("f-cafe"), searchAndRankFeeds(feeds, "cafe").map { it.id })
        assertEquals(listOf("f-cafe"), searchAndRankFeeds(feeds, "cafe strasse lodz").map { it.id })

        // Quoted phrases and mid-query '#'
        assertEquals(listOf("f-verge"), searchAndRankFeeds(feeds, "\"The Verge\"").map { it.id })
        assertEquals(
            listOf("f-verge"),
            searchAndRankFeeds(feeds, "verge #podcast").map { it.id },
        )

        // URL scheme tokens must not flood matches; punctuation-only queries return empty
        assertTrue(searchAndRankFeeds(feeds, "https").isEmpty())
        for (punct in listOf("/", ":", "://", ".", "#")) {
            assertTrue(searchAndRankFeeds(feeds, punct).isEmpty(), "Expected empty for '$punct'")
            assertFalse(matchesFeedSearch(cafeFeed, punct), "Expected false for '$punct'")
        }

        // URL-placeholder feed title is deprioritized to Tier 3 below real title matches
        val mirrorHits =
            searchAndRankFeeds(listOf(placeholderUrlFeed, realPrefixFeed), "verge-mirror")
        assertEquals(listOf("f-prefix", "f-placeholder"), mirrorHits.map { it.id })
    }

    @Test
    fun `feed description url and stale entry title do not pollute searchWorkspace inbox or diary entries`() =
        runTest {
            val dao = env.database.dao()
            dao.upsertFeed(
                FeedRow(
                    id = "f-override",
                    title = "StaleOriginalTitle99",
                    url = "https://unique-feed-url-token.example/rss",
                    description = "UniqueFeedDescriptionToken88",
                )
            )
            // Override feed_sources.feedTitle while entries.title still holds StaleOriginalTitle99.
            val src = requireNotNull(dao.getFeedSourceById("f-override"))
            dao.upsertFeedSource(src.copy(feedTitle = "CleanRenamedTitle"))

            dao.upsertItem(
                sampleItemRow(
                    id = "item-1",
                    feedId = "f-override",
                    feedTitle = "CleanRenamedTitle",
                    title = "Ordinary Headline",
                    url = "https://articles.example/ordinary",
                    publishedAt = "2026-10-01T10:00:00Z",
                )
            )
            dao.insertConsumptionLogIgnore(
                ConsumptionLogEntity(
                    id = "log-1",
                    entryId = "item-1",
                    ts = "2026-10-02T10:00:00Z",
                    status = "consumed",
                    createdAt = "2026-10-02T10:00:00Z",
                )
            )

            // Description-only token matches the feed itself, NOT its items or diary logs.
            val descRes = env.repository.inbox.searchWorkspace("UniqueFeedDescriptionToken88")
            assertEquals(listOf("f-override"), descRes.matchedFeeds.map { it.id })
            assertTrue(descRes.entries.isEmpty())
            assertTrue(descRes.matchedDiaryLogs.isEmpty())

            // Feed URL-only token matches the feed itself, NOT its items or diary logs.
            val urlRes = env.repository.inbox.searchWorkspace("unique-feed-url-token")
            assertEquals(listOf("f-override"), urlRes.matchedFeeds.map { it.id })
            assertTrue(urlRes.entries.isEmpty())
            assertTrue(urlRes.matchedDiaryLogs.isEmpty())

            // Stale overridden entries.title does NOT pollute items or diary logs.
            val staleRes = env.repository.inbox.searchWorkspace("StaleOriginalTitle99")
            assertTrue(staleRes.entries.isEmpty())
            assertTrue(staleRes.matchedDiaryLogs.isEmpty())

            // Real active feedTitle DOES match both items and diary logs.
            val renamedRes = env.repository.inbox.searchWorkspace("CleanRenamedTitle")
            assertEquals(listOf("item-1"), renamedRes.entries.map { it.id })
            assertEquals(listOf("log-1"), renamedRes.matchedDiaryLogs.map { it.id })
        }

    @Test
    fun `single feed with over 600 items survives common-word multi-token search and tag-plus-feed SQL works`() =
        runTest {
            val dao = env.database.dao()
            dao.upsertFeed(
                FeedRow(
                    id = "f-verge",
                    title = "The Verge",
                    url = "https://theverge.com/rss",
                )
            )
            dao.upsertFeed(
                FeedRow(
                    id = "f-strat",
                    title = "Stratechery",
                    url = "https://stratechery.com/feed/",
                )
            )

            // Old target entry in a feed with 650 newer items.
            dao.upsertItem(
                sampleItemRow(
                    id = "verge-apple-old",
                    feedId = "f-verge",
                    feedTitle = "The Verge",
                    title = "Apple Vision Hardware Review",
                    url = "https://theverge.com/apple-vision",
                    publishedAt = "2025-01-01T00:00:00Z",
                )
            )
            dao.executeInTransaction {
                repeat(650) { idx ->
                    val ts =
                        "2026-06-%02dT%02d:%02d:00Z".format(1 + idx / 60, idx / 2 % 24, idx % 60)
                    val id = "verge-bulk-$idx"
                    dao.upsertEntry(
                        EntryEntity(
                            id = id,
                            kind = "article",
                            title = "Daily Story $idx",
                            url = "https://theverge.com/story-$idx",
                            publishedAt = ts,
                            createdAt = ts,
                            updatedAt = ts,
                        )
                    )
                    dao.upsertEntryState(
                        EntryStateEntity(
                            entryId = id,
                            inboxState = "unread",
                            updatedAt = ts,
                        )
                    )
                    dao.upsertCollectionEntries(
                        listOf(
                            CollectionEntryEntity(
                                collectionId = "f-verge",
                                entryId = id,
                                addedAt = ts,
                            )
                        )
                    )
                }
            }

            // Common word "The" + feed word "Verge" + old item word "Apple" finds old item cleanly.
            val vergeApple = env.repository.inbox.searchWorkspace("The Verge Apple")
            assertEquals(listOf("verge-apple-old"), vergeApple.entries.map { it.id })

            // Tag + feedTitle works in BOTH token orders in SQL!
            dao.upsertItem(
                sampleItemRow(
                    id = "strat-tagged",
                    feedId = "f-strat",
                    feedTitle = "Stratechery",
                    title = "Foundry Outlook",
                    url = "https://stratechery.com/foundry",
                    publishedAt = "2026-10-05T10:00:00Z",
                )
            )
            env.repository.inbox.toggleTagOnItem("strat-tagged", "semiconductors")

            val tagFirst = env.repository.inbox.searchWorkspace("#semiconductors stratechery")
            assertEquals(listOf("strat-tagged"), tagFirst.entries.map { it.id })
            val feedFirst = env.repository.inbox.searchWorkspace("stratechery #semiconductors")
            assertEquals(listOf("strat-tagged"), feedFirst.entries.map { it.id })
        }

    @Test
    fun `cross-field diary search wildcard feed titles fallbackFeedTitle and subscribed podcast dedup work`() =
        runTest {
            val dao = env.database.dao()
            dao.upsertFeed(
                FeedRow(
                    id = "f-strat",
                    title = "Stratechery 100%_Real\\Feed",
                    url = "https://stratechery.com/feed/",
                )
            )
            dao.upsertFeed(
                FeedRow(
                    id = "f-pod",
                    title = "Acquired Podcast",
                    url = "https://feeds.transistor.fm/acquired",
                    feedType = "podcast",
                )
            )
            dao.upsertItem(
                sampleItemRow(
                    id = "strat-agg",
                    feedId = "f-strat",
                    feedTitle = "Stratechery 100%_Real\\Feed",
                    title = "Aggregation Theory",
                    url = "https://stratechery.com/agg",
                    publishedAt = "2026-09-01T10:00:00Z",
                )
            )
            dao.insertConsumptionLogIgnore(
                ConsumptionLogEntity(
                    id = "log-agg",
                    entryId = "strat-agg",
                    ts = "2026-09-02T10:00:00Z",
                    status = "consumed",
                    notes = "Foundry economics memo",
                    createdAt = "2026-09-02T10:00:00Z",
                )
            )
            // Orphaned item with fallbackFeedTitle (unsubscribed feed) + standalone Saved Link.
            dao.upsertEntry(
                EntryEntity(
                    id = "orphan-1",
                    kind = "article",
                    title = "Archived Dispatch",
                    url = "https://oldblog.example/1",
                    publishedAt = "2026-09-03T10:00:00Z",
                    createdAt = "2026-09-03T10:00:00Z",
                    updatedAt = "2026-09-03T10:00:00Z",
                )
            )
            dao.upsertEntryContent(
                EntryContentEntity(
                    entryId = "orphan-1",
                    contentType = "article",
                    fallbackFeedTitle = "CAFÉ ARCHIVES",
                )
            )
            dao.upsertItem(
                sampleItemRow(
                    id = "standalone-saved",
                    feedId = null,
                    feedTitle = "Saved Link",
                    title = "Standalone Article",
                    url = "https://standalone.example/post",
                    publishedAt = "2026-09-04T10:00:00Z",
                )
            )

            // Cross-field Diary search: feed title + entry title, and feed title + diary note.
            val diaryFeedTitle = env.repository.inbox.searchWorkspace("Stratechery Aggregation")
            assertEquals(listOf("log-agg"), diaryFeedTitle.matchedDiaryLogs.map { it.id })
            val diaryFeedNote = env.repository.inbox.searchWorkspace("Stratechery foundry")
            assertEquals(listOf("log-agg"), diaryFeedNote.matchedDiaryLogs.map { it.id })

            // Escaped SQL wildcard characters in feed title match literally.
            val wildcardHit = env.repository.inbox.searchWorkspace("100%_Real\\Feed")
            assertEquals(listOf("strat-agg"), wildcardHit.entries.map { it.id })

            // Orphaned fallbackFeedTitle matches with diacritic folding + substring.
            val orphanHit = env.repository.inbox.searchWorkspace("cafe")
            assertEquals(listOf("orphan-1"), orphanHit.entries.map { it.id })

            // Synthetic "Saved Link" is excluded from matchesSearchQuery.
            val savedEntry = requireNotNull(env.repository.inbox.loadInboxEntry("standalone-saved"))
            assertFalse(matchesSearchQuery(savedEntry, "Saved Link"))

            // Subscribed podcast appears in matchedFeeds and is NOT duplicated in Catalog search.
            val podRes = env.repository.inbox.searchWorkspace("Acquired Podcast")
            assertEquals(listOf("f-pod"), podRes.matchedFeeds.map { it.id })
            assertTrue(podRes.matchedCatalogEntries.none { it.entry.id == "f-pod" })

            // Non-want-to-read Want queue entry primary feed title hydration via batched DAO query.
            dao.upsertEntry(
                EntryEntity(
                    id = "want-watch",
                    kind = "collection",
                    title = "Want to Watch",
                    createdAt = "2026-09-01T00:00:00Z",
                    updatedAt = "2026-09-01T00:00:00Z",
                )
            )
            dao.upsertCollectionSpec(
                CollectionSpecEntity(
                    collectionId = "want-watch",
                    slug = "want-to-watch",
                    role = "want",
                )
            )
            dao.upsertCollectionEntries(
                listOf(
                    CollectionEntryEntity(
                        collectionId = "want-watch",
                        entryId = "strat-agg",
                        addedAt = "2026-09-05T00:00:00Z",
                    )
                )
            )
            val loadedTitles = env.repository.inbox.loadFeedTitlesByEntryIds(listOf("strat-agg"))
            assertEquals("Stratechery 100%_Real\\Feed", loadedTitles["strat-agg"])
        }

    @Test
    fun `normalizeForSearchFolded preserves Japanese dakuten and non-Latin marks while folding Latin diacritics`() {
        assertEquals("が", normalizeForSearchFolded("が"))
        assertEquals("が", normalizeForSearchFolded("か\u3099"))
        assertFalse(normalizeForSearchFolded("が") == normalizeForSearchFolded("か"))
        assertEquals("ぱ", normalizeForSearchFolded("ぱ"))
        assertFalse(normalizeForSearchFolded("ぱ") == normalizeForSearchFolded("は"))
        assertEquals("cafe", normalizeForSearchFolded("CAFÉ"))
        assertEquals("resume", normalizeForSearchFolded("Re\u0301sume\u0301"))
        assertEquals("strasse", normalizeForSearchFolded("Straße"))
        assertEquals("lodz", normalizeForSearchFolded("Łódź"))
    }

    @Test
    fun `containsCollectionSearchToken enforces word boundaries for short and mid-word tokens while supporting CJK`() =
        runTest {
            // Short 1-2 char non-CJK tokens require both start and end boundaries.
            assertFalse(containsCollectionSearchToken("daily tech audio", "ai"))
            assertFalse(containsCollectionSearchToken("algorithm weekly", "go"))
            assertFalse(containsCollectionSearchToken("golang weekly", "go"))
            assertFalse(containsCollectionSearchToken("stratechery", "a"))
            assertFalse(containsCollectionSearchToken("interesting", "in"))
            assertFalse(containsCollectionSearchToken("martian", "art"))
            assertTrue(containsCollectionSearchToken("ai weekly", "ai"))
            assertTrue(containsCollectionSearchToken("cs.ai", "ai"))
            assertTrue(containsCollectionSearchToken("go weekly", "go"))
            assertTrue(containsCollectionSearchToken("this week in rust", "in"))
            assertTrue(containsCollectionSearchToken("article weekly", "art"))
            assertTrue(containsCollectionSearchToken("research o(n) & c++", "c++"))
            assertTrue(containsCollectionSearchToken("arxiv cs.ai", "cs.ai"))
            // CJK / Kana allows substring matching without ASCII whitespace boundaries.
            assertTrue(containsCollectionSearchToken("日本語ニュース", "ニュース"))

            // End-to-end workspace search regression: short tokens do not pull unrelated feed
            // items.
            val dao = env.database.dao()
            dao.upsertFeed(FeedRow("f-daily", "Daily Tech Audio", "https://daily.example/rss"))
            dao.upsertFeed(FeedRow("f-algo", "Algorithm Weekly", "https://algo.example/rss"))
            dao.upsertFeed(FeedRow("f-strat", "Stratechery", "https://stratechery.com/feed/"))
            dao.upsertFeed(FeedRow("f-ai", "AI Weekly", "https://aiweekly.example/rss"))
            dao.upsertFeed(FeedRow("f-jp", "日本語ニュース", "https://jpnews.example/rss"))

            dao.upsertItem(
                sampleItemRow(
                    id = "it-daily-safety",
                    feedId = "f-daily",
                    feedTitle = "Daily Tech Audio",
                    title = "Browser Safety Update",
                    url = "https://daily.example/safety",
                    publishedAt = "2026-10-01T10:00:00Z",
                )
            )
            dao.upsertItem(
                sampleItemRow(
                    id = "it-algo-conc",
                    feedId = "f-algo",
                    feedTitle = "Algorithm Weekly",
                    title = "Concurrency Primitives",
                    url = "https://algo.example/conc",
                    publishedAt = "2026-10-02T10:00:00Z",
                )
            )
            dao.upsertItem(
                sampleItemRow(
                    id = "it-strat-chip",
                    feedId = "f-strat",
                    feedTitle = "Stratechery",
                    title = "Silicon Chip Update",
                    url = "https://stratechery.com/chip",
                    publishedAt = "2026-10-03T10:00:00Z",
                )
            )
            dao.upsertItem(
                sampleItemRow(
                    id = "it-ai-safety",
                    feedId = "f-ai",
                    feedTitle = "AI Weekly",
                    title = "Safety Benchmarks",
                    url = "https://aiweekly.example/safety",
                    publishedAt = "2026-10-04T10:00:00Z",
                )
            )
            dao.upsertItem(
                sampleItemRow(
                    id = "it-jp-1",
                    feedId = "f-jp",
                    feedTitle = "日本語ニュース",
                    title = "Morning Edition",
                    url = "https://jpnews.example/1",
                    publishedAt = "2026-10-05T10:00:00Z",
                )
            )

            assertEquals(
                listOf("it-ai-safety"),
                env.repository.inbox.searchWorkspace("ai safety").entries.map { it.id },
            )
            assertTrue(env.repository.inbox.searchWorkspace("go concurrency").entries.isEmpty())
            assertTrue(env.repository.inbox.searchWorkspace("a chip").entries.isEmpty())
            assertEquals(
                listOf("it-ai-safety"),
                env.repository.inbox.searchWorkspace("ai weekly").entries.map { it.id },
            )
            assertEquals(
                listOf("it-jp-1"),
                env.repository.inbox.searchWorkspace("ニュース").entries.map { it.id },
            )
        }

    @Test
    fun `subscribed feeds are excluded from CatalogEntryDao and searchCatalogEntries regardless of entry kind`() =
        runTest {
            val dao = env.database.dao()
            // Regular catalog book + album entries.
            dao.upsertEntry(
                EntryEntity(
                    id = "cat-book-1",
                    kind = "book",
                    title = "UniqueCatalogSignal Book",
                    releaseYear = 2024,
                    createdAt = "2026-10-01T00:00:00Z",
                    updatedAt = "2026-10-01T00:00:00Z",
                )
            )
            // Subscribed feed rows whose entries.kind happens to be book/album (defense-in-depth).
            dao.upsertFeed(
                FeedRow(
                    id = "feed-book-kind",
                    title = "UniqueCatalogSignal FeedBook",
                    url = "https://feedbook.example/rss",
                )
            )
            val rawFeedEntry = requireNotNull(dao.getEntryById("feed-book-kind"))
            dao.upsertEntry(rawFeedEntry.copy(kind = "book", releaseYear = 2024))

            val ftsSearch = env.repository.catalog.searchCatalogEntries("UniqueCatalogSignal")
            assertEquals(listOf("cat-book-1"), ftsSearch.matches.map { it.entry.id })
            assertEquals(1, ftsSearch.totalCount)

            val yearSearch = env.repository.catalog.searchCatalogEntries("2024")
            assertEquals(listOf("cat-book-1"), yearSearch.matches.map { it.entry.id })
            assertEquals(1, yearSearch.totalCount)

            val kindSearch = env.repository.catalog.searchCatalogEntries("book")
            assertEquals(listOf("cat-book-1"), kindSearch.matches.map { it.entry.id })
            assertEquals(1, kindSearch.totalCount)

            val browse = env.repository.catalog.searchCatalogEntries("", includeWhenBlank = true)
            assertEquals(listOf("cat-book-1"), browse.matches.map { it.entry.id })
            assertEquals(1, browse.totalCount)

            val likeRows =
                dao.searchCatalogEntriesByLike("%UniqueCatalogSignal%", "uniquecatalogsignal%", 10)
            assertEquals(listOf("cat-book-1"), likeRows.map { it.id })
            assertEquals(1, dao.countCatalogEntriesByLike("%UniqueCatalogSignal%"))
        }

    private fun sampleFeed(
        id: String,
        title: String,
        url: String,
        description: String? = null,
        feedType: FeedType = FeedType.RSS,
    ): FeedItem =
        FeedItem(
            id = id,
            title = title,
            url = url,
            siteUrl = null,
            feedType = feedType,
            unreadCount = 0,
            description = description,
        )

    private fun sampleItemRow(
        id: String,
        feedId: String?,
        feedTitle: String,
        title: String,
        url: String,
        publishedAt: String,
    ): InboxItemRow =
        InboxItemRow(
            id = id,
            feedId = feedId,
            feedTitle = feedTitle,
            title = title,
            url = url,
            author = null,
            summary = "Summary",
            contentText = "Body",
            contentHtml = "<p>Body</p>",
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
}
