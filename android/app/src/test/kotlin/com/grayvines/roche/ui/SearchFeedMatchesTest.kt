package com.grayvines.roche.ui

import androidx.lifecycle.viewModelScope
import com.grayvines.roche.data.SearchScopeFilter
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.WorkspaceSearchResult
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.CatalogSearchPageResult
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.matchesSearchScopeFilter
import com.grayvines.roche.data.testDispatchers
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.ui.queue.filterInProgressItems
import com.grayvines.roche.ui.search.MAX_ALL_SCOPE_FEED_RESULTS
import com.grayvines.roche.ui.search.SearchFeatureModel
import com.grayvines.roche.ui.search.buildSearchOverlayComputed
import com.grayvines.roche.ui.search.formatSearchFeedSubtitle
import com.grayvines.roche.ui.search.resolveCatalogEndIndex
import com.grayvines.roche.ui.search.resolveMergedSearchResults
import com.grayvines.roche.ui.shell.InProgressItem
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import com.grayvines.roche.ui.shell.isSearchOpen
import com.grayvines.roche.ui.shell.selectedFeedId
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class SearchFeedMatchesTest {
    @TempDir lateinit var tempDir: File

    private lateinit var testDispatcher: TestDispatcher
    private val createdViewModels = mutableListOf<MainViewModel>()
    private var envOrNull: TestRocheEnv? = null

    private val env: TestRocheEnv
        get() =
            envOrNull
                ?: TestRocheEnv(
                        tempDir,
                        "search_feed_matches_settings.preferences_pb",
                        dispatchers = testDispatchers(testDispatcher),
                    )
                    .also { envOrNull = it }

    @BeforeEach
    fun setUp() {
        testDispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(testDispatcher)
    }

    @AfterEach
    fun tearDown() {
        createdViewModels.forEach { vm ->
            vm.playerController.releaseController()
            runBlocking { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
        }
        createdViewModels.clear()
        envOrNull?.close()
        envOrNull = null
        Dispatchers.resetMain()
    }

    private fun createViewModel(): MainViewModel =
        MainViewModel(repository = env.repository, settingsRepository = env.settings)
            .also(createdViewModels::add)

    @Test
    fun `FEEDS scope excludes inbox entries supports blank browse and contributes to ALL counts`() {
        val activeFeed =
            sampleFeed(
                id = "f-strat",
                title = "Stratechery",
                url = "https://stratechery.com/feed/",
                siteUrl = "https://stratechery.com",
                unreadCount = 3,
                entryCount = 12,
                isActive = true,
            )
        val pausedFeed =
            sampleFeed(
                id = "f-verge-paused",
                title = "The Verge",
                url = "https://theverge.com/rss",
                feedType = FeedType.PODCAST,
                isActive = false,
            )
        val entry = sampleEntry(id = "e-1", feedId = "f-strat", feedTitle = "Stratechery")

        assertFalse(matchesSearchScopeFilter(entry, SearchScopeFilter.FEEDS))

        // Blank query under FEEDS scope lists all subscribed feeds (active before paused).
        val blankFeeds =
            buildSearchOverlayComputed(
                searchQuery = "",
                searchResults = listOf(entry),
                workspaceSearch = WorkspaceSearchResult(),
                catalogBrowseSearch = CatalogSearchPageResult(),
                catalog = CatalogSnapshot(),
                scopeFilter = SearchScopeFilter.FEEDS,
                feeds = listOf(pausedFeed, activeFeed),
            )
        assertTrue(blankFeeds.visibleResults.isEmpty())
        assertEquals(listOf("f-strat", "f-verge-paused"), blankFeeds.shownFeedMatches.map { it.id })
        assertEquals(2, blankFeeds.feedTotalCount)
        assertEquals(2, blankFeeds.scopeCounts[SearchScopeFilter.FEEDS])

        // Blank query under ALL does not render feed matches section.
        val blankAll =
            buildSearchOverlayComputed(
                searchQuery = "",
                searchResults = listOf(entry),
                workspaceSearch = WorkspaceSearchResult(),
                catalogBrowseSearch = CatalogSearchPageResult(),
                catalog = CatalogSnapshot(),
                scopeFilter = SearchScopeFilter.ALL,
                feeds = listOf(pausedFeed, activeFeed),
            )
        assertTrue(blankAll.shownFeedMatches.isEmpty())
        assertEquals(0, blankAll.feedTotalCount)

        // Non-blank query matches feeds immediately (even with empty workspaceSearch) and updates
        // ALL count.
        val immediateAll =
            buildSearchOverlayComputed(
                searchQuery = "tech",
                searchResults = listOf(entry),
                workspaceSearch = WorkspaceSearchResult(),
                catalogBrowseSearch = CatalogSearchPageResult(),
                catalog = CatalogSnapshot(),
                scopeFilter = SearchScopeFilter.ALL,
                feeds = listOf(pausedFeed, activeFeed),
            )
        assertEquals(listOf("f-strat"), immediateAll.shownFeedMatches.map { it.id })
        assertEquals(1, immediateAll.feedTotalCount)
        assertEquals(1, immediateAll.scopeCounts[SearchScopeFilter.FEEDS])
        assertEquals(2, immediateAll.scopeCounts[SearchScopeFilter.ALL])

        // Fallback when feeds list is empty and only workspaceSearch.matchedFeeds is provided.
        val workspaceOnly =
            buildSearchOverlayComputed(
                searchQuery = "verge",
                searchResults = emptyList(),
                workspaceSearch = WorkspaceSearchResult(matchedFeeds = listOf(pausedFeed)),
                catalogBrowseSearch = CatalogSearchPageResult(),
                catalog = CatalogSnapshot(),
                scopeFilter = SearchScopeFilter.FEEDS,
                feeds = emptyList(),
            )
        assertEquals(listOf("f-verge-paused"), workspaceOnly.shownFeedMatches.map { it.id })
        assertEquals(1, workspaceOnly.feedTotalCount)

        assertEquals(
            "stratechery.com · 3 new · 12 entries · RSS",
            formatSearchFeedSubtitle(activeFeed),
        )
        assertEquals("theverge.com · Podcast", formatSearchFeedSubtitle(pausedFeed))
    }

    @Test
    fun `resolveMergedSearchResults preserves deep matches and ranks feed-title hits ahead of body hits`() {
        val recentBodyHit =
            sampleEntry(
                id = "e-body-new",
                feedId = "f-other",
                feedTitle = "General Tech Blog",
                title = "Morning Roundup",
                contentText = "Mentioning Stratechery in passing.",
                publishedAt = "2026-11-10T10:00:00Z",
            )
        val deepFeedHit =
            sampleEntry(
                id = "e-feed-old",
                feedId = "f-strat",
                feedTitle = "Stratechery",
                title = "Foundry Economics",
                contentText = "Semiconductor analysis.",
                publishedAt = "2026-09-01T10:00:00Z",
            )

        val merged =
            resolveMergedSearchResults(
                entries = listOf(recentBodyHit),
                normalizedQuery = "stratechery",
                deepSearchQuery = "stratechery",
                deepSearchResults = listOf(recentBodyHit, deepFeedHit),
            )

        assertEquals(listOf("e-feed-old", "e-body-new"), merged.map { it.id })

        // Synthetic "Saved Link" must NOT be boosted into Tier 0 title/feed-title priority.
        val savedLinkBody =
            sampleEntry(
                id = "e-saved-body",
                feedId = null,
                feedTitle = "Saved Link",
                title = "Other Post",
                contentText = "Saved link mentioned in body",
                publishedAt = "2026-11-11T10:00:00Z",
            )
        val realTitleHit =
            sampleEntry(
                id = "e-real-title",
                feedId = "f-strat",
                feedTitle = "Stratechery",
                title = "Saved Link Architecture",
                publishedAt = "2026-09-01T10:00:00Z",
            )
        val savedMerged =
            resolveMergedSearchResults(
                entries = listOf(savedLinkBody, realTitleHit),
                normalizedQuery = "saved link",
                deepSearchQuery = "saved link",
                deepSearchResults = listOf(savedLinkBody, realTitleHit),
            )
        assertEquals(listOf("e-real-title", "e-saved-body"), savedMerged.map { it.id })
    }

    @Test
    fun `All scope caps feeds at 5 deleted feeds do not resurrect resolveCatalogEndIndex is exact and lists fold diacritics`() {
        val sevenFeeds =
            (1..7).map { idx ->
                sampleFeed(
                    id = "f-tech-$idx",
                    title = "Tech Dispatch $idx",
                    url = "https://tech$idx.example/rss",
                )
            }
        val cafeList =
            CatalogListSummary(
                collectionId = "list-cafe",
                slug = "cafe-notes",
                title = "CAFÉ Reading List",
                isDynamic = false,
                role = CollectionRole.LIST,
                entryCount = 3,
                isPriorityScoped = false,
            )
        val catalog = CatalogSnapshot(lists = listOf(cafeList))

        val allComputed =
            buildSearchOverlayComputed(
                searchQuery = "tech",
                searchResults = emptyList(),
                workspaceSearch = WorkspaceSearchResult(),
                catalogBrowseSearch = CatalogSearchPageResult(),
                catalog = catalog,
                scopeFilter = SearchScopeFilter.ALL,
                feeds = sevenFeeds,
                feedsLoaded = true,
            )
        assertEquals(MAX_ALL_SCOPE_FEED_RESULTS, allComputed.shownFeedMatches.size)
        assertEquals(7, allComputed.feedTotalCount)
        assertEquals(7, allComputed.scopeCounts[SearchScopeFilter.FEEDS])
        assertEquals(7, allComputed.scopeCounts[SearchScopeFilter.ALL])

        // FEEDS scope shows all 7 lazily without capping.
        val feedsScopeComputed =
            buildSearchOverlayComputed(
                searchQuery = "tech",
                searchResults = emptyList(),
                workspaceSearch = WorkspaceSearchResult(),
                catalogBrowseSearch = CatalogSearchPageResult(),
                catalog = catalog,
                scopeFilter = SearchScopeFilter.FEEDS,
                feeds = sevenFeeds,
                feedsLoaded = true,
            )
        assertEquals(7, feedsScopeComputed.shownFeedMatches.size)

        // Authoritative feedsLoaded=true prevents deleted feeds from resurrecting via
        // workspaceSearch.
        val deletedZombieCheck =
            buildSearchOverlayComputed(
                searchQuery = "tech",
                searchResults = emptyList(),
                workspaceSearch = WorkspaceSearchResult(matchedFeeds = listOf(sevenFeeds.first())),
                catalogBrowseSearch = CatalogSearchPageResult(),
                catalog = CatalogSnapshot(),
                scopeFilter = SearchScopeFilter.ALL,
                feeds = emptyList(),
                feedsLoaded = true,
            )
        assertTrue(deletedZombieCheck.shownFeedMatches.isEmpty())
        assertEquals(0, deletedZombieCheck.feedTotalCount)

        // Multi-token diacritic-folded list match + '#'-only query treated cleanly as no query.
        val listComputed =
            buildSearchOverlayComputed(
                searchQuery = "cafe reading",
                searchResults = emptyList(),
                workspaceSearch = WorkspaceSearchResult(),
                catalogBrowseSearch = CatalogSearchPageResult(),
                catalog = catalog,
                scopeFilter = SearchScopeFilter.LISTS,
                feeds = emptyList(),
                feedsLoaded = true,
            )
        assertEquals(listOf("list-cafe"), listComputed.shownListMatches.map { it.collectionId })

        val hashOnly =
            buildSearchOverlayComputed(
                searchQuery = "#",
                searchResults = emptyList(),
                workspaceSearch = WorkspaceSearchResult(),
                catalogBrowseSearch = CatalogSearchPageResult(),
                catalog = catalog,
                scopeFilter = SearchScopeFilter.ALL,
                feeds = sevenFeeds,
                feedsLoaded = true,
            )
        assertTrue(hashOnly.scopeCounts.isEmpty())

        // Exact LazyColumn catalog end index math with tags (0) + feeds head (1) + 5 feeds
        // (2..6) + See all (7) + lists (8) + catalog head (9) + 10 catalog (10..19).
        assertEquals(
            19,
            resolveCatalogEndIndex(
                hasTags = true,
                shownFeedCount = 5,
                hasSeeAllFeeds = true,
                hasLists = true,
                catalogSize = 10,
            ),
        )
        // Catalog head (0) + 10 catalog items (1..10).
        assertEquals(
            10,
            resolveCatalogEndIndex(
                hasTags = false,
                shownFeedCount = 0,
                hasSeeAllFeeds = false,
                hasLists = false,
                catalogSize = 10,
            ),
        )
    }

    @Test
    fun `Queue hydrates non-want-to-read feed titles and filters inProgress items across feeds notes and kind`() =
        runTest {
            val dao = env.database.dao()
            dao.upsertFeed(
                FeedRow(
                    id = "f-yt",
                    title = "Veritasium",
                    url = "https://www.youtube.com/feeds/videos.xml?channel_id=UC1",
                    feedType = "youtube",
                )
            )
            dao.upsertEntry(
                EntryEntity(
                    id = "vid-1",
                    kind = "video",
                    title = "Quantum Entanglement",
                    url = "https://youtube.com/watch?v=abc",
                    createdAt = "2026-10-01T10:00:00Z",
                    updatedAt = "2026-10-01T10:00:00Z",
                )
            )
            dao.upsertEntry(
                EntryEntity(
                    id = "want-watch",
                    kind = "collection",
                    title = "Want to Watch",
                    createdAt = "2026-10-01T00:00:00Z",
                    updatedAt = "2026-10-01T00:00:00Z",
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
                        collectionId = "f-yt",
                        entryId = "vid-1",
                        addedAt = "2026-10-01T10:00:00Z",
                    ),
                    CollectionEntryEntity(
                        collectionId = "want-watch",
                        entryId = "vid-1",
                        addedAt = "2026-10-02T10:00:00Z",
                    ),
                )
            )

            val vm = createViewModel()
            vm.dispatch(MainAction.OpenWantQueue("want-watch"))
            val queueJob = launch(testDispatcher) { vm.queueState.collect {} }
            try {
                val loaded =
                    vm.queueState.first {
                        !it.isInitialLoading && it.feedTitleByEntryId["vid-1"] == "Veritasium"
                    }
                assertEquals("Veritasium", loaded.feedTitleByEntryId["vid-1"])
            } finally {
                queueJob.cancel()
            }

            // filterInProgressItems filters both ReaderItem and StartedCatalogItem by
            // feed/notes/kind.
            val readerInProgress =
                InProgressItem.ReaderItem(
                    entry =
                        sampleEntry(
                            id = "e-prog",
                            feedId = "f-strat",
                            feedTitle = "Stratechery",
                            title = "Foundry Shift",
                        ),
                    activityTs = "2026-10-03T10:00:00Z",
                )
            val startedInProgress =
                InProgressItem.StartedCatalogItem(
                    item =
                        DiaryEntryItem(
                            id = "log-s1",
                            entryId = "vid-1",
                            kind = EntryKind.VIDEO,
                            title = "Quantum Entanglement",
                            creators = listOf("Derek Muller"),
                            releaseYear = 2026,
                            ts = "2026-10-04T10:00:00Z",
                            monthKey = "2026-10",
                            dateLabel = "Oct 4",
                            status = ConsumptionStatus.STARTED,
                            notes = "Great Bell inequality diagram",
                            tier = null,
                            thumbnailUrl = null,
                            url = "https://youtube.com/watch?v=abc",
                        ),
                    activityTs = "2026-10-04T10:00:00Z",
                )
            val allInProgress = listOf(readerInProgress, startedInProgress)
            val feedLookup: (String) -> String? = { id ->
                if (id == "vid-1") "Veritasium" else null
            }

            assertEquals(
                listOf("vid-1"),
                filterInProgressItems(allInProgress, "veritasium bell", null, feedLookup).map {
                    it.entryId
                },
            )
            assertEquals(
                listOf("e-prog"),
                filterInProgressItems(allInProgress, "tech foundry", EntryKind.ARTICLE, feedLookup)
                    .map { it.entryId },
            )
            assertTrue(
                filterInProgressItems(allInProgress, "veritasium", EntryKind.ARTICLE, feedLookup)
                    .isEmpty()
            )
        }

    @Test
    fun `Search loads feeds from SearchDomainData and FilterByFeed closes Search overlay`() =
        runTest {
            val dao = env.database.dao()
            dao.upsertFeed(
                FeedRow(
                    id = "f-stratechery",
                    title = "Stratechery",
                    url = "https://stratechery.com/feed/",
                    siteUrl = "https://stratechery.com",
                    description = "Tech analysis",
                )
            )
            dao.upsertItem(
                InboxItemRow(
                    id = "e-strat-1",
                    feedId = "f-stratechery",
                    feedTitle = "Stratechery",
                    title = "Apple Strategy",
                    url = "https://stratechery.com/apple",
                    author = null,
                    summary = "Summary",
                    contentText = "Body",
                    contentHtml = "<p>Body</p>",
                    contentType = "article",
                    status = "unread",
                    isFavorite = false,
                    isCachedOffline = false,
                    publishedAt = "2026-11-01T10:00:00Z",
                    createdAt = "2026-11-01T10:00:00Z",
                    readProgress = 0.0,
                    thumbnailMediaId = null,
                    duration = null,
                )
            )

            val vm = createViewModel()
            val searchJob = launch(testDispatcher) { vm.searchState.collect {} }
            try {
                vm.dispatch(MainAction.OpenSearch)
                val opened =
                    vm.searchState.first {
                        it.isSearchOpen && it.feeds.any { f -> f.id == "f-stratechery" }
                    }
                val loadedFeed = opened.feeds.single { it.id == "f-stratechery" }
                assertEquals("Tech analysis", loadedFeed.description)
                assertEquals(1, loadedFeed.unreadCount)

                vm.dispatch(MainAction.UpdateSearchQuery("tech"))
                val withQuery = vm.searchState.first { it.searchQuery == "tech" }
                val computed =
                    buildSearchOverlayComputed(
                        searchQuery = withQuery.searchQuery,
                        searchResults = withQuery.searchResults,
                        workspaceSearch = withQuery.workspaceSearch,
                        catalogBrowseSearch = withQuery.catalogBrowseSearch,
                        catalog = withQuery.catalog,
                        scopeFilter = SearchScopeFilter.ALL,
                        feeds = withQuery.feeds,
                    )
                assertEquals(listOf("f-stratechery"), computed.shownFeedMatches.map { it.id })

                // Cold-start SearchFeatureModel (isFeedsLoaded=false) populates matchedFeeds;
                // once feedsLoaded=true, executeSearch skips redundant feed stats.
                val coldFeature =
                    SearchFeatureModel(
                        scope = backgroundScope,
                        inbox = env.repository.inbox,
                        catalog = env.repository.catalog,
                        isFeedsLoaded = { false },
                    )
                coldFeature.updateSearchQuery("tech")
                testScheduler.advanceUntilIdle()
                coldFeature.awaitSearchForTest()
                assertEquals(
                    listOf("f-stratechery"),
                    coldFeature.state.value.workspaceSearch.matchedFeeds.map { it.id },
                )

                val warmFeature =
                    SearchFeatureModel(
                        scope = backgroundScope,
                        inbox = env.repository.inbox,
                        catalog = env.repository.catalog,
                        isFeedsLoaded = { true },
                    )
                warmFeature.updateSearchQuery("tech")
                testScheduler.advanceUntilIdle()
                warmFeature.awaitSearchForTest()
                assertTrue(warmFeature.state.value.workspaceSearch.matchedFeeds.isEmpty())

                // Tapping a feed match dispatches FilterByFeed and closes Search cleanly.
                vm.dispatch(MainAction.FilterByFeed("f-stratechery"))
                val backStack = vm.navBackStack.value
                assertFalse(backStack.isSearchOpen)
                assertEquals("f-stratechery", backStack.selectedFeedId)
                val closedSearch = vm.searchState.first { !it.isSearchOpen }
                assertEquals("", closedSearch.searchQuery)
            } finally {
                searchJob.cancel()
            }
        }

    private fun sampleFeed(
        id: String,
        title: String,
        url: String,
        siteUrl: String? = null,
        feedType: FeedType = FeedType.RSS,
        unreadCount: Int = 0,
        entryCount: Int = 0,
        isActive: Boolean = true,
    ): FeedItem =
        FeedItem(
            id = id,
            title = title,
            url = url,
            siteUrl = siteUrl,
            feedType = feedType,
            unreadCount = unreadCount,
            entryCount = entryCount,
            isActive = isActive,
        )

    private fun sampleEntry(
        id: String,
        feedId: String?,
        feedTitle: String,
        title: String = "Entry $id",
        contentText: String? = null,
        publishedAt: String = "2026-10-01T00:00:00Z",
    ): InboxEntry =
        InboxEntry(
            id = id,
            feedId = feedId,
            feedTitle = feedTitle,
            title = title,
            url = "https://example.com/$id",
            author = null,
            summary = null,
            contentText = contentText,
            contentHtml = null,
            contentType = ContentType.ARTICLE,
            status = ItemStatus.UNREAD,
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = publishedAt,
            createdAt = publishedAt,
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = null,
            tags = emptyList(),
        )
}
