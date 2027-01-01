package com.grayvines.roche

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.ui.feeds.FeedsFilterState
import com.grayvines.roche.ui.shell.FeedsUiState
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainScreen
import com.grayvines.roche.ui.shell.MainScreenSlices
import com.grayvines.roche.ui.shell.tabBaseBackStack
import com.grayvines.roche.ui.theme.RocheTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test

class FinishedPodcastsScreenTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun finishedPodcastHiddenByDefaultRevealsViaFilterDrawerWithSectionHeaderAndBadge() {
        val ongoingFeed =
            sampleFeed(
                id = "rss-1",
                title = "Systems Blog",
                feedType = FeedType.RSS,
                unreadCount = 2,
            )
        val finishedPod =
            sampleFeed(
                id = "pod-fin-1",
                title = "History Miniseries",
                feedType = FeedType.PODCAST,
                entryCount = 8,
                consumedCount = 8,
                unreadCount = 0,
            )
        val feedsFlow =
            MutableStateFlow(
                FeedsUiState(isInitialLoading = false, feeds = listOf(ongoingFeed, finishedPod))
            )
        setFeedsContent(feedsFlow)

        composeRule.onNodeWithTag("feed_row_rss-1").assertExists()
        composeRule.onNodeWithTag("feed_row_pod-fin-1").assertDoesNotExist()
        composeRule.onNodeWithTag("finished_podcasts_section_header").assertDoesNotExist()

        composeRule.onNodeWithTag("feeds_filter_btn").performClick()
        composeRule.onNodeWithTag("feeds_show_finished_chip").assertExists().performClick()

        composeRule.onNodeWithTag("finished_podcasts_section_header").assertExists()
        composeRule.onNodeWithTag("feed_row_pod-fin-1").assertExists()
        composeRule
            .onNodeWithTag("feed_finished_badge_pod-fin-1", useUnmergedTree = true)
            .assertExists()

        // Closing drawer surfaces the "Finished included" active filter chip
        composeRule.onNodeWithTag("feeds_filter_btn").performClick()
        composeRule.onNodeWithTag("feeds_active_finished_chip").assertExists()
    }

    @Test
    fun allFinishedPodcastsEmptyStateRevealsViaOneTapShowFinishedButton() {
        val finishedPod =
            sampleFeed(
                id = "pod-only-fin",
                title = "Revolutions",
                feedType = FeedType.PODCAST,
                entryCount = 10,
                consumedCount = 10,
                unreadCount = 0,
            )
        val feedsFlow =
            MutableStateFlow(FeedsUiState(isInitialLoading = false, feeds = listOf(finishedPod)))
        setFeedsContent(feedsFlow)

        composeRule.onNodeWithTag("feed_row_pod-only-fin").assertDoesNotExist()
        composeRule.onNodeWithTag("empty_show_finished_btn").assertExists().performClick()

        composeRule.onNodeWithTag("finished_podcasts_section_header").assertExists()
        composeRule.onNodeWithTag("feed_row_pod-only-fin").assertExists()
        composeRule
            .onNodeWithTag("feed_finished_badge_pod-only-fin", useUnmergedTree = true)
            .assertExists()
    }

    @Test
    fun searchFooterHintRevealsMatchingHiddenFinishedPodcasts() {
        val ongoingFeed =
            sampleFeed(
                id = "rss-history",
                title = "History Notes",
                feedType = FeedType.RSS,
                unreadCount = 1,
            )
        val finishedPod =
            sampleFeed(
                id = "pod-history",
                title = "Hardcore History",
                feedType = FeedType.PODCAST,
                entryCount = 6,
                consumedCount = 6,
                unreadCount = 0,
            )
        val feedsFlow =
            MutableStateFlow(
                FeedsUiState(
                    isInitialLoading = false,
                    feeds = listOf(ongoingFeed, finishedPod),
                    filterState = FeedsFilterState(searchQuery = "history"),
                )
            )
        setFeedsContent(feedsFlow)

        composeRule.onNodeWithTag("feed_row_rss-history").assertExists()
        composeRule.onNodeWithTag("feed_row_pod-history").assertDoesNotExist()
        composeRule.onNodeWithTag("feeds_search_show_finished_btn").assertExists().performClick()

        composeRule.onNodeWithTag("finished_podcasts_section_header").assertExists()
        composeRule.onNodeWithTag("feed_row_pod-history").assertExists()
        composeRule
            .onNodeWithTag("feed_finished_badge_pod-history", useUnmergedTree = true)
            .assertExists()
        composeRule.onNodeWithTag("feeds_search_show_finished_btn").assertDoesNotExist()
    }

    private fun setFeedsContent(feedsFlow: MutableStateFlow<FeedsUiState>) {
        val slices =
            MainScreenSlices.fromStatic(
                    navBackStack = tabBaseBackStack(AppTab.FEEDS),
                    feedsState = feedsFlow.value,
                )
                .copy(feedsState = feedsFlow)
        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices = slices,
                    onAction = { action ->
                        when (action) {
                            is MainAction.SetShowFinishedPodcasts ->
                                feedsFlow.value =
                                    feedsFlow.value.copy(
                                        filterState =
                                            feedsFlow.value.filterState.copy(
                                                showFinished = action.show
                                            )
                                    )
                            MainAction.ClearFeedsFilters ->
                                feedsFlow.value =
                                    feedsFlow.value.copy(filterState = FeedsFilterState())
                            else -> Unit
                        }
                    },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }
    }

    private fun sampleFeed(
        id: String,
        title: String,
        feedType: FeedType,
        unreadCount: Int = 0,
        consumedCount: Int = 0,
        entryCount: Int = 0,
    ): FeedItem =
        FeedItem(
            id = id,
            title = title,
            url = "https://example.org/$id.xml",
            siteUrl = "https://example.org",
            feedType = feedType,
            unreadCount = unreadCount,
            consumedCount = consumedCount,
            entryCount = entryCount,
        )
}
