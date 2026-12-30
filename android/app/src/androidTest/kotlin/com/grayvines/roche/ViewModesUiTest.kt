package com.grayvines.roche

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.DisplayViewMode
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.model.ViewModeChange
import com.grayvines.roche.model.ViewModeOverride
import com.grayvines.roche.model.applyViewModeChange
import com.grayvines.roche.model.wantQueueViewScopeKey
import com.grayvines.roche.ui.catalog.CatalogCollectionUiState
import com.grayvines.roche.ui.diary.DiaryUiState
import com.grayvines.roche.ui.shell.DiaryScreenUiState
import com.grayvines.roche.ui.shell.FeedsUiState
import com.grayvines.roche.ui.shell.ListsUiState
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainScreen
import com.grayvines.roche.ui.shell.MainScreenSlices
import com.grayvines.roche.ui.shell.QueueUiState
import com.grayvines.roche.ui.shell.StarredUiState
import com.grayvines.roche.ui.shell.tabBaseBackStack
import com.grayvines.roche.ui.theme.RocheTheme
import kotlin.math.abs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ViewModesUiTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun listsAlbumsDefaultsToGridWithCaptionsAndTierHeaders() {
        val albumsList =
            CatalogListSummary(
                collectionId = "col-albums",
                slug = "albums",
                title = "Albums",
                isDynamic = true,
                role = CollectionRole.LIST,
                entryCount = 2,
                isPriorityScoped = false,
                singleRuleKind = EntryKind.ALBUM,
            )
        val alb1 =
            sampleRanked(
                id = "alb-1",
                kind = EntryKind.ALBUM,
                title = "Kind of Blue",
                creator = "Miles Davis",
                year = 1959,
                rank = 1,
                tier = 'S',
            )
        val alb2 =
            sampleRanked(
                id = "alb-2",
                kind = EntryKind.ALBUM,
                title = "A Love Supreme",
                creator = "John Coltrane",
                year = 1965,
                rank = 2,
                tier = 'A',
            )

        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices =
                        MainScreenSlices.fromStatic(
                            navBackStack = tabBaseBackStack(AppTab.LISTS),
                            listsState =
                                ListsUiState(
                                    isInitialLoading = false,
                                    catalog = CatalogSnapshot(lists = listOf(albumsList)),
                                    selectedCatalogCollectionId = albumsList.collectionId,
                                    activeCollection =
                                        CatalogCollectionUiState(
                                            collectionId = albumsList.collectionId,
                                            entries = listOf(alb1, alb2),
                                            totalCount = 2,
                                            tierCounts = mapOf('S' to 1, 'A' to 1),
                                            kindCounts = listOf(EntryKind.ALBUM to 2),
                                            isLoaded = true,
                                            baselineArtworkCoverage = 1.0f,
                                        ),
                                ),
                        ),
                    onAction = {},
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.onNodeWithTag("ranked_cover_grid").assertExists()
        composeRule.onNodeWithTag("ranked_gallery_grid").assertDoesNotExist()
        composeRule.onNodeWithTag("gallery_tier_header_S").assertExists()
        composeRule
            .onNodeWithTag("ranked_cover_grid")
            .performScrollToNode(hasTestTag("gallery_tier_header_A"))
        composeRule.onNodeWithTag("gallery_tier_header_A").assertExists()

        composeRule.onNodeWithTag("ranked_cover_grid").performScrollToIndex(0)
        val tile = composeRule.onNodeWithTag("ranked_entry_tile_alb-1")
        assertSquareTileHasCaptionBelow(tile)
        assertSingleTalkBackTileNode(tile, expectedSubstring = "Kind of Blue")
        assertSingleTalkBackTileNode(tile, expectedSubstring = "Miles Davis")
    }

    @Test
    fun listsPodcastsDefaultsToGalleryAndViewModeMenuPersistsAndClearsOverride() {
        val dispatched = mutableListOf<MainAction>()
        val podcastsList =
            CatalogListSummary(
                collectionId = "col-podcasts",
                slug = "podcasts",
                title = "Podcasts",
                isDynamic = true,
                role = CollectionRole.LIST,
                entryCount = 2,
                isPriorityScoped = false,
                singleRuleKind = EntryKind.PODCAST,
            )
        val pod1 =
            sampleRanked(
                id = "pod-1",
                kind = EntryKind.PODCAST,
                title = "Hardcore History",
                creator = "Dan Carlin",
                year = 2006,
                rank = 1,
                tier = 'S',
            )
        val pod2 =
            sampleRanked(
                id = "pod-2",
                kind = EntryKind.PODCAST,
                title = "In Our Time",
                creator = "BBC Radio 4",
                year = 1998,
                rank = 2,
                tier = 'A',
            )
        val listsFlow =
            MutableStateFlow(
                ListsUiState(
                    isInitialLoading = false,
                    catalog = CatalogSnapshot(lists = listOf(podcastsList)),
                    selectedCatalogCollectionId = podcastsList.collectionId,
                    activeCollection =
                        CatalogCollectionUiState(
                            collectionId = podcastsList.collectionId,
                            entries = listOf(pod1, pod2),
                            totalCount = 2,
                            tierCounts = mapOf('S' to 1, 'A' to 1),
                            kindCounts = listOf(EntryKind.PODCAST to 2),
                            isLoaded = true,
                            baselineArtworkCoverage = 1.0f,
                        ),
                )
            )
        val slices =
            MainScreenSlices.fromStatic(
                    navBackStack = tabBaseBackStack(AppTab.LISTS),
                    listsState = listsFlow.value,
                )
                .copy(listsState = listsFlow)

        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices = slices,
                    onAction = { action ->
                        dispatched.add(action)
                        if (action is MainAction.UpdateViewMode) {
                            listsFlow.update { cur ->
                                cur.copy(
                                    settings =
                                        cur.settings.copy(
                                            viewModeOverrides =
                                                cur.settings.viewModeOverrides.withAppliedChange(
                                                    action.scopeKey,
                                                    action.change,
                                                )
                                        )
                                )
                            }
                        }
                    },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.onNodeWithTag("ranked_gallery_grid").assertExists()
        composeRule.onNodeWithTag("ranked_cover_grid").assertDoesNotExist()
        val galleryTile = composeRule.onNodeWithTag("ranked_entry_tile_pod-1")
        assertPureSquareGalleryTile(galleryTile)
        assertSingleTalkBackTileNode(galleryTile, expectedSubstring = "Hardcore History")

        // Open menu -> toggle Show labels ON and adjust columns with + / -.
        composeRule.onNodeWithTag("lists_view_mode_btn").performClick()
        composeRule.onNodeWithTag("lists_view_mode_toggle_labels").performClick()
        assertEquals(
            ViewModeOverride(showLabels = true),
            listsFlow.value.settings.viewModeOverrides["list:col-podcasts"],
        )
        composeRule.onNodeWithTag("ranked_cover_grid").assertExists()
        assertSquareTileHasCaptionBelow(composeRule.onNodeWithTag("ranked_entry_tile_pod-1"))

        // Menu stays open while adjusting columns; stepping + then - updates columns live.
        composeRule.onNodeWithTag("lists_view_mode_cols_inc").performClick()
        val incOverride = listsFlow.value.settings.viewModeOverrides["list:col-podcasts"]
        assertTrue("Expected incremented columns override", incOverride?.columns != null)
        composeRule.onNodeWithTag("lists_view_mode_cols_dec").performClick()
        assertEquals(
            ViewModeOverride(showLabels = true),
            listsFlow.value.settings.viewModeOverrides["list:col-podcasts"],
        )

        // Turning Show labels back OFF restores default and clears the override to null.
        composeRule.onNodeWithTag("lists_view_mode_toggle_labels").performClick()
        assertNull(listsFlow.value.settings.viewModeOverrides["list:col-podcasts"])
        assertTrue(dispatched.last() is MainAction.UpdateViewMode)
        composeRule.onNodeWithTag("ranked_gallery_grid").assertExists()
    }

    @Test
    fun feedsDefaultsByTypeAndPlacesViewModeInFilterStripWithoutOverlap() {
        val rssFeed =
            FeedItem(
                id = "feed-rss",
                title = "Systems Blog",
                url = "https://systems.example.com/rss.xml",
                siteUrl = "https://systems.example.com",
                feedType = FeedType.RSS,
                unreadCount = 2,
            )
        val podcastFeed =
            FeedItem(
                id = "feed-pod",
                title = "Oxide and Friends",
                url = "https://oxide.example.com/feed.xml",
                siteUrl = "https://oxide.example.com",
                feedType = FeedType.PODCAST,
                unreadCount = 3,
                thumbnailUrl = "https://cdn.example.com/oxide-art.jpg",
            )
        val youtubeFeed =
            FeedItem(
                id = "feed-yt",
                title = "Veritasium",
                url = "https://youtube.com/feeds/videos.xml?channel_id=UCHnyfMqiRRG1u-2MsSQLbXA",
                siteUrl = "https://youtube.com/@veritasium",
                feedType = FeedType.YOUTUBE,
                unreadCount = 1,
                thumbnailUrl = "https://yt3.googleusercontent.com/avatar=s800",
            )

        val dispatched = mutableListOf<MainAction>()
        val feedsFlow =
            MutableStateFlow(
                FeedsUiState(
                    isInitialLoading = false,
                    feeds = listOf(rssFeed, podcastFeed, youtubeFeed),
                )
            )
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
                        dispatched.add(action)
                        if (action is MainAction.SelectFeedTypeFilter) {
                            feedsFlow.update { cur ->
                                cur.copy(
                                    filterState = cur.filterState.copy(typeFilter = action.filter)
                                )
                            }
                        }
                    },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        // All defaults to LIST.
        composeRule.onNodeWithTag("feeds_cover_grid").assertDoesNotExist()
        composeRule.onNodeWithTag("feeds_gallery_grid").assertDoesNotExist()
        composeRule.onNodeWithText("Systems Blog").assertExists()

        // ViewModeMenuButton sits cleanly right of Filter button in top bar without overlap.
        val filterBounds = composeRule.onNodeWithTag("feeds_filter_btn").getUnclippedBoundsInRoot()
        val viewModeBounds =
            composeRule.onNodeWithTag("feeds_view_mode_btn").getUnclippedBoundsInRoot()
        assertTrue(
            "Expected feeds_view_mode_btn right of header filter button without overlap",
            viewModeBounds.left >= filterBounds.right - 1.dp,
        )

        // Switching to Podcast via unified filter drawer defaults to GALLERY (pure square artwork).
        composeRule.onNodeWithTag("feeds_filter_btn").performClick()
        composeRule.onNodeWithTag("feeds_type_tab_podcast").performClick()
        composeRule.onNodeWithTag("feeds_filter_btn").performClick()
        composeRule.onNodeWithTag("feeds_gallery_grid").assertExists()
        composeRule.onNodeWithTag("feeds_cover_grid").assertDoesNotExist()
        val podTile = composeRule.onNodeWithTag("feed_tile_feed-pod")
        assertPureSquareGalleryTile(podTile)
        assertSingleTalkBackTileNode(podTile, expectedSubstring = "Podcast: Oxide and Friends")
        composeRule.onNodeWithTag("feed_tile_more_feed-pod").assertExists().performClick()
        assertTrue(dispatched.contains(MainAction.OpenFeedContextSheet("feed-pod")))

        // Switching to YouTube defaults to GRID (artwork + visible channel caption below).
        composeRule.onNodeWithTag("feeds_filter_btn").performClick()
        composeRule.onNodeWithTag("feeds_type_tab_youtube").performClick()
        composeRule.onNodeWithTag("feeds_filter_btn").performClick()
        composeRule.onNodeWithTag("feeds_cover_grid").assertExists()
        composeRule.onNodeWithTag("feeds_gallery_grid").assertDoesNotExist()
        val ytTile = composeRule.onNodeWithTag("feed_tile_feed-yt")
        assertSquareTileHasCaptionBelow(ytTile)
        assertSingleTalkBackTileNode(ytTile, expectedSubstring = "YouTube: Veritasium")
        composeRule.onNodeWithTag("feed_tile_more_feed-yt").assertExists().performClick()
        assertTrue(dispatched.contains(MainAction.OpenFeedContextSheet("feed-yt")))
    }

    @Test
    fun starredDefaultsToListAndSwitchesCleanlyBetweenGridAndGallery() {
        val dispatched = mutableListOf<MainAction>()
        val article =
            sampleInboxEntry(
                id = "star-art-1",
                title = "Notes on Distributed Systems",
                contentType = ContentType.ARTICLE,
                entryKind = EntryKind.ARTICLE,
                isFavorite = true,
            )
        val album =
            sampleRanked(
                id = "star-alb-1",
                kind = EntryKind.ALBUM,
                title = "Blue Train",
                creator = "John Coltrane",
                year = 1957,
                rank = 1,
                tier = 'S',
            )
        val starredFlow =
            MutableStateFlow(
                StarredUiState(
                    isInitialLoading = false,
                    starredEntries = listOf(article),
                    catalog = CatalogSnapshot(starredEntryIds = setOf(article.id, album.entry.id)),
                    starredCollection =
                        CatalogCollectionUiState(
                            collectionId = STARRED_COLLECTION_ID,
                            entries = listOf(album),
                            totalCount = 2,
                            kindCounts = listOf(EntryKind.ALBUM to 1, EntryKind.ARTICLE to 1),
                            selectedFilterKey = "all",
                            requestedFilterKey = "all",
                            isLoaded = true,
                        ),
                )
            )
        val slices =
            MainScreenSlices.fromStatic(
                    navBackStack = tabBaseBackStack(AppTab.STARRED),
                    starredState = starredFlow.value,
                )
                .copy(starredState = starredFlow)

        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices = slices,
                    onAction = { action ->
                        dispatched.add(action)
                        when (action) {
                            is MainAction.UpdateViewMode ->
                                starredFlow.update { cur ->
                                    cur.copy(
                                        settings =
                                            cur.settings.copy(
                                                viewModeOverrides =
                                                    cur.settings.viewModeOverrides
                                                        .withAppliedChange(
                                                            action.scopeKey,
                                                            action.change,
                                                        )
                                            )
                                    )
                                }
                            is MainAction.SetStarredKindFilter ->
                                starredFlow.update { cur ->
                                    cur.copy(
                                        starredCollection =
                                            cur.starredCollection.copy(
                                                selectedFilterKey = action.filterKey,
                                                requestedFilterKey = action.filterKey,
                                                isLoaded = true,
                                            )
                                    )
                                }
                            else -> Unit
                        }
                    },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        // Mixed ALL defaults to LIST with ViewModeMenuButton in filter strip.
        composeRule.onNodeWithTag("starred_list").assertExists()
        composeRule.onNodeWithTag("starred_cover_grid").assertDoesNotExist()
        composeRule.onNodeWithTag("starred_view_mode_btn").assertExists()

        // Switch to GRID -> menu stays open so Show labels / Columns are immediately accessible.
        composeRule.onNodeWithTag("starred_view_mode_btn").performClick()
        composeRule.onNodeWithTag("starred_view_mode_option_grid").performClick()
        assertEquals(
            ViewModeOverride(mode = DisplayViewMode.GRID),
            starredFlow.value.settings.viewModeOverrides["starred:all"],
        )
        composeRule.onNodeWithTag("starred_cover_grid").assertExists()
        val catTile = composeRule.onNodeWithTag("starred_catalog_tile_star-alb-1")
        assertSquareTileHasCaptionBelow(catTile)
        assertSingleTalkBackTileNode(catTile, expectedSubstring = "Blue Train")
        val readerTile = composeRule.onNodeWithTag("starred_entry_tile_star-art-1")
        assertSingleTalkBackTileNode(readerTile, expectedSubstring = "Notes on Distributed Systems")

        // Menu stayed open on List -> Grid: toggle Show labels OFF directly.
        composeRule.onNodeWithTag("starred_view_mode_toggle_labels").performClick()
        composeRule.onNodeWithTag("starred_gallery_grid").assertExists()
        assertPureSquareGalleryTile(composeRule.onNodeWithTag("starred_catalog_tile_star-alb-1"))
        assertPureSquareGalleryTile(composeRule.onNodeWithTag("starred_entry_tile_star-art-1"))

        // Turn Show labels back ON, then return to default LIST clearing the override to null.
        composeRule.onNodeWithTag("starred_view_mode_toggle_labels").performClick()
        composeRule.onNodeWithTag("starred_view_mode_option_list").performClick()
        assertNull(starredFlow.value.settings.viewModeOverrides["starred:all"])
        assertTrue(dispatched.last() is MainAction.UpdateViewMode)
        composeRule.onNodeWithTag("starred_list").assertExists()

        // Selecting a visual chip (Albums) defaults straight to GRID without any override.
        composeRule.onNodeWithTag("starred_filter_btn").performClick()
        composeRule.onNodeWithTag("starred_filter_album").performClick()
        composeRule.onNodeWithTag("starred_filter_btn").performClick()
        composeRule.onNodeWithTag("starred_cover_grid").assertExists()
        composeRule.onNodeWithTag("starred_list").assertDoesNotExist()
        assertSquareTileHasCaptionBelow(
            composeRule.onNodeWithTag("starred_catalog_tile_star-alb-1")
        )
    }

    @Test
    fun wantQueueDefaultsByKindWhileKeepingAudioUpNextAndInProgressInList() {
        val dispatched = mutableListOf<MainAction>()
        val unifiedQueue =
            CatalogListSummary(
                collectionId = WANT_TO_READ_COLLECTION_ID,
                slug = "want:read",
                title = "Queue",
                isDynamic = false,
                role = CollectionRole.WANT,
                entryCount = 5,
                isPriorityScoped = true,
            )
        val audioEp =
            sampleInboxEntry(
                id = "ep-audio-1",
                title = "Up Next Episode",
                contentType = ContentType.AUDIO,
                entryKind = EntryKind.PODCAST_EPISODE,
                duration = "28:00",
            )
        val inProgressArticle =
            sampleInboxEntry(
                id = "art-prog-1",
                title = "Halfway Reading Essay",
                contentType = ContentType.ARTICLE,
                entryKind = EntryKind.ARTICLE,
                readProgress = 0.45,
            )
        val allEntries =
            listOf(
                sampleRanked("q-alb-1", EntryKind.ALBUM, "Bitches Brew", "Miles Davis", 1970, 1),
                sampleRanked("q-alb-2", EntryKind.ALBUM, "Head Hunters", "Herbie Hancock", 1973, 2),
                sampleRanked("q-pod-1", EntryKind.PODCAST, "In Our Time", "BBC Radio 4", 1998, 3),
                sampleRanked("q-pod-2", EntryKind.PODCAST, "99% Invisible", "Roman Mars", 2010, 4),
                sampleRanked("q-art-1", EntryKind.ARTICLE, "Queued Essay", "Ada", 2026, 5),
            )
        val allKindCounts =
            listOf(EntryKind.ALBUM to 2, EntryKind.PODCAST to 2, EntryKind.ARTICLE to 1)
        val queueFlow =
            MutableStateFlow(
                QueueUiState(
                    isInitialLoading = false,
                    entryById =
                        mapOf(audioEp.id to audioEp, inProgressArticle.id to inProgressArticle),
                    audioQueueEntryIds = listOf(audioEp.id),
                    catalog =
                        CatalogSnapshot(
                            wantQueues = listOf(unifiedQueue),
                            wantEntryIds =
                                setOf("q-alb-1", "q-alb-2", "q-pod-1", "q-pod-2", "q-art-1"),
                        ),
                    activeWantQueue =
                        CatalogCollectionUiState(
                            collectionId = WANT_TO_READ_COLLECTION_ID,
                            entries = allEntries,
                            totalCount = allEntries.size,
                            kindCounts = allKindCounts,
                            isLoaded = true,
                        ),
                )
            )
        val slices =
            MainScreenSlices.fromStatic(
                    navBackStack = tabBaseBackStack(AppTab.QUEUE),
                    queueState = queueFlow.value,
                )
                .copy(queueState = queueFlow)

        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices = slices,
                    onAction = { action ->
                        dispatched.add(action)
                        if (action is MainAction.UpdateViewMode) {
                            queueFlow.update { cur ->
                                cur.copy(
                                    settings =
                                        cur.settings.copy(
                                            viewModeOverrides =
                                                cur.settings.viewModeOverrides.withAppliedChange(
                                                    action.scopeKey,
                                                    action.change,
                                                )
                                        )
                                )
                            }
                        }
                    },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        // Unfiltered unified Queue defaults to LIST with zero split picker tabs.
        composeRule.onNodeWithTag("queue_list").assertExists()
        composeRule.onNodeWithTag("want_queue_tab_want:read").assertDoesNotExist()
        composeRule.onNodeWithTag("audio_up_next_header").assertExists()
        composeRule.onNodeWithTag("queue_in_progress_section").assertExists()
        composeRule.onNodeWithTag("queue_list").performScrollToNode(hasTestTag("want_row_q-art-1"))
        composeRule.onNodeWithTag("want_row_q-art-1").assertExists()

        // Filter to Album -> defaults to GRID while Audio Up Next & In Progress stay in List above.
        composeRule.onNodeWithTag("want_filter_toggle_btn").performClick()
        composeRule.onNodeWithTag("want_kind_tab_album").performClick()
        composeRule.onNodeWithTag("want_filter_toggle_btn").performClick()
        composeRule.onNodeWithTag("want_queue_cover_grid").assertExists()
        composeRule
            .onNodeWithTag("want_queue_cover_grid")
            .performScrollToNode(hasTestTag("queue_view_mode_btn"))
        composeRule.onNodeWithTag("queue_view_mode_btn").assertExists()

        // Override album-filtered Queue to LIST, then return to default GRID clearing override.
        val albumScopeKey = "queue:$WANT_TO_READ_COLLECTION_ID:album"
        composeRule.onNodeWithTag("queue_view_mode_btn").performClick()
        composeRule.onNodeWithTag("queue_view_mode_option_list").performClick()
        assertEquals(
            ViewModeOverride(mode = DisplayViewMode.LIST),
            queueFlow.value.settings.viewModeOverrides[albumScopeKey],
        )
        composeRule.onNodeWithTag("queue_list").assertExists()
        composeRule
            .onNodeWithTag("queue_list")
            .performScrollToNode(hasTestTag("queue_view_mode_btn"))
        composeRule.onNodeWithTag("queue_view_mode_btn").performClick()
        composeRule.onNodeWithTag("queue_view_mode_option_grid").performClick()
        assertNull(queueFlow.value.settings.viewModeOverrides[albumScopeKey])
        assertTrue(dispatched.last() is MainAction.UpdateViewMode)
        composeRule.onNodeWithTag("want_queue_cover_grid").assertExists()
        composeRule.onNodeWithTag("queue_view_mode_cols_value").assertExists()
        composeRule.onNodeWithTag("queue_view_mode_option_grid").performClick()

        composeRule
            .onNodeWithTag("want_queue_cover_grid")
            .performScrollToNode(hasTestTag("want_tile_q-alb-1"))
        val albTile = composeRule.onNodeWithTag("want_tile_q-alb-1")
        assertSquareTileHasCaptionBelow(albTile)
        assertSingleTalkBackTileNode(albTile, expectedSubstring = "Bitches Brew")

        // Switch filter to Podcast -> defaults to GALLERY (pure artwork, zero caption below).
        composeRule.onNodeWithTag("want_filter_toggle_btn").performClick()
        composeRule.onNodeWithTag("want_kind_tab_podcast").performClick()
        composeRule.onNodeWithTag("want_filter_toggle_btn").performClick()
        composeRule.onNodeWithTag("want_queue_gallery_grid").assertExists()
        val audioHeaderBounds =
            composeRule.onNodeWithTag("audio_up_next_header").getUnclippedBoundsInRoot()
        assertTrue(
            "Expected Audio Up Next inset >= 12.dp in GALLERY, got ${audioHeaderBounds.left}",
            audioHeaderBounds.left >= 12.dp,
        )
        composeRule
            .onNodeWithTag("want_queue_gallery_grid")
            .performScrollToNode(hasTestTag("want_tile_q-pod-1"))
        val podTile = composeRule.onNodeWithTag("want_tile_q-pod-1")
        assertPureSquareGalleryTile(podTile)
        assertSingleTalkBackTileNode(podTile, expectedSubstring = "In Our Time")

        // Clear filter back to All -> defaults to LIST.
        composeRule.onNodeWithTag("want_filter_toggle_btn").performClick()
        composeRule.onNodeWithTag("want_kind_tab_all").performClick()
        composeRule.onNodeWithTag("want_filter_toggle_btn").performClick()
        composeRule.onNodeWithTag("queue_list").assertExists()
        composeRule.onNodeWithTag("queue_view_mode_btn").assertExists()
        composeRule.onNodeWithTag("want_queue_cover_grid").assertDoesNotExist()
        composeRule.onNodeWithTag("want_queue_gallery_grid").assertDoesNotExist()
    }

    @Test
    fun unifiedQueueAddMenuExposesSaveUrlAndAddWorkAndPrioritizeHidesWhenFilteredBelowTwo() {
        val unifiedQueue =
            CatalogListSummary(
                collectionId = WANT_TO_READ_COLLECTION_ID,
                slug = "want:read",
                title = "Queue",
                isDynamic = false,
                role = CollectionRole.WANT,
                entryCount = 3,
                isPriorityScoped = true,
            )
        val entries =
            listOf(
                sampleRanked("q-alb-1", EntryKind.ALBUM, "Kind of Blue", "Miles Davis", 1959, 1),
                sampleRanked("q-alb-2", EntryKind.ALBUM, "In a Silent Way", "Miles Davis", 1969, 2),
                sampleRanked("q-art-1", EntryKind.ARTICLE, "Solo Essay", "Ada", 2026, 3),
            )
        val actions = mutableListOf<MainAction>()
        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices =
                        MainScreenSlices.fromStatic(
                            navBackStack = tabBaseBackStack(AppTab.QUEUE),
                            queueState =
                                QueueUiState(
                                    isInitialLoading = false,
                                    catalog =
                                        CatalogSnapshot(
                                            wantQueues = listOf(unifiedQueue),
                                            wantEntryIds = setOf("q-alb-1", "q-alb-2", "q-art-1"),
                                        ),
                                    activeWantQueue =
                                        CatalogCollectionUiState(
                                            collectionId = WANT_TO_READ_COLLECTION_ID,
                                            entries = entries,
                                            totalCount = 3,
                                            kindCounts =
                                                listOf(
                                                    EntryKind.ALBUM to 2,
                                                    EntryKind.ARTICLE to 1,
                                                ),
                                            isLoaded = true,
                                        ),
                                ),
                        ),
                    onAction = actions::add,
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        // + Add menu exposes both Save URL and Add Work.
        composeRule.onNodeWithTag("want_add_menu_btn").performClick()
        composeRule.onNodeWithTag("want_add_save_url_item").assertExists().performClick()
        assertTrue(actions.last() is MainAction.OpenAddSheet)

        composeRule.onNodeWithTag("want_add_menu_btn").performClick()
        composeRule.onNodeWithTag("want_add_work_item").assertExists().performClick()
        val addWorkAction = actions.last() as MainAction.OpenQuickLogSheet
        assertTrue(addWorkAction.defaultToWant)

        // Prioritize is visible for unfiltered Queue (3 items) and filtered Album (2 items),
        // and hidden when filtered to Article (1 item).
        composeRule.onNodeWithTag("want_prioritize_btn").assertExists()

        composeRule.onNodeWithTag("want_filter_toggle_btn").performClick()
        composeRule.onNodeWithTag("want_kind_tab_article").performClick()
        composeRule.onNodeWithTag("want_filter_toggle_btn").performClick()
        composeRule.onNodeWithTag("want_prioritize_btn").assertDoesNotExist()

        composeRule.onNodeWithTag("want_filter_toggle_btn").performClick()
        composeRule.onNodeWithTag("want_kind_tab_album").performClick()
        composeRule.onNodeWithTag("want_filter_toggle_btn").performClick()
        composeRule.onNodeWithTag("want_prioritize_btn").assertExists().performClick()
        val rankAction = actions.last() as MainAction.StartRankingSession
        assertEquals(WANT_TO_READ_COLLECTION_ID, rankAction.collectionIdOrSlug)
        assertEquals(EntryKind.ALBUM, rankAction.kindFilter)
    }

    @Test
    fun singleWantQueueHeaderKeepsTitlePrioritizeAndViewModeNonOverlapping() {
        val singleQueue =
            CatalogListSummary(
                collectionId = "col-want-single",
                slug = "want:albums",
                title = "Very Long Curated Weekend Albums Watchlist Queue",
                isDynamic = false,
                role = CollectionRole.WANT,
                entryCount = 2,
                isPriorityScoped = true,
            )
        val entries =
            listOf(
                sampleRanked("sq-1", EntryKind.ALBUM, "Bitches Brew", "Miles Davis", 1970, 1),
                sampleRanked("sq-2", EntryKind.ALBUM, "Head Hunters", "Herbie Hancock", 1973, 2),
            )
        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices =
                        MainScreenSlices.fromStatic(
                            navBackStack = tabBaseBackStack(AppTab.QUEUE),
                            queueState =
                                QueueUiState(
                                    isInitialLoading = false,
                                    catalog =
                                        CatalogSnapshot(
                                            wantQueues = listOf(singleQueue),
                                            wantEntryIds = setOf("sq-1", "sq-2"),
                                        ),
                                    activeWantQueue =
                                        CatalogCollectionUiState(
                                            collectionId = singleQueue.collectionId,
                                            entries = entries,
                                            totalCount = 2,
                                            kindCounts = listOf(EntryKind.ALBUM to 2),
                                            isLoaded = true,
                                            baselineArtworkCoverage = 1.0f,
                                        ),
                                    settings =
                                        Settings(
                                            viewModeOverrides =
                                                mapOf(
                                                    wantQueueViewScopeKey(
                                                        singleQueue.collectionId
                                                    ) to
                                                        ViewModeOverride(
                                                            mode = DisplayViewMode.GRID
                                                        )
                                                )
                                        ),
                                ),
                        ),
                    onAction = {},
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.onNodeWithTag("want_queue_cover_grid").assertExists()
        val titleBounds =
            composeRule.onNodeWithTag("want_queue_section_title").getUnclippedBoundsInRoot()
        val prioritizeBounds =
            composeRule.onNodeWithTag("want_prioritize_btn").getUnclippedBoundsInRoot()
        val viewModeBounds =
            composeRule.onNodeWithTag("queue_view_mode_btn").getUnclippedBoundsInRoot()
        assertTrue(
            "Expected queue title (${titleBounds.right}) to stay left of Prioritize (${prioritizeBounds.left})",
            titleBounds.right <= prioritizeBounds.left + 1.dp,
        )
        assertTrue(
            "Expected Prioritize (${prioritizeBounds.right}) to stay left of ViewMode button (${viewModeBounds.left})",
            prioritizeBounds.right <= viewModeBounds.left + 1.dp,
        )
    }

    @Test
    fun diaryDefaultsToListAndSwitchesToMonthGroupedGridAndGallery() {
        val dispatched = mutableListOf<MainAction>()
        val diaryEntries =
            listOf(
                DiaryEntryItem(
                    id = "d1",
                    entryId = "alb-d1",
                    kind = EntryKind.ALBUM,
                    title = "In a Silent Way",
                    creators = listOf("Miles Davis"),
                    releaseYear = 1969,
                    ts = "2026-10-18T12:00:00Z",
                    monthKey = "2026-10",
                    dateLabel = "Oct 18",
                    status = ConsumptionStatus.CONSUMED,
                    notes = null,
                    tier = 'S',
                    thumbnailUrl = "https://cdn.example.com/silent-way.jpg",
                ),
                DiaryEntryItem(
                    id = "d2",
                    entryId = "alb-d2",
                    kind = EntryKind.ALBUM,
                    title = "Vespertine",
                    creators = listOf("Björk"),
                    releaseYear = 2001,
                    ts = "2026-10-05T12:00:00Z",
                    monthKey = "2026-10",
                    dateLabel = "Oct 5",
                    status = ConsumptionStatus.CONSUMED,
                    notes = null,
                    tier = 'A',
                    thumbnailUrl = "https://cdn.example.com/vespertine.jpg",
                ),
                DiaryEntryItem(
                    id = "d3",
                    entryId = "alb-d3",
                    kind = EntryKind.ALBUM,
                    title = "Loveless",
                    creators = listOf("My Bloody Valentine"),
                    releaseYear = 1991,
                    ts = "2026-09-22T12:00:00Z",
                    monthKey = "2026-09",
                    dateLabel = "Sep 22",
                    status = ConsumptionStatus.STARTED,
                    notes = null,
                    tier = null,
                    thumbnailUrl = "https://cdn.example.com/loveless.jpg",
                ),
            )
        val diaryFlow =
            MutableStateFlow(
                DiaryScreenUiState(
                    isInitialLoading = false,
                    diary =
                        DiaryUiState(
                            entries = diaryEntries,
                            totalFilteredCount = diaryEntries.size,
                            hasAnyEntries = true,
                            isLoaded = true,
                        ),
                )
            )
        val slices =
            MainScreenSlices.fromStatic(
                    navBackStack = tabBaseBackStack(AppTab.DIARY),
                    diaryState = diaryFlow.value,
                )
                .copy(diaryState = diaryFlow)

        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices = slices,
                    onAction = { action ->
                        dispatched.add(action)
                        if (action is MainAction.UpdateViewMode) {
                            diaryFlow.update { cur ->
                                cur.copy(
                                    settings =
                                        cur.settings.copy(
                                            viewModeOverrides =
                                                cur.settings.viewModeOverrides.withAppliedChange(
                                                    action.scopeKey,
                                                    action.change,
                                                )
                                        )
                                )
                            }
                        }
                    },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        // Diary defaults to LIST.
        composeRule.onNodeWithTag("diary_row_d1").assertExists()
        composeRule.onNodeWithTag("diary_cover_grid").assertDoesNotExist()
        composeRule.onNodeWithTag("diary_gallery_grid").assertDoesNotExist()
        composeRule.onNodeWithTag("diary_view_mode_btn").assertExists()

        // Switch to Month-grouped GRID (menu stays open so Show labels is immediately available).
        composeRule.onNodeWithTag("diary_view_mode_btn").performClick()
        composeRule.onNodeWithTag("diary_view_mode_option_grid").performClick()
        assertEquals(
            ViewModeOverride(mode = DisplayViewMode.GRID),
            diaryFlow.value.settings.viewModeOverrides["diary:default"],
        )
        composeRule.onNodeWithTag("diary_cover_grid").assertExists()
        // Dismiss open menu briefly to scroll and inspect month headers + tiles.
        composeRule.onNodeWithTag("diary_view_mode_option_grid").performClick()
        assertUnifiedSectionHeadingNode(
            heading = composeRule.onNodeWithTag("diary_month_header_2026-10"),
            expectedLabel = "October 2026",
            expectedCount = 2,
        )
        composeRule
            .onNodeWithTag("diary_cover_grid")
            .performScrollToNode(hasTestTag("diary_month_header_2026-09"))
        assertUnifiedSectionHeadingNode(
            heading = composeRule.onNodeWithTag("diary_month_header_2026-09"),
            expectedLabel = "September 2026",
            expectedCount = 1,
        )

        composeRule.onNodeWithTag("diary_cover_grid").performScrollToIndex(0)
        val gridTile = composeRule.onNodeWithTag("diary_tile_d1")
        assertSquareTileHasCaptionBelow(gridTile)
        assertSingleTalkBackTileNode(gridTile, expectedSubstring = "In a Silent Way")
        assertSingleTalkBackTileNode(gridTile, expectedSubstring = "Oct 18")

        // Toggle Show labels OFF (pure cover wall, zero caption below).
        composeRule.onNodeWithTag("diary_view_mode_btn").performClick()
        composeRule.onNodeWithTag("diary_view_mode_toggle_labels").performClick()
        composeRule.onNodeWithTag("diary_gallery_grid").assertExists()
        composeRule.onNodeWithTag("diary_month_header_2026-10").assertExists()
        val galleryTile = composeRule.onNodeWithTag("diary_tile_d1")
        assertPureSquareGalleryTile(galleryTile)
        assertSingleTalkBackTileNode(galleryTile, expectedSubstring = "In a Silent Way")

        // Turn Show labels back ON and return to default LIST clearing override to null.
        composeRule.onNodeWithTag("diary_view_mode_toggle_labels").performClick()
        composeRule.onNodeWithTag("diary_view_mode_option_list").performClick()
        assertNull(diaryFlow.value.settings.viewModeOverrides["diary:default"])
        assertTrue(dispatched.last() is MainAction.UpdateViewMode)
        composeRule.onNodeWithTag("diary_row_d1").assertExists()
    }

    private fun assertPureSquareGalleryTile(tile: SemanticsNodeInteraction) {
        val bounds = tile.getUnclippedBoundsInRoot()
        assertTrue("Expected non-empty gallery tile width", bounds.width > 40.dp)
        assertTrue(
            "Expected pure 1:1 gallery cover with zero caption below, got ${bounds.width} x ${bounds.height}",
            abs((bounds.height - bounds.width).value) <= 2f,
        )
    }

    private fun assertSquareTileHasCaptionBelow(tile: SemanticsNodeInteraction) {
        val bounds = tile.getUnclippedBoundsInRoot()
        assertTrue("Expected non-empty grid tile width", bounds.width > 60.dp)
        assertTrue(
            "Expected grid tile height (${bounds.height}) to exceed square cover width (${bounds.width}) for caption",
            bounds.height > bounds.width + 16.dp,
        )
    }

    private fun assertSingleTalkBackTileNode(
        tile: SemanticsNodeInteraction,
        expectedSubstring: String,
    ) {
        val node = tile.fetchSemanticsNode()
        val descriptions = node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        assertTrue(
            "Expected contentDescription containing \"$expectedSubstring\", got $descriptions",
            descriptions.any { expectedSubstring in it },
        )
        assertNull(
            "Expected no duplicate merged Text semantics on tile node",
            node.config.getOrNull(SemanticsProperties.Text),
        )
        assertTrue(
            "Expected single merged TalkBack node with no child semantics nodes",
            node.children.isEmpty(),
        )
    }

    private fun assertUnifiedSectionHeadingNode(
        heading: SemanticsNodeInteraction,
        expectedLabel: String,
        expectedCount: Int,
    ) {
        val node = heading.fetchSemanticsNode()
        assertTrue(
            "Expected SemanticsProperties.Heading on section header",
            node.config.contains(SemanticsProperties.Heading),
        )
        val descriptions = node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        assertTrue(
            "Expected heading description containing '$expectedLabel' and '$expectedCount', got $descriptions",
            descriptions.any { expectedLabel in it && expectedCount.toString() in it },
        )
        assertNull(
            "Expected no duplicate merged Text semantics on heading node",
            node.config.getOrNull(SemanticsProperties.Text),
        )
        assertTrue(
            "Expected unified TalkBack heading node with no child semantics nodes",
            node.children.isEmpty(),
        )
    }

    private fun Map<String, ViewModeOverride>.withAppliedChange(
        scopeKey: String,
        change: ViewModeChange,
    ): Map<String, ViewModeOverride> {
        val next = applyViewModeChange(this[scopeKey], change)
        return if (next == null || next.isEmpty) this - scopeKey else this + (scopeKey to next)
    }

    private fun sampleRanked(
        id: String,
        kind: EntryKind,
        title: String,
        creator: String,
        year: Int,
        rank: Int,
        tier: Char? = null,
    ): RankedCatalogEntry =
        RankedCatalogEntry(
            entry =
                CatalogEntryItem(
                    id = id,
                    kind = kind,
                    title = title,
                    creators = listOf(creator),
                    url = "https://example.com/$id",
                    publishedAt = null,
                    releaseYear = year,
                    summary = null,
                    thumbnailUrl = "https://cdn.example.com/$id.jpg",
                    identifiers = emptyList(),
                ),
            rank = rank,
            mean = 1.0,
            variance = 0.2,
            scoreOutOfTen = 8.5,
            tier = tier,
        )

    private fun sampleInboxEntry(
        id: String,
        title: String,
        contentType: ContentType,
        entryKind: EntryKind,
        duration: String? = null,
        isFavorite: Boolean = false,
        readProgress: Double = 0.0,
    ): InboxEntry =
        InboxEntry(
            id = id,
            feedId = "feed-1",
            feedTitle = "Systems Weekly",
            title = title,
            url = "https://example.com/$id",
            author = "Ada",
            summary = "Summary text",
            contentText = "Body text",
            contentHtml = "<p>Body text</p>",
            contentType = contentType,
            status = ItemStatus.UNREAD,
            isFavorite = isFavorite,
            isCachedOffline = false,
            publishedAt = "2026-10-18T12:00:00Z",
            createdAt = "2026-10-18T12:00:00Z",
            readProgress = readProgress,
            thumbnailMediaId = null,
            duration = duration,
            tags = emptyList(),
            thumbnailUrl = "https://cdn.example.com/$id.jpg",
            audioUrl =
                if (contentType == ContentType.AUDIO) "https://cdn.example.com/$id.mp3" else null,
            entryKind = entryKind,
        )
}
