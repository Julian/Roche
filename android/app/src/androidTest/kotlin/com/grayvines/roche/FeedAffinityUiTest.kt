package com.grayvines.roche

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.DisplayViewMode
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.model.ViewModeConfig
import com.grayvines.roche.ui.inbox.EntryContextBottomSheet
import com.grayvines.roche.ui.inbox.FeedContextHeaderRow
import com.grayvines.roche.ui.inbox.InboxEntryListBody
import com.grayvines.roche.ui.inbox.computeAffinity
import com.grayvines.roche.ui.shell.InboxUiState
import com.grayvines.roche.ui.theme.RocheTheme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class FeedAffinityUiTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun feedContextHeaderDisplaysAffinityStatWhenConsumedHistoryExists() {
        val activeFeed = sampleFeed("fav", consumedCount = 18, unreadCount = 1, entryCount = 20)

        composeRule.setContent {
            RocheTheme {
                Column(modifier = Modifier.width(360.dp)) {
                    FeedContextHeaderRow(feed = activeFeed)
                }
            }
        }

        composeRule
            .onNodeWithTag("feed_context_affinity_stat")
            .assertIsDisplayed()
            .assertTextEquals("18 of 20 consumed (90%)")
    }

    @Test
    fun feedContextHeaderOmitsAffinityStatWhenNothingConsumed() {
        val unreadOnlyFeed = sampleFeed("new", consumedCount = 0, unreadCount = 4, entryCount = 4)

        composeRule.setContent {
            RocheTheme {
                Column(modifier = Modifier.width(360.dp)) {
                    FeedContextHeaderRow(feed = unreadOnlyFeed)
                }
            }
        }

        composeRule.onNodeWithTag("feed_context_affinity_stat").assertDoesNotExist()
    }

    @Test
    fun entryContextSheetDisplaysFullWidthFeedAffinitySummaryAtCompactWidth() {
        val feed = sampleFeed("fav", consumedCount = 18, unreadCount = 1, entryCount = 20)
        val entry = sampleEntry(id = "e1", feedId = feed.id, feedTitle = feed.title)

        composeRule.setContent {
            RocheTheme {
                Box(modifier = Modifier.width(360.dp).fillMaxSize()) {
                    EntryContextBottomSheet(
                        entry = entry,
                        availableTags = emptyList(),
                        feedAffinitySummary = feed.computeAffinity().summary,
                        onAction = {},
                        onShareEntry = {},
                        onOpenExternalUrl = {},
                    )
                }
            }
        }

        composeRule
            .onNodeWithTag("entry_context_feed_affinity_stat")
            .assertIsDisplayed()
            .assertTextEquals("Feed · 18 of 20 consumed (90%)")
    }

    @Test
    fun inboxListRendersMixedFeedScopeWithUnreadDot() {
        val favFeed = sampleFeed("fav", consumedCount = 18, unreadCount = 1, entryCount = 20)
        val favEntry = sampleEntry(id = "e-fav", feedId = favFeed.id, feedTitle = favFeed.title)
        val state =
            InboxUiState(
                isInitialLoading = false,
                allEntries = listOf(favEntry),
                visibleEntries = listOf(favEntry),
                feeds = listOf(favFeed),
            )

        composeRule.setContent {
            RocheTheme {
                InboxEntryListBody(
                    state = state,
                    entries = listOf(favEntry),
                    selectedFeedId = null,
                    viewConfig = ViewModeConfig(mode = DisplayViewMode.LIST),
                    onAction = {},
                )
            }
        }

        composeRule.onNodeWithTag("entry_row_e-fav").assertIsDisplayed()
        composeRule.onNodeWithTag("unread_dot_e-fav", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun inboxGridRendersSingleFeedScopeKeyedByFeedIdWithoutMatchingFeed() {
        val favFeed = sampleFeed("fav", consumedCount = 18, unreadCount = 1, entryCount = 20)
        val favEntry = sampleEntry(id = "e-fav", feedId = favFeed.id, feedTitle = favFeed.title)
        val state =
            InboxUiState(
                isInitialLoading = false,
                allEntries = listOf(favEntry),
                visibleEntries = listOf(favEntry),
                feeds = emptyList(),
            )

        composeRule.setContent {
            RocheTheme {
                InboxEntryListBody(
                    state = state,
                    entries = listOf(favEntry),
                    selectedFeedId = favFeed.id,
                    viewConfig = ViewModeConfig(mode = DisplayViewMode.GRID, showLabels = true),
                    onAction = {},
                )
            }
        }

        val tileNode = composeRule.onNodeWithTag("entry_tile_e-fav").assertIsDisplayed()
        val description =
            tileNode
                .fetchSemanticsNode()
                .config
                .getOrNull(SemanticsProperties.ContentDescription)
                ?.joinToString(" ")
                .orEmpty()
        assertTrue(description.contains("Fresh Essay"))
        assertFalse(description.contains("Must-Read Quarterly"))
    }

    private fun sampleFeed(
        id: String,
        consumedCount: Int,
        unreadCount: Int,
        entryCount: Int,
    ): FeedItem =
        FeedItem(
            id = id,
            title = "Must-Read Quarterly",
            url = "https://$id.example/rss.xml",
            siteUrl = "https://$id.example/",
            feedType = FeedType.RSS,
            unreadCount = unreadCount,
            lastPolled = null,
            isActive = true,
            consumedCount = consumedCount,
            entryCount = entryCount,
        )

    private fun sampleEntry(id: String, feedId: String, feedTitle: String): InboxEntry =
        InboxEntry(
            id = id,
            title = "Fresh Essay",
            url = "https://editorial.example/$id",
            feedId = feedId,
            feedTitle = feedTitle,
            author = null,
            summary = "A concise essay excerpt.",
            contentText = null,
            contentHtml = null,
            contentType = ContentType.ARTICLE,
            status = ItemStatus.UNREAD,
            isFavorite = false,
            isCachedOffline = false,
            thumbnailMediaId = null,
            duration = null,
            publishedAt = "2026-12-26T12:00:00Z",
            createdAt = "2026-12-26T12:00:00Z",
            readAt = null,
            readProgress = 0.0,
            tags = emptyList(),
        )
}
