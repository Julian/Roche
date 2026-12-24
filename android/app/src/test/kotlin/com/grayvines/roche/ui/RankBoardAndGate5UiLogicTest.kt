package com.grayvines.roche.ui

import androidx.lifecycle.viewModelScope
import coil3.disk.DiskCache
import com.grayvines.roche.data.RocheRepository
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.collectInBackground
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertFeeds
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.local.upsertItems
import com.grayvines.roche.data.mockRepository
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.data.tailnetServerApi
import com.grayvines.roche.data.testDispatchers
import com.grayvines.roche.media.MAX_BITMAP_DIMENSION_PX
import com.grayvines.roche.media.MAX_CONCURRENT_IMAGE_LOADS
import com.grayvines.roche.media.MediaStorageLayout
import com.grayvines.roche.media.RocheImageModel
import com.grayvines.roche.media.RocheImageSourcePipeline
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.ranking.RankBoardState
import com.grayvines.roche.ranking.RankClusterCandidate
import com.grayvines.roche.reader.ArticleBlock
import com.grayvines.roche.reader.extractPlainTextHeadings
import com.grayvines.roche.ui.reader.orderedHeadingBlockIndices
import com.grayvines.roche.ui.search.resolveMergedSearchResults
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainScrollStateHolder
import com.grayvines.roche.ui.shell.MainViewModel
import com.grayvines.roche.ui.shell.RocheNavController
import com.grayvines.roche.ui.shell.RocheNavKey
import com.grayvines.roche.ui.shell.SavedNavigationUiState
import com.grayvines.roche.ui.shell.SavedScrollStateSnapshot
import com.grayvines.roche.ui.shell.entriesForScope
import com.grayvines.roche.ui.shell.listsDetailScrollKey
import com.grayvines.roche.ui.shell.popActionForTopKey
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okio.Path.Companion.toOkioPath
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class RankBoardAndGate5UiLogicTest {
    @TempDir lateinit var tempDir: File

    private lateinit var testDispatcher: TestDispatcher
    private var testEnvOrNull: TestRocheEnv? = null
    private var viewModelOrNull: MainViewModel? = null

    private val testEnv: TestRocheEnv
        get() =
            testEnvOrNull
                ?: TestRocheEnv(
                        tempDir,
                        "gate5_settings.preferences_pb",
                        dispatchers = testDispatchers(testDispatcher),
                    )
                    .also { testEnvOrNull = it }

    private val database: RocheDatabase
        get() = testEnv.database

    private val settings: SettingsRepository
        get() = testEnv.settings

    private val repository: RocheRepository
        get() = testEnv.repository

    private val viewModel: MainViewModel
        get() =
            viewModelOrNull
                ?: MainViewModel(repository = repository, settingsRepository = settings).also {
                    viewModelOrNull = it
                }

    @BeforeEach
    fun setUp() {
        testDispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(testDispatcher)
    }

    @AfterEach
    fun tearDown() {
        viewModelOrNull?.let { vm ->
            vm.playerController.releaseController()
            runBlocking { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
        }
        viewModelOrNull = null
        testEnvOrNull?.close()
        testEnvOrNull = null
        Dispatchers.resetMain()
    }

    @Test
    fun `RankBoardState preserves neighbor ties when reordering multi-item buckets`() {
        val candidates =
            listOf("a", "b", "c", "d", "e").map { id ->
                RankClusterCandidate(
                    entryId = id,
                    title = id.uppercase(),
                    subtitle = "",
                    thumbnailUrl = null,
                    mean = 0.0,
                    variance = 1.0,
                )
            }
        var board = RankBoardState.fromCandidates(candidates)
        assertEquals(listOf(1, 2, 3, 4, 5), board.displayRanks())

        // Form a 3-way tie [b, c, d]: buckets = [[a], [b, c, d], [e]]
        board = board.toggleTieWithAbove("c").toggleTieWithAbove("d")
        assertEquals(
            listOf(listOf("a"), listOf("b", "c", "d"), listOf("e")),
            board.toOrderingGroups(),
        )
        assertEquals(listOf(1, 2, 2, 2, 5), board.displayRanks())

        // Moving "c" up extracts "c" into its own bucket above [b, d] without breaking [b, d]
        val extractedUp = board.moveUp("c")
        assertEquals(
            listOf(listOf("a"), listOf("c"), listOf("b", "d"), listOf("e")),
            extractedUp.toOrderingGroups(),
        )
        assertEquals(listOf(1, 2, 3, 3, 5), extractedUp.displayRanks())

        // Moving solo "e" up swaps [e] across the entire tied [b, d] bucket
        val swappedAcrossTie = extractedUp.moveUp("e")
        assertEquals(
            listOf(listOf("a"), listOf("c"), listOf("e"), listOf("b", "d")),
            swappedAcrossTie.toOrderingGroups(),
        )
        assertEquals(listOf(1, 2, 3, 4, 4), swappedAcrossTie.displayRanks())

        // Untying middle item of 3-way tie [b, c, d] splits into [b] and [c, d]
        val splitTie = board.toggleTieWithAbove("c")
        assertEquals(
            listOf(listOf("a"), listOf("b"), listOf("c", "d"), listOf("e")),
            splitTie.toOrderingGroups(),
        )

        // toggleTieAll collapses all items into one bucket
        val allTied = splitTie.toggleTieAll()
        assertTrue(allTied.isAllTied)
        assertEquals(listOf(listOf("a", "b", "c", "d", "e")), allTied.toOrderingGroups())
        assertEquals(listOf(1, 1, 1, 1, 1), allTied.displayRanks())
    }

    @Test
    fun `RocheImageSourcePipeline caps concurrent server streams on bounded dispatcher and commits Coil DiskCache cleanly`() =
        runBlocking {
            settings.update {
                it.copy(serverUrl = "https://roche.tailnet.ts.net", bearerToken = "secret-token")
            }
            val activeStreams = AtomicInteger(0)
            val peakStreams = AtomicInteger(0)
            val barrier = CountDownLatch(MAX_CONCURRENT_IMAGE_LOADS)
            val releaseGate = CountDownLatch(1)

            val streamingClient = tailnetServerApi { _ ->
                val current = activeStreams.incrementAndGet()
                peakStreams.accumulateAndGet(current, ::maxOf)
                barrier.countDown()
                releaseGate.await(3, TimeUnit.SECONDS)
                try {
                    HttpResponse(
                        statusCode = 200,
                        body = "",
                        bodyBytes = ByteArray(32) { 0x42 },
                    )
                } finally {
                    activeStreams.decrementAndGet()
                }
            }

            val cacheRoot = File(tempDir, "coil_server_cache")
            val diskCache =
                DiskCache.Builder()
                    .directory(cacheRoot.toOkioPath())
                    .maxSizeBytes(4L * 1024L * 1024L)
                    .build()
            val boundedDispatcher = Dispatchers.IO.limitedParallelism(MAX_CONCURRENT_IMAGE_LOADS)
            val pipeline =
                RocheImageSourcePipeline(
                    mediaStorageLayout = MediaStorageLayout(null),
                    serverApi = streamingClient,
                    settings = settings,
                )
            try {
                val jobs =
                    (1..10).map { idx ->
                        async(boundedDispatcher) {
                            val res =
                                pipeline.fetchServerMedia(
                                    RocheImageModel.ServerMediaImage("media-$idx"),
                                    diskCache,
                                )
                            res.source.use { it.source().readByteArray().size }
                        }
                    }
                assertTrue(barrier.await(3, TimeUnit.SECONDS))
                assertTrue(peakStreams.get() <= MAX_CONCURRENT_IMAGE_LOADS)
                releaseGate.countDown()

                val loaded = jobs.awaitAll()
                assertEquals(10, loaded.count { it == 32 })
                assertTrue(peakStreams.get() <= MAX_CONCURRENT_IMAGE_LOADS)
                for (idx in 1..10) {
                    val key = RocheImageModel.ServerMediaImage("media-$idx").diskCacheKey
                    diskCache.openSnapshot(key).use { assertNotNull(it) }
                }
            } finally {
                diskCache.shutdown()
            }
        }

    @Test
    fun `ArchiveVisibleEntries with active searchQuery archives only filtered entries and SelectTab clears search`() =
        runTest {
            database
                .dao()
                .upsertFeed(
                    FeedRow(
                        id = "f-1",
                        title = "Feed",
                        url = "https://example.com/rss.xml",
                        siteUrl = null,
                        feedType = "rss",
                    )
                )
            database
                .dao()
                .upsertItems(
                    listOf(
                        sampleItem("i-match", "Rust Memory Model"),
                        sampleItem("i-other", "Gardening Notes"),
                    )
                )
            val inboxJob = collectInBackground(viewModel.inboxState)
            val searchJob = collectInBackground(viewModel.searchState)
            val shellJob = collectInBackground(viewModel.shellState)
            viewModel.inboxState.first { it.allEntries.size == 2 }

            viewModel.dispatch(MainAction.OpenSearch)
            viewModel.dispatch(MainAction.UpdateSearchQuery("Rust"))
            val searched =
                viewModel.searchState.first {
                    it.isSearchOpen &&
                        it.searchQuery == "Rust" &&
                        it.searchResults.map(InboxEntry::id) == listOf("i-match")
                }
            assertEquals(listOf("i-match"), searched.searchResults.map(InboxEntry::id))

            viewModel.dispatch(MainAction.ArchiveVisibleEntries())
            viewModel.inboxState.first { state ->
                state.visibleEntries.map(InboxEntry::id) == listOf("i-other")
            }
            assertEquals("archived", database.dao().getItemById("i-match")?.status)
            assertEquals("unread", database.dao().getItemById("i-other")?.status)

            viewModel.dispatch(MainAction.SelectTab(AppTab.STARRED))
            viewModel.shellState.first { it.activeTab == AppTab.STARRED }
            val switchedSearch =
                viewModel.searchState.first { !it.isSearchOpen && it.searchQuery.isEmpty() }
            assertFalse(switchedSearch.isSearchOpen)
            assertEquals("", switchedSearch.searchQuery)

            inboxJob.cancel()
            searchJob.cancel()
            shellJob.cancel()
        }

    @Test
    fun `resolveMergedSearchResults preserves live InboxEntry fields`() {
        val liveEntry =
            InboxEntry(
                id = "i-live",
                feedId = "f-1",
                feedTitle = "Systems Feed",
                title = "Speculative Execution",
                url = "https://example.com/spec",
                author = null,
                summary = "Short summary",
                contentText = "Preview",
                contentHtml = "<p>Preview</p>",
                contentType = ContentType.ARTICLE,
                status = ItemStatus.UNREAD,
                isFavorite = true,
                isCachedOffline = true,
                publishedAt = "1h",
                createdAt = "2026-06-01T12:00:00Z",
                readProgress = 0.45,
                thumbnailMediaId = "thumb-live",
                duration = null,
                tags = listOf("security"),
            )
        val staleDeepMatch =
            liveEntry.copy(
                isFavorite = false,
                isCachedOffline = false,
                readProgress = 0.0,
                thumbnailMediaId = null,
                tags = emptyList(),
                contentText = "Preview with hidden deep keyword xylophone",
                contentHtml = "<p>Preview with hidden deep keyword xylophone</p>",
            )

        val merged =
            resolveMergedSearchResults(
                entries = listOf(liveEntry),
                normalizedQuery = "xylophone",
                deepSearchQuery = "xylophone",
                deepSearchResults = listOf(staleDeepMatch),
            )
        assertEquals(1, merged.size)
        val result = merged.single()
        assertTrue(result.isFavorite)
        assertTrue(result.isCachedOffline)
        assertEquals(0.45, result.readProgress, 1e-6)
        assertEquals("thumb-live", result.thumbnailMediaId)
        assertEquals(listOf("security"), result.tags)
        assertTrue(result.contentText?.contains("xylophone") == true)
    }

    @Test
    fun `ToggleArchive dismisses entry without flushing progress or logging Finished`() = runTest {
        database
            .dao()
            .upsertFeed(
                FeedRow(
                    id = "f-1",
                    title = "Feed",
                    url = "https://example.com/rss.xml",
                    siteUrl = null,
                    feedType = "rss",
                )
            )
        database.dao().upsertItem(sampleItem("i-flush", "Reader Article"))
        val inboxJob = collectInBackground(viewModel.inboxState)
        val loaded = viewModel.inboxState.first { it.allEntries.any { e -> e.id == "i-flush" } }
        val target = loaded.allEntries.first { it.id == "i-flush" }

        viewModel.dispatch(MainAction.ToggleArchive(entry = target, liveReadProgress = 0.99))
        viewModel.inboxState.first { state ->
            state.visibleEntries.none { it.id == "i-flush" }
        }
        viewModel.dispatch(MainAction.SelectFilter(InboxFilter.ARCHIVED))
        val dismissed =
            viewModel.inboxState.first { state ->
                state.activeFilter == InboxFilter.ARCHIVED &&
                    state.visibleEntries.any { it.id == "i-flush" }
            }
        val entry = dismissed.visibleEntries.first { it.id == "i-flush" }
        assertTrue(entry.isDismissed)
        assertFalse(entry.isFinished)
        assertEquals(0.0, entry.readProgress, 1e-6)
        inboxJob.cancel()
    }

    @Test
    fun `logging item number 1 with rankAfterLog shows status banner instead of zero-comparison sheet`() =
        runTest {
            val shellJob = collectInBackground(viewModel.shellState)
            val modalJob = collectInBackground(viewModel.modalState)
            viewModel.dispatch(
                MainAction.SubmitQuickLog(
                    kind = EntryKind.BOOK,
                    title = "Designing Data-Intensive Applications",
                    creatorsCsv = "Martin Kleppmann",
                    releaseYear = 2017,
                    status = ConsumptionStatus.CONSUMED,
                    notes = "",
                    addToWant = false,
                    rankAfterLog = true,
                )
            )
            val state =
                viewModel.shellState.first {
                    it.statusBanner?.contains("rank #1") == true
                }
            assertNull(viewModel.rankSessionState.value)
            assertTrue(state.statusBanner!!.contains("log at least 2 items to compare"))
            shellJob.cancel()
            modalJob.cancel()
        }

    @Test
    fun `orderedHeadingBlockIndices aligns 1-to-1 with extractPlainTextHeadings across blank and duplicate headings`() {
        val blocks =
            listOf(
                ArticleBlock.Heading(level = 2, html = "<span></span>"),
                ArticleBlock.Heading(level = 2, html = "Introduction"),
                ArticleBlock.Paragraph(html = "First section body."),
                ArticleBlock.Heading(level = 2, html = "Introduction"),
                ArticleBlock.Paragraph(html = "Repeated heading body."),
                ArticleBlock.Heading(level = 2, html = "Benchmarks"),
            )
        val headings = extractPlainTextHeadings(blocks)
        val targetBlockIndices = orderedHeadingBlockIndices(blocks)
        assertEquals(listOf("Introduction", "Benchmarks"), headings)
        assertEquals(listOf(1, 5), targetBlockIndices)
    }

    @Test
    fun `RocheNavController and popActionForTopKey model multi-layer navigation stacks`() {
        val controller = RocheNavController()
        assertEquals(listOf(RocheNavKey.Tab(AppTab.HOME)), controller.current())
        assertNull(popActionForTopKey(RocheNavKey.Tab(AppTab.HOME)))
        assertEquals(
            MainAction.SelectTab(AppTab.HOME),
            popActionForTopKey(RocheNavKey.Tab(AppTab.INBOX)),
        )

        controller.selectTab(AppTab.FEEDS)
        controller.filterByFeed("f-1")
        controller.openSearch()
        controller.openReader("entry-search-1")
        controller.openFullscreenPlayer("ep-1")
        val fullStack = controller.current()
        assertEquals(
            listOf(
                RocheNavKey.Tab(AppTab.HOME),
                RocheNavKey.Tab(AppTab.FEEDS),
                RocheNavKey.ScopedInbox(feedId = "f-1", tag = null),
                RocheNavKey.Search,
                RocheNavKey.Reader("entry-search-1"),
                RocheNavKey.FullscreenPlayer("ep-1"),
            ),
            fullStack,
        )
        assertEquals(MainAction.CloseFullscreenPlayer, popActionForTopKey(fullStack.last()))
        assertEquals(
            MainAction.NavigateBackFromScope,
            popActionForTopKey(RocheNavKey.ScopedInbox(feedId = "f-1", tag = null)),
        )
    }

    @Test
    fun `popActionForTopKey pops Reader back to Search and preserves searchQuery before Home`() =
        runTest {
            database
                .dao()
                .upsertFeed(
                    FeedRow(
                        id = "f-1",
                        title = "Feed",
                        url = "https://example.com/rss.xml",
                        siteUrl = null,
                        feedType = "rss",
                    )
                )
            database.dao().upsertItem(sampleItem("entry-search-1", "Navigation 3 Deep Dive"))
            val inboxJob = collectInBackground(viewModel.inboxState)
            val readerJob = collectInBackground(viewModel.readerState)
            val searchJob = collectInBackground(viewModel.searchState)
            viewModel.inboxState.first { it.allEntries.size == 1 }

            viewModel.dispatch(MainAction.SelectTab(AppTab.INBOX))
            viewModel.dispatch(MainAction.OpenSearch)
            viewModel.dispatch(MainAction.UpdateSearchQuery("Navigation"))
            viewModel.dispatch(MainAction.OpenReader("entry-search-1"))

            viewModel.readerState.first {
                it.activeTab == AppTab.INBOX &&
                    it.isSearchOpen &&
                    it.activeReaderEntry?.id == "entry-search-1"
            }
            val stackInReader = viewModel.navBackStack.value
            assertEquals(
                listOf(
                    RocheNavKey.Tab(AppTab.HOME),
                    RocheNavKey.Tab(AppTab.INBOX),
                    RocheNavKey.Search,
                    RocheNavKey.Reader("entry-search-1"),
                ),
                stackInReader,
            )

            val popReader = popActionForTopKey(stackInReader.last())
            assertEquals(MainAction.CloseReader, popReader)
            viewModel.dispatch(popReader!!)

            viewModel.readerState.first { it.activeReaderEntry == null && it.isSearchOpen }
            val backInSearchState = viewModel.searchState.first { it.isSearchOpen }
            val stackInSearch = viewModel.navBackStack.value
            assertEquals(
                listOf(
                    RocheNavKey.Tab(AppTab.HOME),
                    RocheNavKey.Tab(AppTab.INBOX),
                    RocheNavKey.Search,
                ),
                stackInSearch,
            )
            assertEquals("Navigation", backInSearchState.searchQuery)

            val popSearch = popActionForTopKey(stackInSearch.last())
            assertEquals(MainAction.CloseSearch, popSearch)
            viewModel.dispatch(popSearch!!)

            viewModel.searchState.first { !it.isSearchOpen }
            val stackInInbox = viewModel.navBackStack.value
            assertEquals(
                listOf(RocheNavKey.Tab(AppTab.HOME), RocheNavKey.Tab(AppTab.INBOX)),
                stackInInbox,
            )
            assertEquals(MainAction.SelectTab(AppTab.HOME), popActionForTopKey(stackInInbox.last()))

            inboxJob.cancel()
            readerJob.cancel()
            searchJob.cancel()
        }

    @Test
    fun `Coil bitmap dimension guard stays bounded at 2048px`() {
        assertEquals(2_048, MAX_BITMAP_DIMENSION_PX)
    }

    @Test
    fun `OpenCatalogCollection and OpenWantQueue clear scoped inbox state and preserve back lists`() =
        runTest {
            seedTwoScopedFeeds()
            val inboxJob = collectInBackground(viewModel.inboxState)
            val listsJob = collectInBackground(viewModel.listsState)
            val shellJob = collectInBackground(viewModel.shellState)
            viewModel.inboxState.first { it.allEntries.size == 2 }

            viewModel.dispatch(MainAction.SelectTab(AppTab.FEEDS))
            viewModel.dispatch(MainAction.FilterByFeed("f-1"))
            val scopedState =
                viewModel.inboxState.first {
                    it.selectedFeedId == "f-1" &&
                        it.visibleEntries.map(InboxEntry::id) == listOf("i-f1")
                }
            assertEquals(AppTab.FEEDS, scopedState.scopeOriginTab)

            assertEquals(
                setOf("i-f1", "i-f2"),
                scopedState.unscopedInboxEntries.map(InboxEntry::id).toSet(),
            )

            val realListId =
                viewModel.listsState
                    .first { it.catalog.lists.isNotEmpty() }
                    .catalog
                    .lists
                    .first()
                    .collectionId
            viewModel.dispatch(MainAction.OpenCatalogCollection(realListId))
            val customListShell =
                viewModel.shellState.first {
                    it.activeTab == AppTab.LISTS && it.selectedCatalogCollectionId == realListId
                }
            val customListState =
                viewModel.listsState.first { it.selectedCatalogCollectionId == realListId }
            assertNull(customListShell.selectedFeedId)
            assertNull(customListShell.selectedTag)
            assertNull(customListShell.scopeOriginTab)
            assertEquals(realListId, customListState.selectedCatalogCollectionId)
            assertEquals("lists:$realListId", listsDetailScrollKey(customListState))
            assertEquals(
                listOf(RocheNavKey.Tab(AppTab.HOME), RocheNavKey.Tab(AppTab.LISTS)),
                viewModel.navBackStack.value,
            )

            viewModel.dispatch(MainAction.FilterByTag("systems"))
            viewModel.shellState.first { it.selectedTag == "systems" }
            viewModel.dispatch(MainAction.OpenWantQueue("want-films"))
            assertWantQueueClearedScopeAndPreservedBuckets()
            inboxJob.cancel()
            listsJob.cancel()
            shellJob.cancel()
        }

    private suspend fun assertWantQueueClearedScopeAndPreservedBuckets() {
        val wantQueueShell =
            viewModel.shellState.first {
                it.activeTab == AppTab.QUEUE && it.selectedWantCollectionId == "want-films"
            }
        assertNull(wantQueueShell.selectedFeedId)
        assertNull(wantQueueShell.selectedTag)
        assertNull(wantQueueShell.scopeOriginTab)
        assertEquals("want-films", wantQueueShell.selectedWantCollectionId)

        val scopedKey = RocheNavKey.ScopedInbox(feedId = "f-1", tag = null)
        val inboxAfter = viewModel.inboxState.first { it.selectedTag == null }
        val precomputedScoped = inboxAfter.entriesForScope(scopedKey.feedId, scopedKey.tag)
        assertEquals(listOf("i-f1"), precomputedScoped.map(InboxEntry::id))
        assertEquals(
            setOf("i-f1", "i-f2"),
            inboxAfter.entriesForScope(null, null).map(InboxEntry::id).toSet(),
        )
    }

    @Test
    fun `OpenReader forceArticleView and PlayAudioEntry transition cleanly between Player and Reader`() =
        runTest {
            seedAudioEpisode("ep-nav-1")
            val inboxJob = collectInBackground(viewModel.inboxState)
            val shellJob = collectInBackground(viewModel.shellState)
            val readerJob = collectInBackground(viewModel.readerState)
            viewModel.inboxState.first { it.allEntries.size == 1 }

            viewModel.dispatch(MainAction.OpenReader("ep-nav-1"))
            viewModel.playerState.first { it.currentEntryId == "ep-nav-1" && !it.isBuffering }
            viewModel.shellState.first { it.isPlayerFullscreenOpen }
            viewModel.playerController.cancelAutoTickerForTest()
            assertNull(viewModel.readerState.value.selectedReaderEntryId)
            assertEquals(
                listOf(RocheNavKey.Tab(AppTab.HOME), RocheNavKey.FullscreenPlayer("ep-nav-1")),
                viewModel.navBackStack.value,
            )

            viewModel.dispatch(MainAction.SeekPlayerToMs(45_000L))
            viewModel.playerState.first { it.positionMs == 45_000L }

            viewModel.dispatch(MainAction.OpenReader("ep-nav-1", forceArticleView = true))
            viewModel.shellState.first { !it.isPlayerFullscreenOpen }
            viewModel.readerState.first { it.selectedReaderEntryId == "ep-nav-1" }
            assertTrue(viewModel.playerState.value.isPlaying)
            assertEquals(45_000L, viewModel.playerState.value.positionMs)
            assertEquals(
                listOf(RocheNavKey.Tab(AppTab.HOME), RocheNavKey.Reader("ep-nav-1")),
                viewModel.navBackStack.value,
            )

            viewModel.dispatch(MainAction.PlayAudioEntry("ep-nav-1", openFullscreen = true))
            viewModel.shellState.first { it.isPlayerFullscreenOpen }
            viewModel.readerState.first { it.selectedReaderEntryId == null }
            val playerStack = viewModel.navBackStack.value
            assertEquals(
                listOf(RocheNavKey.Tab(AppTab.HOME), RocheNavKey.FullscreenPlayer("ep-nav-1")),
                playerStack,
            )

            viewModel.dispatch(popActionForTopKey(playerStack.last())!!)
            viewModel.shellState.first { !it.isPlayerFullscreenOpen }
            assertEquals(
                listOf(RocheNavKey.Tab(AppTab.HOME)),
                viewModel.navBackStack.value,
            )
            inboxJob.cancel()
            shellJob.cancel()
            readerJob.cancel()
        }

    @Test
    fun `SavedStateHandle navigation restoration and SavedScrollStateSnapshot survive process death`() =
        runTest {
            seedTwoScopedFeeds()
            val deepBody = "Lead paragraph. " + "x".repeat(4_000) + " RestoredFullBodyToken55."
            database
                .dao()
                .upsertItem(
                    sampleItem("i-f1", "Systems Article", feedId = "f-1")
                        .copy(contentText = deepBody, contentHtml = "<p>$deepBody</p>")
                )
            val inboxJob1 = collectInBackground(viewModel.inboxState)
            val readerJob1 = collectInBackground(viewModel.readerState)
            viewModel.inboxState.first { it.allEntries.size == 2 }

            viewModel.dispatch(MainAction.SelectTab(AppTab.FEEDS))
            viewModel.dispatch(MainAction.FilterByFeed("f-1"))
            viewModel.dispatch(MainAction.OpenSearch)
            viewModel.dispatch(MainAction.UpdateSearchQuery("RestoredFullBodyToken55"))
            viewModel.dispatch(MainAction.OpenReader("i-f1"))
            viewModel.readerState.first {
                it.activeReaderEntry?.contentText?.contains("RestoredFullBodyToken55") == true
            }
            val savedState = viewModel.currentSavedNavigationState()
            inboxJob1.cancel()
            readerJob1.cancel()

            verifyRestoredViewModel(savedState)
            verifyDeletedReaderPruned()
            verifyNavControllerAndScrollSnapshot()
        }

    private suspend fun kotlinx.coroutines.test.TestScope.verifyRestoredViewModel(
        savedState: SavedNavigationUiState
    ) {
        val snapshotGate = CompletableDeferred<Unit>()
        val coldRepo =
            mockRepository(
                database = database,
                settings = settings,
                transport = { HttpResponse(statusCode = 200, body = "{}") },
                beforeDomainLoad = { snapshotGate.await() },
                dispatchers = testDispatchers(testDispatcher),
            )
        val recreatedVm =
            MainViewModel(
                repository = coldRepo,
                settingsRepository = settings,
                initialSavedNavigationState = savedState,
            )
        try {
            assertTrue(recreatedVm.shellState.value.isInitialLoading)
            assertEquals(
                listOf(
                    RocheNavKey.Tab(AppTab.HOME),
                    RocheNavKey.Tab(AppTab.FEEDS),
                    RocheNavKey.ScopedInbox(feedId = "f-1", tag = null),
                    RocheNavKey.Search,
                    RocheNavKey.Reader("i-f1"),
                ),
                recreatedVm.navBackStack.value,
            )

            val shellJob = collectInBackground(recreatedVm.shellState)
            val readerJob = collectInBackground(recreatedVm.readerState)
            val searchJob = collectInBackground(recreatedVm.searchState)
            snapshotGate.complete(Unit)
            val hydratedShell = recreatedVm.shellState.first { !it.isInitialLoading }
            recreatedVm.readerState.first {
                it.activeReaderEntry?.contentText?.contains("RestoredFullBodyToken55") == true
            }
            recreatedVm.searchState.first { it.searchResults.any { hit -> hit.id == "i-f1" } }
            assertEquals(AppTab.FEEDS, hydratedShell.scopeOriginTab)
            assertEquals("f-1", hydratedShell.selectedFeedId)
            shellJob.cancel()
            readerJob.cancel()
            searchJob.cancel()
        } finally {
            snapshotGate.complete(Unit)
            recreatedVm.playerController.releaseController()
            recreatedVm.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    private suspend fun kotlinx.coroutines.test.TestScope.verifyDeletedReaderPruned() {
        val staleSaved =
            SavedNavigationUiState(
                backStack =
                    listOf(
                        RocheNavKey.Tab(AppTab.HOME),
                        RocheNavKey.Tab(AppTab.FEEDS),
                        RocheNavKey.ScopedInbox(feedId = "missing-feed-id", tag = null),
                        RocheNavKey.Reader("missing-entry-id"),
                    )
            )
        val coldRepo =
            mockRepository(
                database = database,
                settings = settings,
                transport = { HttpResponse(statusCode = 200, body = "{}") },
                dispatchers = testDispatchers(testDispatcher),
            )
        val staleVm =
            MainViewModel(
                repository = coldRepo,
                settingsRepository = settings,
                initialSavedNavigationState = staleSaved,
            )
        try {
            val shellJob = collectInBackground(staleVm.shellState)
            val readerJob = collectInBackground(staleVm.readerState)
            val reconciledShell =
                staleVm.shellState.first { !it.isInitialLoading && it.selectedFeedId == null }
            staleVm.readerState.first { it.selectedReaderEntryId == null }
            assertNull(reconciledShell.scopeOriginTab)
            shellJob.cancel()
            readerJob.cancel()
        } finally {
            staleVm.playerController.releaseController()
            staleVm.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    private fun verifyNavControllerAndScrollSnapshot() {
        val nav = RocheNavController()
        nav.selectTab(AppTab.FEEDS)
        nav.filterByFeed("f-1")
        assertEquals(
            listOf(
                RocheNavKey.Tab(AppTab.HOME),
                RocheNavKey.Tab(AppTab.FEEDS),
                RocheNavKey.ScopedInbox(feedId = "f-1", tag = null),
            ),
            nav.current(),
        )

        val holder =
            MainScrollStateHolder(
                initialLazyPositions = mapOf("inbox:ALL" to (12 to 48)),
                initialScrollOffsets = mapOf("home" to 320),
            )
        val encoded =
            kotlinx.serialization.json.Json.encodeToString(
                SavedScrollStateSnapshot.serializer(),
                holder.toSavedSnapshot(),
            )
        val decoded =
            MainScrollStateHolder.fromSavedSnapshot(
                kotlinx.serialization.json.Json.decodeFromString(
                    SavedScrollStateSnapshot.serializer(),
                    encoded,
                )
            )
        assertEquals(12, decoded.lazyListState("inbox:ALL").firstVisibleItemIndex)
        assertEquals(48, decoded.lazyListState("inbox:ALL").firstVisibleItemScrollOffset)
        assertEquals(320, decoded.scrollState("home").value)
    }

    private suspend fun seedTwoScopedFeeds() {
        database
            .dao()
            .upsertFeeds(
                listOf(
                    FeedRow(
                        id = "f-1",
                        title = "Systems Weekly",
                        url = "https://a.test/rss",
                        siteUrl = null,
                        feedType = "rss",
                    ),
                    FeedRow(
                        id = "f-2",
                        title = "Compiler Notes",
                        url = "https://b.test/rss",
                        siteUrl = null,
                        feedType = "rss",
                    ),
                )
            )
        database
            .dao()
            .upsertItems(
                listOf(
                    sampleItem("i-f1", "Systems Article", feedId = "f-1"),
                    sampleItem("i-f2", "Compiler Article", feedId = "f-2"),
                )
            )
    }

    private suspend fun seedAudioEpisode(id: String) {
        database
            .dao()
            .upsertFeed(
                FeedRow(
                    id = "f-1",
                    title = "Podcast Feed",
                    url = "https://pod.example.com/rss.xml",
                    siteUrl = null,
                    feedType = "podcast",
                )
            )
        database
            .dao()
            .upsertItem(
                sampleItem(id, "Podcast Episode")
                    .copy(
                        contentType = "audio",
                        audioUrl = "https://pod.example.com/$id.mp3",
                        duration = "10:00",
                        contentHtml = "<p>Episode show notes</p>",
                    )
            )
    }

    private fun sampleItem(id: String, title: String, feedId: String = "f-1") =
        InboxItemRow(
            id = id,
            feedId = feedId,
            feedTitle = "Feed",
            title = title,
            url = "https://example.com/$id",
            author = null,
            summary = "Summary",
            contentText = "Body",
            contentHtml = "<p>Body</p>",
            contentType = "article",
            status = "unread",
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-06-01T12:00:00Z",
            createdAt = "2026-06-01T12:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = null,
        )
}
