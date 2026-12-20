package com.grayvines.roche.ui

import androidx.lifecycle.viewModelScope
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.catalog.UpsertCatalogEntryInput
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.InboxFormatFilter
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
class ColdStartNarrowStreamsTest {
    @TempDir lateinit var tempDir: File

    private val createdViewModels = mutableListOf<MainViewModel>()
    private var envOrNull: TestRocheEnv? = null

    private val env: TestRocheEnv
        get() =
            envOrNull
                ?: TestRocheEnv(tempDir, "cold_start_narrow_streams.preferences_pb").also {
                    envOrNull = it
                }

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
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
    fun `cold start to Home emits Shell and Home without running Boards, Diary, Catalog Overview, or EP`() =
        runTest {
            seedRichMultiDomainLibrary(unreadCount = 25, dismissedCount = 120)
            val vm = createViewModel()

            val shellJob = launch(UnconfinedTestDispatcher()) { vm.shellState.collect {} }
            val homeJob = launch(UnconfinedTestDispatcher()) { vm.homeState.collect {} }
            val modalJob = launch(UnconfinedTestDispatcher()) { vm.modalState.collect {} }
            try {
                val shell = vm.shellState.first { !it.isInitialLoading }
                val home = vm.homeState.first { !it.isInitialLoading }

                assertEquals(25, shell.inboxUnreadCount)
                assertEquals(25, home.inboxUnreadCount)
                assertTrue(
                    home.allEntries.size <= 35,
                    "Home must hydrate a bounded slice, got ${home.allEntries.size}",
                )
                assertTrue(home.catalog.wantToReadPreview.isNotEmpty())

                assertEquals(
                    0,
                    env.repository.snapshotStream.unifiedSnapshotLoader.unifiedTxCount,
                    "Monolithic UnifiedSnapshotLoader must never run on cold start",
                )
                assertEquals(
                    0,
                    env.repository.domainStreams.boardsProjectionLoadCount.get(),
                    "BoardSnapshotProjector must never run while on Home",
                )
                assertEquals(
                    0,
                    env.repository.domainStreams.catalogOverviewLoadCount.get(),
                    "Full CatalogOverviewLoader must never run while on Home",
                )
                assertEquals(
                    0,
                    vm.diaryFeature.diaryLoadCount.get(),
                    "Diary loader must never run while on Home",
                )
                assertEquals(
                    0,
                    env.repository.catalog.epCacheStats.componentSolves,
                    "Cold EP solving must never block Home",
                )
            } finally {
                shellJob.cancel()
                homeJob.cancel()
                modalJob.cancel()
            }
        }

    @Test
    fun `Feeds emits exact unread counts with zero Boards, Catalog Overview, Diary, or EP loads`() =
        runTest {
            seedRichMultiDomainLibrary(unreadCount = 7, dismissedCount = 90)
            val vm = createViewModel()

            val feedsJob = launch(UnconfinedTestDispatcher()) { vm.feedsState.collect {} }
            try {
                val feeds = vm.feedsState.first { !it.isInitialLoading }
                val primaryFeed = feeds.feeds.first { it.id == "feed-primary" }
                val videoFeed = feeds.feeds.first { it.id == "feed-videos" }
                assertEquals(7, primaryFeed.unreadCount)
                assertEquals(0, videoFeed.unreadCount)

                assertEquals(0, env.repository.snapshotStream.unifiedSnapshotLoader.unifiedTxCount)
                assertEquals(0, env.repository.domainStreams.boardsProjectionLoadCount.get())
                assertEquals(0, env.repository.domainStreams.catalogOverviewLoadCount.get())
                assertEquals(0, vm.diaryFeature.diaryLoadCount.get())
                assertEquals(0, env.repository.catalog.epCacheStats.componentSolves)
            } finally {
                feedsJob.cancel()
            }
        }

    @Test
    fun `Boards projector runs lazily only once Boards destination is subscribed`() = runTest {
        seedRichMultiDomainLibrary(unreadCount = 3, dismissedCount = 20)
        val vm = createViewModel()

        val homeJob = launch(UnconfinedTestDispatcher()) { vm.homeState.collect {} }
        vm.homeState.first { !it.isInitialLoading }
        assertEquals(0, env.repository.domainStreams.boardsProjectionLoadCount.get())

        val boardsJob = launch(UnconfinedTestDispatcher()) { vm.boardsState.collect {} }
        try {
            val boards = vm.boardsState.first { !it.isInitialLoading }
            assertEquals(1, boards.boards.size)
            assertEquals(1, boards.boardItemsByBoardId["board-hn-cold"]?.size)
            assertTrue(env.repository.domainStreams.boardsProjectionLoadCount.get() >= 1)
            assertEquals(0, env.repository.snapshotStream.unifiedSnapshotLoader.unifiedTxCount)
        } finally {
            boardsJob.cancel()
            homeJob.cancel()
        }
    }

    @Test
    fun `Inbox narrow query filters status, format, feed, and tag without loading dismissed history`() =
        runTest {
            seedRichMultiDomainLibrary(unreadCount = 4, dismissedCount = 180)
            env.repository.inbox.toggleTagOnItem("unread-0", "systems")
            val vm = createViewModel()

            val inboxJob = launch(UnconfinedTestDispatcher()) { vm.inboxState.collect {} }
            try {
                val unread = vm.inboxState.first { !it.isInitialLoading }
                assertEquals(4, unread.visibleEntries.size)
                assertFalse(unread.hasMore)
                assertEquals(0, env.repository.snapshotStream.unifiedSnapshotLoader.unifiedTxCount)
                assertEquals(0, env.repository.domainStreams.boardsProjectionLoadCount.get())
                assertEquals(0, env.repository.domainStreams.catalogOverviewLoadCount.get())

                vm.dispatch(MainAction.SelectFilter(InboxFilter.ARCHIVED))
                val archived =
                    vm.inboxState.first {
                        it.activeFilter == InboxFilter.ARCHIVED && it.visibleEntries.size == 150
                    }
                assertTrue(archived.hasMore)

                vm.dispatch(MainAction.LoadMoreInbox)
                val expanded = vm.inboxState.first { it.visibleEntries.size == 181 }
                assertFalse(expanded.hasMore)

                vm.dispatch(MainAction.SelectFilter(InboxFilter.UNREAD))
                vm.dispatch(MainAction.FilterByTag("systems"))
                val tagged =
                    vm.inboxState.first {
                        it.selectedTag == "systems" &&
                            it.visibleEntries.map { e -> e.id } == listOf("unread-0")
                    }
                assertEquals(listOf("unread-0"), tagged.visibleEntries.map { it.id })

                vm.dispatch(MainAction.FilterByFeed("feed-videos"))
                vm.dispatch(MainAction.SelectFilter(InboxFilter.ALL))
                vm.dispatch(MainAction.SelectInboxFormatFilter(InboxFormatFilter.VIDEOS))
                val videos =
                    vm.inboxState.first {
                        it.selectedFeedId == "feed-videos" &&
                            it.activeFormatFilter == InboxFormatFilter.VIDEOS &&
                            it.visibleEntries.map { e -> e.id } == listOf("vid-dismissed-1")
                    }
                assertEquals(listOf("vid-dismissed-1"), videos.visibleEntries.map { it.id })
            } finally {
                inboxJob.cancel()
            }
        }

    private suspend fun seedRichMultiDomainLibrary(unreadCount: Int, dismissedCount: Int) {
        val dao = env.database.dao()
        dao.upsertFeed(
            FeedRow(
                id = "feed-primary",
                title = "Systems Weekly",
                url = "https://systems.example.com/rss.xml",
                feedType = "rss",
                isActive = true,
                showInInbox = true,
            )
        )
        dao.upsertFeed(
            FeedRow(
                id = "feed-videos",
                title = "Tech Talks",
                url = "https://videos.example.com/rss.xml",
                feedType = "youtube",
                isActive = true,
                showInInbox = true,
            )
        )
        for (i in 0 until unreadCount) {
            dao.upsertItem(
                sampleItem(
                    id = "unread-$i",
                    feedId = "feed-primary",
                    status = "unread",
                    minute = i,
                )
            )
        }
        for (i in 0 until dismissedCount) {
            dao.upsertItem(
                sampleItem(
                    id = "dismissed-$i",
                    feedId = "feed-primary",
                    status = "archived",
                    minute = i,
                )
            )
        }
        dao.upsertItem(
            sampleItem(
                id = "vid-dismissed-1",
                feedId = "feed-videos",
                status = "archived",
                contentType = "video",
                minute = 0,
            )
        )
        dao.upsertBoard(
            BoardEntity(
                id = "board-hn-cold",
                adapterType = "hacker_news",
                sourceKey = "top",
                sourceUrl = "https://news.ycombinator.com/",
                title = "HN Top",
                createdAt = "2026-12-01T00:00:00Z",
                updatedAt = "2026-12-01T00:00:00Z",
            )
        )
        dao.insertBoardItems(
            listOf(
                BoardItemEntity(
                    boardId = "board-hn-cold",
                    externalId = "hn-1",
                    rank = 1,
                    title = "Fast SQLite Migrations",
                    url = "https://example.com/sqlite",
                    fetchedAt = "2026-12-01T00:00:00Z",
                )
            )
        )
        val catalog = env.repository.catalog
        catalog.ensureSystemSeeded()
        val b1 =
            catalog.logEntry(
                UpsertCatalogEntryInput(kind = EntryKind.BOOK, title = "Book One"),
                ConsumptionStatus.CONSUMED,
            )
        val b2 =
            catalog.logEntry(
                UpsertCatalogEntryInput(kind = EntryKind.BOOK, title = "Book Two"),
                ConsumptionStatus.CONSUMED,
            )
        catalog.recordComparison(listOf(listOf(b1), listOf(b2)))
        catalog.addCollectionEntry(WANT_TO_READ_COLLECTION_ID, "unread-0")
    }

    private fun sampleItem(
        id: String,
        feedId: String,
        status: String,
        contentType: String = "article",
        minute: Int,
    ): InboxItemRow {
        val hh = (minute / 60).toString().padStart(2, '0')
        val mm = (minute % 60).toString().padStart(2, '0')
        val ts = "2026-12-01T$hh:$mm:00Z"
        return InboxItemRow(
            id = id,
            feedId = feedId,
            feedTitle = "Feed $feedId",
            title = "Story $id",
            url = "https://example.com/$id",
            author = "Ada",
            summary = "Summary $id",
            contentText = "Body $id",
            contentHtml = "<p>Body $id</p>",
            contentType = contentType,
            status = status,
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = ts,
            createdAt = ts,
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = if (contentType == "video") "12:00" else "2m",
            feedShowsInInbox = true,
        )
    }
}
