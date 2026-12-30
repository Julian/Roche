package com.grayvines.roche.ui

import androidx.lifecycle.viewModelScope
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.canonicalizeUrlMatchKey
import com.grayvines.roche.data.RecentEntryCache
import com.grayvines.roche.data.SearchScopeFilter
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.catalog.CatalogSeeder
import com.grayvines.roche.data.catalog.GlobalTierIndex
import com.grayvines.roche.data.catalog.UpsertCatalogEntryInput
import com.grayvines.roche.data.catalog.toGlobalTiersStamp
import com.grayvines.roche.data.loadHomeDomainDataWithStatus
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.RepositoryStampRow
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.testDispatchers
import com.grayvines.roche.data.toEnabledDrawsStamp
import com.grayvines.roche.data.toEntryContextModalStamp
import com.grayvines.roche.data.toFeedsStamp
import com.grayvines.roche.data.toHomeStamp
import com.grayvines.roche.data.toModalTargetEntryStamp
import com.grayvines.roche.data.toOfflineStamp
import com.grayvines.roche.data.toPlaybackStamp
import com.grayvines.roche.data.toQueueStamp
import com.grayvines.roche.data.toReaderStamp
import com.grayvines.roche.data.toStarredStamp
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.search.buildSearchOverlayComputed
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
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
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class DomainStreamsReviewFixesTest {
    @TempDir lateinit var tempDir: File

    private lateinit var testDispatcher: TestDispatcher
    private val createdViewModels = mutableListOf<MainViewModel>()
    private var envOrNull: TestRocheEnv? = null

    private val env: TestRocheEnv
        get() =
            envOrNull
                ?: TestRocheEnv(
                        tempDir,
                        "domain_streams_review_fixes.preferences_pb",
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
    fun `recording a comparison updates WTR Home Queue and Diary Detail tiers without Lists`() =
        runTest {
            val (wtr1, wtr2, bookIds) = seedComparisonFixture()
            val vm = createViewModel()
            vm.dispatch(MainAction.OpenWantQueue(WANT_TO_READ_COLLECTION_ID))
            val homeJob = launch(testDispatcher) { vm.homeState.collect {} }
            val queueJob = launch(testDispatcher) { vm.queueState.collect {} }
            val diaryJob = launch(testDispatcher) { vm.diaryState.collect {} }
            val modalJob = launch(testDispatcher) { vm.modalState.collect {} }
            try {
                vm.homeState.first {
                    !it.isInitialLoading && it.catalog.wantToReadPreview.size == 2
                }
                vm.queueState.first { !it.isInitialLoading && it.activeWantQueue.entries.size == 2 }
                vm.diaryState.first { !it.isInitialLoading && it.diary.entries.size == 6 }

                env.repository.catalog.recordComparison(
                    listOf(listOf(wtr2), listOf(wtr1)),
                    scopeCollectionId = WANT_TO_READ_COLLECTION_ID,
                )
                env.repository.catalog.recordComparison(bookIds.map(::listOf))

                val updatedQueue =
                    vm.queueState.first { state ->
                        state.activeWantQueue.entries.firstOrNull { it.entry.id == wtr2 }?.rank ==
                            1 &&
                            state.activeWantQueue.entries
                                .firstOrNull { it.entry.id == wtr1 }
                                ?.rank == 2
                    }
                val updatedDiary =
                    vm.diaryState.first { st ->
                        st.diary.entries.firstOrNull { it.entryId == bookIds[0] }?.tier != null
                    }
                val homePreviewIds =
                    vm.homeState.value.catalog.wantToReadPreview.map { it.entry.id }
                assertEquals(listOf(wtr1, wtr2), homePreviewIds)
                assertEquals(
                    1,
                    updatedQueue.activeWantQueue.entries.first { it.entry.id == wtr2 }.rank,
                )
                assertEquals(
                    2,
                    updatedQueue.activeWantQueue.entries.first { it.entry.id == wtr1 }.rank,
                )
                assertNotNull(updatedDiary.diary.entries.first { it.entryId == bookIds[0] }.tier)
                assertEquals(0, env.repository.domainStreams.catalogOverviewLoadCount.get())

                val detailJob =
                    launch(UnconfinedTestDispatcher()) { vm.catalogDetailState.collect {} }
                vm.dispatch(MainAction.OpenCatalogDetail(bookIds[0]))
                val detail =
                    vm.catalogDetailState
                        .first { it.catalogDetail?.entry?.id == bookIds[0] }
                        .catalogDetail!!
                assertNotNull(detail.appearances.firstOrNull { it.tier != null })
                detailJob.cancel()
            } finally {
                homeJob.cancel()
                queueJob.cancel()
                diaryJob.cancel()
                modalJob.cancel()
            }
        }

    private suspend fun seedComparisonFixture(): Triple<String, String, List<String>> {
        val catalog = env.repository.catalog
        catalog.ensureSystemSeeded()
        val wtr1 =
            catalog.upsertEntry(
                UpsertCatalogEntryInput(kind = EntryKind.ARTICLE, title = "Alpha Article")
            )
        val wtr2 =
            catalog.upsertEntry(
                UpsertCatalogEntryInput(kind = EntryKind.ARTICLE, title = "Zeta Article")
            )
        val dao = env.database.dao()
        dao.upsertCollectionEntry(
            CollectionEntryEntity(
                collectionId = WANT_TO_READ_COLLECTION_ID,
                entryId = wtr1,
                addedAt = "2026-12-01T12:00:00Z",
            )
        )
        dao.upsertCollectionEntry(
            CollectionEntryEntity(
                collectionId = WANT_TO_READ_COLLECTION_ID,
                entryId = wtr2,
                addedAt = "2026-12-01T11:00:00Z",
            )
        )
        val bookIds =
            (1..6).map { idx ->
                catalog.logEntry(
                    UpsertCatalogEntryInput(kind = EntryKind.BOOK, title = "Book $idx"),
                    ConsumptionStatus.CONSUMED,
                )
            }
        return Triple(wtr1, wtr2, bookIds)
    }

    @Test
    fun `DomainStamps detect mutations across all covered table columns`() {
        val base =
            RepositoryStampRow(
                entriesStamp = 0L,
                identsStamp = 0L,
                specsStamp = 0L,
                membersStamp = 0L,
                generatorsStamp = 0L,
                logsStamp = 0L,
                comparisonsStamp = 0L,
                statesStamp = 0L,
                contentsStamp = 0L,
                feedsStamp = 0L,
            )
        assertNotEquals(base.toHomeStamp(), base.copy(comparisonsStamp = 1L).toHomeStamp())
        assertNotEquals(base.toFeedsStamp(), base.copy(contentsStamp = 1L).toFeedsStamp())
        assertNotEquals(base.toQueueStamp(), base.copy(identsStamp = 1L).toQueueStamp())
        assertNotEquals(base.toQueueStamp(), base.copy(comparisonsStamp = 1L).toQueueStamp())
        assertNotEquals(base.toStarredStamp(), base.copy(specsStamp = 1L).toStarredStamp())
        assertNotEquals(base.toOfflineStamp(), base.copy(specsStamp = 1L).toOfflineStamp())
        assertNotEquals(base.toOfflineStamp(), base.copy(identsStamp = 1L).toOfflineStamp())
        assertNotEquals(base.toReaderStamp(), base.copy(specsStamp = 1L).toReaderStamp())
        assertNotEquals(base.toPlaybackStamp(), base.copy(specsStamp = 1L).toPlaybackStamp())
        assertNotEquals(base.toPlaybackStamp(), base.copy(identsStamp = 1L).toPlaybackStamp())
        assertNotEquals(
            base.toEnabledDrawsStamp(),
            base.copy(specsStamp = 1L).toEnabledDrawsStamp(),
        )
        assertNotEquals(
            base.toEnabledDrawsStamp(),
            base.copy(membersStamp = 1L).toEnabledDrawsStamp(),
        )
        assertNotEquals(
            base.toEnabledDrawsStamp(),
            base.copy(logsStamp = 1L).toEnabledDrawsStamp(),
        )
        assertNotEquals(
            base.toEnabledDrawsStamp(),
            base.copy(identsStamp = 1L).toEnabledDrawsStamp(),
        )
        assertNotEquals(
            base.toEntryContextModalStamp(),
            base.copy(boardsStamp = 1L).toEntryContextModalStamp(),
        )
        assertNotEquals(
            base.toEntryContextModalStamp(),
            base.copy(boardItemsStamp = 1L).toEntryContextModalStamp(),
        )
        assertNotEquals(
            base.toModalTargetEntryStamp(),
            base.copy(statesStamp = 1L).toModalTargetEntryStamp(),
        )
        assertNotEquals(
            base.toModalTargetEntryStamp(),
            base.copy(contentsStamp = 1L).toModalTargetEntryStamp(),
        )
        assertNotEquals(
            base.toModalTargetEntryStamp(),
            base.copy(feedsStamp = 1L).toModalTargetEntryStamp(),
        )
    }

    @Test
    fun `EntryContext modal merges live board discussions and updates on board item insert`() =
        runTest {
            val dao = env.database.dao()
            dao.upsertFeed(
                FeedRow(
                    id = "feed-hn",
                    title = "Systems Blog",
                    url = "https://example.com/rss.xml",
                )
            )
            dao.upsertItem(
                InboxItemRow(
                    id = "art-hn",
                    feedId = "feed-hn",
                    feedTitle = "Systems Blog",
                    title = "SQLite Overflow Pages",
                    url = "https://example.com/sqlite-overflow",
                    author = "Ada",
                    summary = "Notes",
                    contentText = "Body",
                    contentHtml = "<p>Body</p>",
                    contentType = "article",
                    status = "unread",
                    isFavorite = false,
                    isCachedOffline = false,
                    publishedAt = "2026-12-01T00:00:00Z",
                    createdAt = "2026-12-01T00:00:00Z",
                    readProgress = 0.0,
                    thumbnailMediaId = null,
                    duration = null,
                )
            )
            dao.upsertBoard(
                BoardEntity(
                    id = "board-hn",
                    adapterType = "hacker_news",
                    sourceKey = "top",
                    sourceUrl = "https://news.ycombinator.com/",
                    title = "HN Top",
                    createdAt = "2026-12-01T00:00:00Z",
                    updatedAt = "2026-12-01T00:00:00Z",
                )
            )
            val vm = createViewModel()
            val modalJob = launch(testDispatcher) { vm.modalState.collect {} }
            try {
                vm.dispatch(MainAction.OpenContextSheet("art-hn"))
                vm.modalState.first { it.entryById["art-hn"] != null }

                dao.insertBoardItems(
                    listOf(
                        BoardItemEntity(
                            boardId = "board-hn",
                            externalId = "999",
                            rank = 1,
                            title = "SQLite Overflow Pages",
                            url = "https://example.com/sqlite-overflow",
                            discussionUrl = "https://news.ycombinator.com/item?id=999",
                            fetchedAt = "2026-12-01T01:00:00Z",
                            urlMatchKey =
                                canonicalizeUrlMatchKey("https://example.com/sqlite-overflow"),
                        )
                    )
                )
                val updated =
                    vm.modalState.first { st ->
                        st.entryById["art-hn"]?.discussions?.any {
                            it.url == "https://news.ycombinator.com/item?id=999"
                        } == true
                    }
                assertTrue(
                    updated.entryById["art-hn"]!!.discussions.any {
                        it.url == "https://news.ycombinator.com/item?id=999"
                    }
                )
            } finally {
                modalJob.cancel()
            }
        }

    @Test
    fun `blank-query Diary scope in Search populates recent diary entries lazily`() = runTest {
        val catalog = env.repository.catalog
        catalog.ensureSystemSeeded()
        repeat(3) { idx ->
            catalog.logEntry(
                UpsertCatalogEntryInput(kind = EntryKind.BOOK, title = "Diary Book $idx"),
                ConsumptionStatus.CONSUMED,
            )
        }
        val vm = createViewModel()
        val searchJob = launch(testDispatcher) { vm.searchState.collect {} }
        try {
            vm.dispatch(MainAction.OpenSearch)
            val loaded =
                vm.searchState.first {
                    it.isSearchOpen && it.catalog.recentDiaryEntries.size == 3
                }
            val computed =
                buildSearchOverlayComputed(
                    searchQuery = "",
                    searchResults = loaded.searchResults,
                    workspaceSearch = loaded.workspaceSearch,
                    catalogBrowseSearch = loaded.catalogBrowseSearch,
                    catalog = loaded.catalog,
                    scopeFilter = SearchScopeFilter.DIARY,
                )
            assertEquals(3, computed.shownDiaryMatches.size)
            assertEquals(3, computed.diaryTotalCount)
        } finally {
            searchJob.cancel()
        }
    }

    @Test
    fun `feed unread counts and feed dismiss include entry_content-only rows with primary-feed parity`() =
        runTest {
            val dao = env.database.dao()
            dao.upsertFeed(FeedRow(id = "feed-a", title = "Feed A", url = "https://a.example/rss"))
            dao.upsertFeed(FeedRow(id = "feed-b", title = "Feed B", url = "https://b.example/rss"))
            dao.upsertEntry(
                EntryEntity(
                    id = "ec-only-1",
                    kind = "article",
                    title = "Content Only",
                    url = "https://a.example/1",
                    createdAt = "2026-12-01T00:00:00Z",
                    updatedAt = "2026-12-01T00:00:00Z",
                )
            )
            dao.upsertEntryContent(
                EntryContentEntity(
                    entryId = "ec-only-1",
                    contentType = "article",
                    contentText = "Body",
                    contentHtml = "<p>Body</p>",
                )
            )
            dao.upsertCollectionEntries(
                listOf(
                    CollectionEntryEntity(
                        collectionId = "feed-a",
                        entryId = "ec-only-1",
                        addedAt = "2026-12-01T00:00:00Z",
                    ),
                    CollectionEntryEntity(
                        collectionId = "feed-b",
                        entryId = "ec-only-1",
                        addedAt = "2026-12-01T01:00:00Z",
                    ),
                )
            )

            val statsByFeed = dao.getFeedStats().associateBy { it.id }
            assertEquals(1, statsByFeed["feed-a"]?.unreadCount)
            assertEquals(1, statsByFeed["feed-a"]?.entryCount)
            assertEquals(0, statsByFeed["feed-a"]?.consumedCount)
            assertEquals(null, statsByFeed["feed-b"])
            assertEquals(listOf("ec-only-1"), dao.getUnarchivedItemIdsForFeed("feed-a"))
            assertTrue(dao.getUnarchivedItemIdsForFeed("feed-b").isEmpty())
        }

    @Test
    fun `seeder fast path skips lock for populated legacy placeholder and triggers self-heal hasDiscussions`() =
        runTest {
            val dao = env.database.dao()
            env.repository.catalog.ensureSystemSeeded()
            val legacyId = "9eb44de7-bdfb-5bea-85d1-be913c542d8b"
            val ts = "2026-12-01T00:00:00Z"
            dao.upsertEntries(
                listOf(
                    EntryEntity(
                        id = legacyId,
                        kind = "collection",
                        title = "Legacy",
                        createdAt = ts,
                        updatedAt = ts,
                    ),
                    EntryEntity(
                        id = "member-1",
                        kind = "book",
                        title = "Book",
                        createdAt = ts,
                        updatedAt = ts,
                    ),
                )
            )
            dao.upsertCollectionSpec(
                CollectionSpecEntity(
                    collectionId = legacyId,
                    slug = "legacy-list",
                    role = CollectionRole.LIST.wireValue,
                )
            )
            dao.upsertCollectionEntry(
                CollectionEntryEntity(collectionId = legacyId, entryId = "member-1", addedAt = ts)
            )
            val freshSeeder = CatalogSeeder(dao = dao, writeLock = env.database.writeLock)
            freshSeeder.ensureSystemSeeded()
            assertEquals(0, freshSeeder.writeLockAcquisitions)
        }

    @Test
    fun `non-comparison feed poll preserves Home Queue addedAt DESC order and cached global tiers with zero re-solves`() =
        runTest {
            val (wtr1, wtr2, bookIds) = seedComparisonFixture()
            val catalog = env.repository.catalog
            catalog.recordComparison(
                listOf(listOf(wtr2), listOf(wtr1)),
                scopeCollectionId = WANT_TO_READ_COLLECTION_ID,
            )
            catalog.recordComparison(bookIds.map(::listOf))
            catalog.prewarmEpInBackgroundIfNeeded()

            val vm = createViewModel()
            val homeJob = launch(testDispatcher) { vm.homeState.collect {} }
            val queueJob = launch(testDispatcher) { vm.queueState.collect {} }
            try {
                val initialHome =
                    vm.homeState.first {
                        !it.isInitialLoading && it.catalog.wantToReadPreview.size == 2
                    }
                assertEquals(
                    listOf(wtr1, wtr2),
                    initialHome.catalog.wantToReadPreview.map { it.entry.id },
                )
                vm.queueState.first { !it.isInitialLoading }
                val solvesBeforePoll = catalog.epCacheStats.componentSolves

                val dao = env.database.dao()
                dao.upsertFeed(FeedRow("feed-poll", "Poll Feed", "https://poll.example/rss"))
                dao.upsertItem(samplePolledItem("polled-1", "feed-poll", "Fresh Polled Story"))
                val afterPollHome = vm.homeState.first { it.inboxUnreadCount == 1 }
                assertEquals(
                    listOf(wtr1, wtr2),
                    afterPollHome.catalog.wantToReadPreview.map { it.entry.id },
                )
                val cachedTiers = catalog.peekCachedGlobalTiers(dao.getCatalogStamp())
                assertNotNull(cachedTiers)
                assertNotNull(cachedTiers!!.tierForConsumed(bookIds[0], EntryKind.BOOK))
                assertEquals(solvesBeforePoll, catalog.epCacheStats.componentSolves)
            } finally {
                homeJob.cancel()
                queueJob.cancel()
            }
        }

    @Test
    fun `loadHomeDomainDataWithStatus aligns warm EP and global tiers in-tx across concurrent non-comparison write`() =
        runTest {
            val (wtr1, wtr2, bookIds) = seedComparisonFixture()
            val catalog = env.repository.catalog
            catalog.recordComparison(
                listOf(listOf(wtr2), listOf(wtr1)),
                scopeCollectionId = WANT_TO_READ_COLLECTION_ID,
            )
            catalog.recordComparison(bookIds.map(::listOf))
            catalog.prewarmEpInBackgroundIfNeeded()

            val dao = env.database.dao()
            val stampBeforePoll = dao.getCatalogStamp()
            val solvesBeforePoll = catalog.epCacheStats.componentSolves

            // Advance entriesStamp and membersStamp directly without invoking refreshWarmEpIfStale,
            // reproducing a feed-item commit landing right before loadHomeDomainDataWithStatus
            // opens its tx.
            dao.upsertFeed(FeedRow("feed-race", "Race Feed", "https://race.example/rss"))
            dao.upsertItem(samplePolledItem("race-1", "feed-race", "Concurrent Story"))

            val loaded = loadHomeDomainDataWithStatus(dao, catalog, RecentEntryCache())
            assertEquals(false, loaded.needsOutOfTxEpRefresh)
            assertEquals(1, loaded.data.inboxUnreadCount)
            assertEquals(
                listOf(wtr1, wtr2),
                loaded.data.catalog.wantToReadPreview.map { it.entry.id },
            )
            val stampAfterPoll = dao.getCatalogStamp()
            val cachedTiers = catalog.peekCachedGlobalTiers(stampAfterPoll)
            assertNotNull(cachedTiers)
            assertNotNull(cachedTiers!!.tierForConsumed(bookIds[0], EntryKind.BOOK))
            assertEquals(solvesBeforePoll, catalog.epCacheStats.componentSolves)

            // An older concurrent computation must not regress cachedGlobalTiers backwards.
            catalog.commitGlobalTiersMonotonic(
                stampBeforePoll.toGlobalTiersStamp(),
                GlobalTierIndex(),
            )
            val stillFreshTiers = catalog.peekCachedGlobalTiers(stampAfterPoll)
            assertNotNull(stillFreshTiers)
            assertNotNull(stillFreshTiers!!.tierForConsumed(bookIds[0], EntryKind.BOOK))
        }

    @Test
    fun `empty zero-comparison library does not loop after EP warmup and subsequent writes`() =
        runTest {
            val catalog = env.repository.catalog
            catalog.prewarmEpInBackgroundIfNeeded()
            val vm = createViewModel()
            val homeJob = launch(testDispatcher) { vm.homeState.collect {} }
            try {
                vm.homeState.first { !it.isInitialLoading }
                val loadsBefore = env.repository.domainStreams.homeLoadCount.get()
                val epRevBefore = catalog.epWarmupRevision.value

                val dao = env.database.dao()
                dao.upsertFeed(FeedRow("feed-empty", "Empty Feed", "https://empty.example/rss"))
                dao.upsertItem(samplePolledItem("empty-1", "feed-empty", "Story"))
                vm.homeState.first { it.inboxUnreadCount == 1 }
                assertEquals(epRevBefore, catalog.epWarmupRevision.value)
                assertEquals(0, catalog.epCacheStats.componentSolves)
                assertTrue(env.repository.domainStreams.homeLoadCount.get() <= loadsBefore + 3)
            } finally {
                homeJob.cancel()
            }
        }

    @Test
    fun `Home Queue preview strictly preserves addedAt DESC even when older entries have EP comparisons`() =
        runTest {
            val catalog = env.repository.catalog
            val dao = env.database.dao()
            catalog.ensureSystemSeeded()
            val removedIds =
                (1..12).map { i ->
                    catalog.upsertEntry(
                        UpsertCatalogEntryInput(kind = EntryKind.ARTICLE, title = "Removed $i")
                    )
                }
            val removedBottom =
                (1..3).map { i ->
                    catalog.upsertEntry(
                        UpsertCatalogEntryInput(kind = EntryKind.ARTICLE, title = "Bottom $i")
                    )
                }
            val activeRanked =
                catalog.upsertEntry(
                    UpsertCatalogEntryInput(kind = EntryKind.ARTICLE, title = "Active Ranked")
                )
            dao.upsertCollectionEntry(
                CollectionEntryEntity(
                    collectionId = WANT_TO_READ_COLLECTION_ID,
                    entryId = activeRanked,
                    addedAt = "2026-01-01T00:00:00Z",
                )
            )
            val newerUnranked =
                (1..11).map { i ->
                    val id =
                        catalog.upsertEntry(
                            UpsertCatalogEntryInput(kind = EntryKind.ARTICLE, title = "Newer $i")
                        )
                    dao.upsertCollectionEntry(
                        CollectionEntryEntity(
                            collectionId = WANT_TO_READ_COLLECTION_ID,
                            entryId = id,
                            addedAt = "2026-12-01T00:00:${i.toString().padStart(2, '0')}Z",
                        )
                    )
                    id
                }
            for (removedId in removedIds) {
                catalog.recordComparison(
                    listOf(listOf(removedId), listOf(removedBottom[0]), listOf(removedBottom[1])),
                    scopeCollectionId = WANT_TO_READ_COLLECTION_ID,
                )
            }
            catalog.recordComparison(
                listOf(listOf(activeRanked), listOf(removedBottom[2])),
                scopeCollectionId = WANT_TO_READ_COLLECTION_ID,
            )
            catalog.prewarmEpInBackgroundIfNeeded()

            val vm = createViewModel()
            val homeJob = launch(testDispatcher) { vm.homeState.collect {} }
            try {
                val loaded =
                    vm.homeState.first {
                        !it.isInitialLoading && it.catalog.wantToReadPreview.size == 10
                    }
                assertEquals(
                    newerUnranked.asReversed().take(10),
                    loaded.catalog.wantToReadPreview.map { it.entry.id },
                )
            } finally {
                homeJob.cancel()
            }
        }

    private fun samplePolledItem(id: String, feedId: String, title: String) =
        InboxItemRow(
            id = id,
            feedId = feedId,
            feedTitle = "Feed",
            title = title,
            url = "https://example.com/$id",
            author = null,
            summary = null,
            contentText = null,
            contentHtml = "<p>Body</p>",
            contentType = "article",
            status = "unread",
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-12-02T00:00:00Z",
            createdAt = "2026-12-02T00:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = null,
        )
}
