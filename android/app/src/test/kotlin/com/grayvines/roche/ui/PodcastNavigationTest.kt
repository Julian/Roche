package com.grayvines.roche.ui

import androidx.lifecycle.viewModelScope
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.data.catalog.UpsertCatalogEntryInput
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.InboxFormatFilter
import com.grayvines.roche.ui.catalog.CatalogDetailUiState
import com.grayvines.roche.ui.catalog.CatalogEntryContextTarget
import com.grayvines.roche.ui.catalog.CollectionDrawLauncherFeatureModel
import com.grayvines.roche.ui.catalog.MusicLaunchEffect
import com.grayvines.roche.ui.catalog.buildCatalogDetailModel
import com.grayvines.roche.ui.catalog.buildEntryContextState
import com.grayvines.roche.ui.components.prefersCatalogDetailSheet
import com.grayvines.roche.ui.components.resolveCatalogEntryOpenAction
import com.grayvines.roche.ui.search.resolveSearchCatalogOpenAction
import com.grayvines.roche.ui.search.resolveSearchDiaryOpenAction
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import com.grayvines.roche.ui.shell.ModalUiState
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
class PodcastNavigationTest {
    @TempDir lateinit var tempDir: File

    private val createdViewModels = mutableListOf<MainViewModel>()
    private var envOrNull: TestRocheEnv? = null

    private val env: TestRocheEnv
        get() =
            envOrNull
                ?: TestRocheEnv(tempDir, "podcast_navigation_test.preferences_pb").also {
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
    fun `resolveCatalogEntryOpenAction routes subscribed podcasts to feed and unsubscribed to detail`() {
        assertTrue(EntryKind.PODCAST.prefersCatalogDetailSheet())

        var outcome = ""
        // Subscribed podcast opens its episode list even if also in readableIds and has a URL.
        resolveCatalogEntryOpenAction(
                entryId = "pod-sub",
                externalUrl = "https://pod.example.com/rss.xml",
                readableIds = setOf("pod-sub"),
                onOpenReader = { outcome = "reader:$it" },
                onOpenExternalUrl = { outcome = "url:$it" },
                entryKind = EntryKind.PODCAST,
                onOpenCatalogDetail = { outcome = "detail:$it" },
                subscribedFeedIds = setOf("pod-sub"),
                onOpenFeed = { outcome = "feed:$it" },
            )
            ?.invoke()
        assertEquals("feed:pod-sub", outcome)

        // Unsubscribed / manually logged podcast opens Catalog Detail Sheet, never external URL.
        outcome = ""
        resolveCatalogEntryOpenAction(
                entryId = "pod-manual",
                externalUrl = "https://manual-pod.example.com/",
                readableIds = emptySet(),
                onOpenReader = { outcome = "reader:$it" },
                onOpenExternalUrl = { outcome = "url:$it" },
                entryKind = EntryKind.PODCAST,
                onOpenCatalogDetail = { outcome = "detail:$it" },
                subscribedFeedIds = setOf("pod-sub"),
                onOpenFeed = { outcome = "feed:$it" },
            )
            ?.invoke()
        assertEquals("detail:pod-manual", outcome)

        // Non-podcast entry whose ID is in subscribedFeedIds keeps standard routing.
        outcome = ""
        resolveCatalogEntryOpenAction(
                entryId = "pub-1",
                externalUrl = "https://blog.example.com/",
                readableIds = emptySet(),
                onOpenReader = { outcome = "reader:$it" },
                onOpenExternalUrl = { outcome = "url:$it" },
                entryKind = EntryKind.PUBLICATION,
                onOpenCatalogDetail = { outcome = "detail:$it" },
                subscribedFeedIds = setOf("pub-1"),
                onOpenFeed = { outcome = "feed:$it" },
            )
            ?.invoke()
        assertEquals("url:https://blog.example.com/", outcome)
    }

    @Test
    fun `search helpers and sheet models recognize subscribed podcasts`() {
        val subscribed = setOf("pod-sub")
        assertEquals(
            MainAction.FilterByFeed("pod-sub"),
            resolveSearchCatalogOpenAction("pod-sub", EntryKind.PODCAST, subscribed),
        )
        assertEquals(
            MainAction.OpenCatalogDetail("pod-manual"),
            resolveSearchCatalogOpenAction("pod-manual", EntryKind.PODCAST, subscribed),
        )

        val diaryPod =
            DiaryEntryItem(
                id = "log-1",
                entryId = "pod-sub",
                kind = EntryKind.PODCAST,
                title = "Subscribed Show",
                creators = listOf("Host"),
                releaseYear = null,
                ts = "2026-12-01T10:00:00Z",
                monthKey = "2026-12",
                dateLabel = "Dec 1",
                status = ConsumptionStatus.STARTED,
                notes = null,
                tier = null,
                url = "https://pod.example.com",
            )
        assertEquals(
            MainAction.FilterByFeed("pod-sub"),
            resolveSearchDiaryOpenAction(
                log = diaryPod,
                readableEntryIds = setOf("pod-sub"),
                subscribedFeedIds = subscribed,
            ),
        )

        val entry =
            CatalogEntryItem(
                id = "pod-sub",
                kind = EntryKind.PODCAST,
                title = "Subscribed Show",
                creators = listOf("Host"),
                url = "https://pod.example.com",
                publishedAt = null,
                releaseYear = null,
                summary = null,
                thumbnailUrl = null,
                identifiers = emptyList(),
            )
        val feed =
            FeedItem(
                id = "pod-sub",
                title = "Subscribed Show",
                url = "https://pod.example.com/feed.xml",
                siteUrl = "https://pod.example.com",
                feedType = FeedType.PODCAST,
                unreadCount = 0,
            )
        val modalWithFeed =
            ModalUiState(
                feeds = listOf(feed),
                diaryEntries = listOf(diaryPod),
            )
        val detailWithFeed =
            CatalogDetailUiState(
                entryStack = listOf("pod-sub"),
                isSubscribedFeed = true,
                diaryEntries = listOf(diaryPod),
            )
        val detailModel = requireNotNull(buildCatalogDetailModel("pod-sub", detailWithFeed))
        assertTrue(detailModel.isSubscribedFeed)

        val contextState =
            buildEntryContextState(CatalogEntryContextTarget(entry = entry), modalWithFeed)
        assertTrue(contextState.isSubscribedFeed)

        val unsubContextState =
            buildEntryContextState(CatalogEntryContextTarget(entry = entry), ModalUiState())
        assertFalse(unsubContextState.isSubscribedFeed)
    }

    @Test
    fun `CollectionDrawLauncherFeatureModel opens subscribed podcast feed instead of external URL`() =
        runTest {
            val feature = CollectionDrawLauncherFeatureModel(scope = this) { it }
            val emitted = mutableListOf<MusicLaunchEffect>()
            val collector =
                launch(UnconfinedTestDispatcher()) {
                    feature.musicLaunchEffects.collect { emitted.add(it) }
                }
            val podDraw =
                CollectionDrawSnapshot(
                    collectionId = "col-pods",
                    collectionTitle = "Podcasts",
                    entryId = "pod-sub",
                    kind = EntryKind.PODCAST,
                    title = "Systems Pod",
                    url = "https://pod.example.com",
                )

            val openedFeeds = mutableListOf<String>()
            val openedReaders = mutableListOf<String>()
            val openedLists = mutableListOf<String>()
            feature.launchCollectionDraw(
                draw = podDraw,
                readableEntryIds = setOf("pod-sub"),
                onOpenReader = openedReaders::add,
                onOpenList = openedLists::add,
                subscribedFeedIds = setOf("pod-sub"),
                onOpenFeed = openedFeeds::add,
            )
            assertEquals(listOf("pod-sub"), openedFeeds)
            assertTrue(openedReaders.isEmpty())
            assertTrue(openedLists.isEmpty())
            assertTrue(emitted.isEmpty())

            // Unsubscribed podcast draw does not trigger onOpenFeed.
            openedFeeds.clear()
            feature.launchCollectionDraw(
                draw = podDraw.copy(entryId = "pod-manual"),
                readableEntryIds = emptySet(),
                onOpenReader = openedReaders::add,
                onOpenList = openedLists::add,
                subscribedFeedIds = setOf("pod-sub"),
                onOpenFeed = openedFeeds::add,
            )
            assertTrue(openedFeeds.isEmpty())
            assertEquals(
                listOf(MusicLaunchEffect.OpenExternalUrl("https://pod.example.com")),
                emitted,
            )
            collector.cancel()
        }

    @Test
    fun `FilterByFeed shows all episodes for zero-unread podcast without clobbering unscoped inbox filters`() =
        runTest {
            seedPodcastAndArticleFeeds()
            val vm = createViewModel()
            val inboxJob = launch(UnconfinedTestDispatcher()) { vm.inboxState.collect {} }
            val shellJob = launch(UnconfinedTestDispatcher()) { vm.shellState.collect {} }
            try {
                // Start in unscoped Inbox filtered to UNREAD + ARTICLES.
                vm.dispatch(MainAction.SelectTab(AppTab.INBOX))
                vm.dispatch(MainAction.SelectFilter(InboxFilter.UNREAD))
                vm.dispatch(MainAction.SelectInboxFormatFilter(InboxFormatFilter.ARTICLES))
                vm.inboxState.first {
                    !it.isInitialLoading &&
                        it.activeFilter == InboxFilter.UNREAD &&
                        it.activeFormatFilter == InboxFormatFilter.ARTICLES &&
                        it.visibleEntries.map { e -> e.id } == listOf("art-unread-1")
                }

                // Navigate to a 0-unread podcast from Lists: format filter resets to ALL and
                // status auto-switches to ALL so played/dismissed episodes are visible.
                vm.dispatch(MainAction.SelectTab(AppTab.LISTS))
                vm.dispatch(MainAction.FilterByFeed("pod-zero-unread"))
                val scopedZeroUnread =
                    vm.inboxState.first {
                        it.selectedFeedId == "pod-zero-unread" &&
                            it.activeFilter == InboxFilter.ALL &&
                            it.activeFormatFilter == InboxFormatFilter.ALL &&
                            it.visibleEntries.map { e -> e.id } == listOf("ep-archived-1")
                    }
                assertEquals(listOf("ep-archived-1"), scopedZeroUnread.visibleEntries.map { it.id })

                // Opening a podcast that DOES have unread episodes keeps UNREAD while still
                // resetting the unscoped ARTICLES format filter so the episode is visible.
                vm.dispatch(MainAction.FilterByFeed("pod-has-unread"))
                val scopedHasUnread =
                    vm.inboxState.first {
                        it.selectedFeedId == "pod-has-unread" &&
                            it.activeFilter == InboxFilter.UNREAD &&
                            it.activeFormatFilter == InboxFormatFilter.ALL &&
                            it.visibleEntries.map { e -> e.id } == listOf("ep-unread-1")
                    }
                assertEquals(listOf("ep-unread-1"), scopedHasUnread.visibleEntries.map { it.id })

                // Returning to unscoped Inbox preserves the user's original UNREAD + ARTICLES.
                vm.dispatch(MainAction.SelectTab(AppTab.INBOX))
                val restoredInbox =
                    vm.inboxState.first {
                        it.selectedFeedId == null &&
                            it.activeFilter == InboxFilter.UNREAD &&
                            it.activeFormatFilter == InboxFormatFilter.ARTICLES &&
                            it.visibleEntries.map { e -> e.id } == listOf("art-unread-1")
                    }
                assertEquals(InboxFilter.UNREAD, restoredInbox.activeFilter)
                assertEquals(InboxFormatFilter.ARTICLES, restoredInbox.activeFormatFilter)
            } finally {
                inboxJob.cancel()
                shellJob.cancel()
            }
        }

    @Test
    fun `FilterByFeed from ARCHIVED inbox opens podcast episodes and manual scoped filter switch does not clobber unscoped filter`() =
        runTest {
            seedPodcastAndArticleFeeds()
            val vm = createViewModel()
            val inboxJob = launch(UnconfinedTestDispatcher()) { vm.inboxState.collect {} }
            val shellJob = launch(UnconfinedTestDispatcher()) { vm.shellState.collect {} }
            try {
                // Put unscoped Inbox on ARCHIVED.
                vm.dispatch(MainAction.SelectTab(AppTab.INBOX))
                vm.dispatch(MainAction.SelectFilter(InboxFilter.ARCHIVED))
                vm.inboxState.first {
                    !it.isInitialLoading &&
                        it.selectedFeedId == null &&
                        it.activeFilter == InboxFilter.ARCHIVED
                }

                // (a) Opening a podcast with unread episodes (and zero archived episodes) does not
                // inherit ARCHIVED — starts on UNREAD and shows its new episode.
                vm.dispatch(MainAction.SelectTab(AppTab.LISTS))
                vm.dispatch(MainAction.FilterByFeed("pod-has-unread"))
                val activePod =
                    vm.inboxState.first {
                        it.selectedFeedId == "pod-has-unread" &&
                            it.activeFilter == InboxFilter.UNREAD &&
                            it.visibleEntries.map { e -> e.id } == listOf("ep-unread-1")
                    }
                assertEquals(listOf("ep-unread-1"), activePod.visibleEntries.map { it.id })

                // Opening a 0-unread podcast from ARCHIVED starts on UNREAD and auto-switches to
                // ALL so its episodes are visible.
                vm.dispatch(MainAction.FilterByFeed("pod-zero-unread"))
                val zeroUnreadPod =
                    vm.inboxState.first {
                        it.selectedFeedId == "pod-zero-unread" &&
                            it.activeFilter == InboxFilter.ALL &&
                            it.visibleEntries.map { e -> e.id } == listOf("ep-archived-1")
                    }
                assertEquals(listOf("ep-archived-1"), zeroUnreadPod.visibleEntries.map { it.id })

                // (b) Manually switching the auto-switched ALL scoped feed to UNREAD updates only
                // the scoped view and never alters unscoped activeFilter.
                vm.dispatch(MainAction.SelectFilter(InboxFilter.UNREAD))
                val manualUnread =
                    vm.inboxState.first {
                        it.selectedFeedId == "pod-zero-unread" &&
                            it.activeFilter == InboxFilter.UNREAD &&
                            it.visibleEntries.isEmpty()
                    }
                assertTrue(manualUnread.visibleEntries.isEmpty())
                assertEquals(InboxFilter.ARCHIVED, vm.transientState.value.activeFilter)

                // Returning to Inbox restores ARCHIVED cleanly.
                vm.dispatch(MainAction.SelectTab(AppTab.INBOX))
                val restoredArchived =
                    vm.inboxState.first {
                        it.selectedFeedId == null && it.activeFilter == InboxFilter.ARCHIVED
                    }
                assertEquals(InboxFilter.ARCHIVED, restoredArchived.activeFilter)
            } finally {
                inboxJob.cancel()
                shellJob.cancel()
            }
        }

    @Test
    fun `destination slices and modal expose subscribedFeedIds and draw launches podcast feed`() =
        runTest {
            seedPodcastAndArticleFeeds()
            env.repository.catalog.upsertEntry(
                UpsertCatalogEntryInput(
                    id = "pod-unsub-manual",
                    kind = EntryKind.PODCAST,
                    title = "Manual Podcast",
                    url = "https://manual.example.com",
                )
            )
            val vm = createViewModel()
            val listsJob = launch(UnconfinedTestDispatcher()) { vm.listsState.collect {} }
            val homeJob = launch(UnconfinedTestDispatcher()) { vm.homeState.collect {} }
            val modalJob = launch(UnconfinedTestDispatcher()) { vm.modalState.collect {} }
            val detailJob = launch(UnconfinedTestDispatcher()) { vm.catalogDetailState.collect {} }
            val shellJob = launch(UnconfinedTestDispatcher()) { vm.shellState.collect {} }
            try {
                val lists =
                    vm.listsState.first {
                        !it.isInitialLoading && "pod-zero-unread" in it.subscribedFeedIds
                    }
                assertTrue("pod-zero-unread" in lists.subscribedFeedIds)
                assertFalse("pod-unsub-manual" in lists.subscribedFeedIds)

                val home = vm.homeState.first { !it.isInitialLoading }
                assertTrue("pod-zero-unread" in home.subscribedFeedIds)
                assertFalse("pod-unsub-manual" in home.subscribedFeedIds)

                vm.dispatch(MainAction.OpenCatalogDetail("pod-zero-unread"))
                val detailSub =
                    vm.catalogDetailState.first {
                        it.topEntryId == "pod-zero-unread" && it.isSubscribedFeed
                    }
                assertTrue(detailSub.isSubscribedFeed)

                // Launching a drawn subscribed podcast dispatches FilterByFeed.
                val podDraw =
                    CollectionDrawSnapshot(
                        collectionId = "col-pods",
                        collectionTitle = "Podcasts",
                        entryId = "pod-zero-unread",
                        kind = EntryKind.PODCAST,
                        title = "Zero Unread Pod",
                        url = "https://pod0.example.com",
                    )
                vm.dispatch(MainAction.LaunchCollectionDraw(podDraw))
                val afterDraw = vm.shellState.first { it.selectedFeedId == "pod-zero-unread" }
                assertEquals("pod-zero-unread", afterDraw.selectedFeedId)
            } finally {
                listsJob.cancel()
                homeJob.cancel()
                detailJob.cancel()
                modalJob.cancel()
                shellJob.cancel()
            }
        }

    private suspend fun seedPodcastAndArticleFeeds() {
        val dao = env.database.dao()
        dao.upsertFeed(
            FeedRow(
                id = "feed-articles",
                title = "Tech Blog",
                url = "https://blog.example.com/rss.xml",
                feedType = "rss",
                isActive = true,
                showInInbox = true,
            )
        )
        dao.upsertFeed(
            FeedRow(
                id = "pod-zero-unread",
                title = "Zero Unread Pod",
                url = "https://pod0.example.com/rss.xml",
                siteUrl = "https://pod0.example.com",
                feedType = "podcast",
                isActive = true,
                showInInbox = true,
            )
        )
        dao.upsertFeed(
            FeedRow(
                id = "pod-has-unread",
                title = "Active Pod",
                url = "https://pod1.example.com/rss.xml",
                siteUrl = "https://pod1.example.com",
                feedType = "podcast",
                isActive = true,
                showInInbox = true,
            )
        )
        dao.upsertItem(
            InboxItemRow(
                id = "art-unread-1",
                feedId = "feed-articles",
                feedTitle = "Tech Blog",
                title = "Article 1",
                url = "https://blog.example.com/1",
                author = "Ada",
                summary = "Summary",
                contentText = "Body",
                contentHtml = "<p>Body</p>",
                contentType = "article",
                status = "unread",
                isFavorite = false,
                isCachedOffline = false,
                publishedAt = "2026-12-01T10:00:00Z",
                createdAt = "2026-12-01T10:00:00Z",
                readProgress = 0.0,
                thumbnailMediaId = null,
                duration = "3m",
                feedShowsInInbox = true,
            )
        )
        dao.upsertItem(
            InboxItemRow(
                id = "ep-archived-1",
                feedId = "pod-zero-unread",
                feedTitle = "Zero Unread Pod",
                title = "Played Episode",
                url = "https://pod0.example.com/ep/1",
                author = "Host",
                summary = "Notes",
                contentText = "Notes",
                contentHtml = "<p>Notes</p>",
                contentType = "audio",
                status = "archived",
                isFavorite = false,
                isCachedOffline = false,
                publishedAt = "2026-12-01T09:00:00Z",
                createdAt = "2026-12-01T09:00:00Z",
                readProgress = 1.0,
                thumbnailMediaId = null,
                duration = "30:00",
                audioUrl = "https://cdn.example.com/pod0/ep1.mp3",
                feedShowsInInbox = true,
            )
        )
        dao.upsertItem(
            InboxItemRow(
                id = "ep-unread-1",
                feedId = "pod-has-unread",
                feedTitle = "Active Pod",
                title = "New Episode",
                url = "https://pod1.example.com/ep/1",
                author = "Host",
                summary = "Notes",
                contentText = "Notes",
                contentHtml = "<p>Notes</p>",
                contentType = "audio",
                status = "unread",
                isFavorite = false,
                isCachedOffline = false,
                publishedAt = "2026-12-01T11:00:00Z",
                createdAt = "2026-12-01T11:00:00Z",
                readProgress = 0.0,
                thumbnailMediaId = null,
                duration = "25:00",
                audioUrl = "https://cdn.example.com/pod1/ep1.mp3",
                feedShowsInInbox = true,
            )
        )
    }
}
