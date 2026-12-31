package com.grayvines.roche.ui

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.collectInBackground
import com.grayvines.roche.data.loadFeedsAndTagsDomainDataWithStats
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedSortOrder
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.ui.feeds.FeedStatusFilter
import com.grayvines.roche.ui.feeds.FeedTypeFilter
import com.grayvines.roche.ui.feeds.FeedsFilterState
import com.grayvines.roche.ui.feeds.filterAndSortFeeds
import com.grayvines.roche.ui.feeds.resolveFeedsEmptyMessage
import com.grayvines.roche.ui.feeds.sortFeeds
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import com.grayvines.roche.ui.shell.SavedNavigationUiState
import com.grayvines.roche.ui.shell.resolveAddFabContentDescription
import com.grayvines.roche.ui.shell.toInitialTransientUiState
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class FeedsDirectoryPreferencesAndSortTest {
    @TempDir lateinit var tempDir: File

    private var envOrNull: TestRocheEnv? = null
    private val viewModels = mutableListOf<MainViewModel>()

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterEach
    fun tearDown() {
        viewModels.forEach { vm ->
            vm.playerController.releaseController()
            runBlocking { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
        }
        viewModels.clear()
        envOrNull?.close()
        envOrNull = null
        Dispatchers.resetMain()
    }

    @Test
    fun `RECENTLY_SUBSCRIBED orders by createdAt ISO instant desc with nulls last and deterministic tie-breaker`() {
        val feeds =
            listOf(
                sampleFeed("null-b", "Beta Null", createdAt = null),
                sampleFeed("null-a", "Alpha Null", createdAt = null),
                sampleFeed("blank", "Blank Date", createdAt = "   "),
                sampleFeed("malformed", "Malformed Date", createdAt = "not-an-iso"),
                sampleFeed(
                    "older-offset",
                    "Older Offset",
                    // 2026-06-02T11:30:00Z
                    createdAt = "2026-06-02T13:30:00+02:00",
                ),
                sampleFeed(
                    "neg-offset",
                    "Negative Offset Newer",
                    // 2026-06-02T17:00:00Z
                    createdAt = "2026-06-02T12:00:00-05:00",
                ),
                sampleFeed("frac-high", "Fractional 123ms", createdAt = "2026-06-02T12:00:00.123Z"),
                sampleFeed("frac-zero", "Fractional Zero", createdAt = "2026-06-02T12:00:00.000Z"),
                sampleFeed("tie-z", "Zebra Tie", createdAt = "2026-06-02T12:00:00Z"),
                sampleFeed("tie-a", "The Alpha Tie", createdAt = "2026-06-02T12:00:00Z"),
                sampleFeed("newest", "Newest Podcast", createdAt = "2026-06-15T09:00:00Z"),
            )

        val sorted = sortFeeds(feeds, FeedSortOrder.RECENTLY_SUBSCRIBED)
        assertEquals(
            listOf(
                "newest",
                "neg-offset",
                "frac-high",
                "tie-a",
                "frac-zero",
                "tie-z",
                "older-offset",
                "null-a",
                "null-b",
                "blank",
                "malformed",
            ),
            sorted.map(FeedItem::id),
        )
    }

    @Test
    fun `filterAndSortFeeds keeps active above paused when sorting by RECENTLY_SUBSCRIBED`() {
        val active =
            listOf(
                sampleFeed("act-old", "Active Old", createdAt = "2026-01-01T00:00:00Z"),
                sampleFeed("act-new", "Active New", createdAt = "2026-06-01T00:00:00Z"),
            )
        val paused =
            listOf(
                sampleFeed(
                    "paused-old",
                    "Paused Old",
                    createdAt = "2026-02-01T00:00:00Z",
                    isActive = false,
                ),
                sampleFeed(
                    "paused-newest",
                    "Paused Newest",
                    createdAt = "2026-09-01T00:00:00Z",
                    isActive = false,
                ),
            )

        val sorted =
            filterAndSortFeeds(
                activeFeeds = active,
                archivedFeeds = paused,
                statusFilter = FeedStatusFilter.ALL,
                typeFilter = FeedTypeFilter.ALL,
                sortOrder = FeedSortOrder.RECENTLY_SUBSCRIBED,
                showArchived = true,
            )

        assertEquals(
            listOf("act-new", "act-old", "paused-newest", "paused-old"),
            sorted.map(FeedItem::id),
        )
    }

    @Test
    fun `FEED_ROW_SELECT and loadFeedsAndTagsDomainData project and preserve createdAt`() =
        runTest {
            val env =
                TestRocheEnv(tempDir, "feed_created_at_projection.preferences_pb").also {
                    envOrNull = it
                }
            val dao = env.database.dao()
            dao.upsertFeed(
                FeedRow(
                    id = "feed-early",
                    title = "Early Sub",
                    url = "https://early.example/rss",
                    createdAt = "2026-01-10T08:00:00.000Z",
                )
            )
            dao.upsertFeed(
                FeedRow(
                    id = "feed-late",
                    title = "Late Sub",
                    url = "https://late.example/rss",
                    createdAt = "2026-05-20T18:30:00.000Z",
                )
            )
            // Updating an existing feed must not overwrite its original createdAt timestamp.
            dao.upsertFeed(
                FeedRow(
                    id = "feed-early",
                    title = "Early Sub Renamed",
                    url = "https://early.example/rss",
                    createdAt = "2026-12-01T00:00:00.000Z",
                )
            )

            val rowEarly = dao.getFeedById("feed-early")
            assertEquals("2026-01-10T08:00:00.000Z", rowEarly?.createdAt)

            // Blank legacy createdAt on an existing feed entry heals cleanly on upsert.
            val blankEntry = checkNotNull(dao.getEntryById("feed-early")).copy(createdAt = "   ")
            dao.upsertEntry(blankEntry)
            dao.upsertFeed(
                FeedRow(
                    id = "feed-early",
                    title = "Early Sub Healed",
                    url = "https://early.example/rss",
                    createdAt = "2026-01-10T08:00:00.000Z",
                )
            )
            assertEquals("2026-01-10T08:00:00.000Z", dao.getFeedById("feed-early")?.createdAt)

            val domain = loadFeedsAndTagsDomainDataWithStats(dao).first
            val ordered = sortFeeds(domain.feeds, FeedSortOrder.RECENTLY_SUBSCRIBED)
            assertEquals(listOf("feed-late", "feed-early"), ordered.map(FeedItem::id))
            assertEquals("2026-05-20T18:30:00.000Z", ordered[0].createdAt)
            assertEquals("2026-01-10T08:00:00.000Z", ordered[1].createdAt)
        }

    @Test
    fun `SettingsRepository persists feedSortOrder across reloads and handles invalid stored token`() =
        runTest {
            val prefsFile = File(tempDir, "feed_sort_pref.preferences_pb")
            val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val store1 =
                    PreferenceDataStoreFactory.create(scope = scope1, produceFile = { prefsFile })
                val repo1 = SettingsRepository(dataStore = store1)
                assertEquals(FeedSortOrder.MOST_CONSUMED, repo1.settings.first().feedSortOrder)

                repo1.update { it.copy(feedSortOrder = FeedSortOrder.RECENTLY_SUBSCRIBED) }
            } finally {
                scope1.coroutineContext[Job]?.cancelAndJoin()
            }

            val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val store2 =
                    PreferenceDataStoreFactory.create(scope = scope2, produceFile = { prefsFile })
                val repo2 = SettingsRepository(dataStore = store2)
                assertEquals(
                    FeedSortOrder.RECENTLY_SUBSCRIBED,
                    repo2.settings.first().feedSortOrder,
                )

                // Invalid persisted value falls back safely to MOST_CONSUMED.
                store2.edit { prefs ->
                    prefs[SettingsRepository.KEY_FEED_SORT_ORDER] = "UNKNOWN_SORT"
                }
                assertEquals(FeedSortOrder.MOST_CONSUMED, repo2.settings.first().feedSortOrder)
            } finally {
                scope2.coroutineContext[Job]?.cancelAndJoin()
            }
        }

    @Test
    fun `MainViewModel persists SetFeedSortOrder and preserves feeds filters across tab switches and feed navigation`() =
        runTest {
            val env =
                TestRocheEnv(tempDir, "feeds_filters_persistence.preferences_pb").also {
                    envOrNull = it
                }
            env.database
                .dao()
                .upsertFeed(
                    FeedRow(
                        id = "feed-pod-1",
                        title = "Oxide and Friends",
                        url = "https://oxide.example/rss",
                        feedType = "podcast",
                    )
                )
            val vm =
                MainViewModel(
                        repository = env.repository,
                        settingsRepository = env.settings,
                        savedStateHandle = SavedStateHandle(),
                    )
                    .also { viewModels.add(it) }
            val feedsJob = collectInBackground(vm.feedsState)

            vm.dispatch(MainAction.SelectTab(AppTab.FEEDS))
            vm.dispatch(MainAction.SetFeedSortOrder(FeedSortOrder.RECENTLY_SUBSCRIBED))
            vm.dispatch(MainAction.SelectFeedTypeFilter(FeedTypeFilter.PODCAST))
            vm.dispatch(MainAction.SelectFeedStatusFilter(FeedStatusFilter.UNREAD))
            vm.dispatch(MainAction.SetShowArchivedFeeds(true))
            vm.dispatch(MainAction.UpdateFeedsSearchQuery("oxide"))

            val expectedFilters =
                FeedsFilterState(
                    statusFilter = FeedStatusFilter.UNREAD,
                    typeFilter = FeedTypeFilter.PODCAST,
                    showArchived = true,
                    searchQuery = "oxide",
                )
            val afterSet =
                vm.feedsState.first {
                    it.settings.feedSortOrder == FeedSortOrder.RECENTLY_SUBSCRIBED &&
                        it.filterState == expectedFilters
                }
            assertEquals(expectedFilters, afterSet.filterState)
            assertEquals(FeedSortOrder.RECENTLY_SUBSCRIBED, afterSet.settings.feedSortOrder)

            // Switching tabs (Feeds -> Inbox -> Feeds) must NOT wipe Feeds filters or sort order.
            vm.dispatch(MainAction.SelectTab(AppTab.INBOX))
            vm.dispatch(MainAction.SelectTab(AppTab.FEEDS))
            assertEquals(expectedFilters, vm.feedsState.value.filterState)
            assertEquals(
                FeedSortOrder.RECENTLY_SUBSCRIBED,
                vm.feedsState.value.settings.feedSortOrder,
            )

            // Opening a single feed and navigating back must NOT wipe Feeds filters or sort order.
            vm.dispatch(MainAction.FilterByFeed("feed-pod-1"))
            vm.dispatch(MainAction.NavigateBackFromScope)
            assertEquals(expectedFilters, vm.feedsState.value.filterState)

            // SavedNavigationUiState restores feedsFilter intact.
            val saved = vm.currentSavedNavigationState()
            assertEquals(expectedFilters, saved.feedsFilter)
            assertEquals(
                expectedFilters,
                SavedNavigationUiState(feedsFilter = expectedFilters)
                    .toInitialTransientUiState(NetworkTier.WIFI)
                    .feedsFilter,
            )

            // ClearFeedsFilters resets filterState without touching persisted feedSortOrder.
            vm.dispatch(MainAction.ClearFeedsFilters)
            val afterClear = vm.feedsState.first { it.filterState == FeedsFilterState() }
            assertEquals(FeedsFilterState(), afterClear.filterState)
            assertEquals(
                FeedSortOrder.RECENTLY_SUBSCRIBED,
                afterClear.settings.feedSortOrder,
            )

            feedsJob.cancel()
        }

    @Test
    fun `Feeds empty-state copy mentions Podcasts and Feeds add FAB describes Subscribe to Feed`() {
        val emptyMsg =
            resolveFeedsEmptyMessage(
                hasActiveFeeds = false,
                archivedCount = 0,
                showArchived = false,
                statusFilter = FeedStatusFilter.ALL,
                typeFilter = FeedTypeFilter.ALL,
                searchQuery = "",
            )
        assertTrue(emptyMsg.contains("Podcasts"))
        assertTrue(emptyMsg.contains("RSS"))
        assertTrue(emptyMsg.contains("YouTube"))
        assertTrue(emptyMsg.contains("arXiv"))

        assertEquals(
            "Subscribe to Feed",
            resolveAddFabContentDescription(AppTab.FEEDS, MainAction.OpenAddSheet()),
        )
        assertEquals(
            "Save URL or Feed",
            resolveAddFabContentDescription(AppTab.HOME, MainAction.OpenAddSheet()),
        )
        assertEquals(
            "Create New List",
            resolveAddFabContentDescription(AppTab.LISTS, MainAction.OpenCreateListSheet),
        )
    }

    private fun sampleFeed(
        id: String,
        title: String,
        createdAt: String? = null,
        isActive: Boolean = true,
    ): FeedItem =
        FeedItem(
            id = id,
            title = title,
            url = "https://example.org/$id.xml",
            siteUrl = null,
            feedType = FeedType.RSS,
            unreadCount = 0,
            isActive = isActive,
            createdAt = createdAt,
        )
}
