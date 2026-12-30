package com.grayvines.roche

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.catalog.CollectionGeneratorState
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.model.TagItem
import com.grayvines.roche.ui.catalog.CatalogCollectionUiState
import com.grayvines.roche.ui.reader.ReaderUiState
import com.grayvines.roche.ui.search.SearchUiState
import com.grayvines.roche.ui.settings.SettingsUiState
import com.grayvines.roche.ui.shell.DrawNoteDialogMode
import com.grayvines.roche.ui.shell.FeedsUiState
import com.grayvines.roche.ui.shell.HomeUiState
import com.grayvines.roche.ui.shell.InboxUiState
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainScreen
import com.grayvines.roche.ui.shell.MainScreenSlices
import com.grayvines.roche.ui.shell.QueueUiState
import com.grayvines.roche.ui.shell.RocheNavKey
import com.grayvines.roche.ui.shell.ShellUiState
import com.grayvines.roche.ui.shell.tabBaseBackStack
import com.grayvines.roche.ui.theme.RocheTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.Rule
import org.junit.Test

class MainScreenTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun rendersInboxHeaderPrimaryRowActionsAndFabs() {
        val sample = createSampleEntry()
        val tag = TagItem(id = "tag-1", name = "llm-inference", unreadCount = 1)
        val unpinnedSettingsNav =
            listOf(AppTab.HOME, AppTab.FEEDS, AppTab.INBOX, AppTab.STARRED, AppTab.OFFLINE)
        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices =
                        MainScreenSlices.fromStatic(
                            navBackStack = tabBaseBackStack(AppTab.INBOX),
                            inboxState =
                                InboxUiState(
                                    isInitialLoading = false,
                                    visibleEntries = listOf(sample),
                                    allEntries = listOf(sample),
                                    tags = listOf(tag),
                                    settings = Settings(bottomNavTabs = unpinnedSettingsNav),
                                ),
                            settingsState =
                                SettingsUiState(
                                    settings = Settings(bottomNavTabs = unpinnedSettingsNav)
                                ),
                        ),
                    onAction = {},
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.onNodeWithText("Home").assertExists()
        composeRule.onNodeWithTag("bottom_nav_bar").assertExists()
        composeRule.onNodeWithTag("bottom_tab_inbox").assertExists()
        composeRule.onNodeWithTag("bottom_tab_home").assertExists()
        composeRule.onNodeWithTag("bottom_tab_feeds").assertExists()
        composeRule.onNodeWithTag("bottom_tab_starred").assertExists()
        composeRule.onNodeWithTag("bottom_tab_offline").assertExists()
        composeRule.onNodeWithTag("inbox_search_btn").assertDoesNotExist()
        composeRule.onNodeWithTag("inbox_spare_settings_btn").assertDoesNotExist()
        composeRule.onNodeWithText(sample.title).assertExists()
        composeRule.onNodeWithTag("star_btn_${sample.id}").assertDoesNotExist()
        composeRule.onNodeWithTag("archive_btn_${sample.id}").assertDoesNotExist()
        composeRule.onNodeWithTag("search_fab").assertExists()
        composeRule.onNodeWithTag("save_fab").assertDoesNotExist()

        composeRule.onNodeWithTag("inbox_tag_filter_drawer").assertDoesNotExist()
        composeRule.onNodeWithTag("inbox_tag_filter_btn").performClick()
        composeRule.onNodeWithTag("inbox_tag_filter_drawer").assertExists()
        composeRule.onNodeWithText("#llm-inference (1)").assertExists()
    }

    @Test
    fun feedsTabUsesCleanHeaderAndHidesTagsBehindFilterButton() {
        val feed =
            FeedItem(
                id = "feed-1",
                title = "arXiv cs.LG",
                url = "https://export.arxiv.org/rss/cs.LG",
                siteUrl = "https://arxiv.org",
                feedType = FeedType.ARXIV,
                unreadCount = 3,
            )
        val archivedFeed =
            FeedItem(
                id = "feed-archived-1",
                title = "Legacy Blog",
                url = "https://legacy.example.com/rss.xml",
                siteUrl = "https://legacy.example.com",
                feedType = FeedType.RSS,
                unreadCount = 1,
                isActive = false,
            )
        val tag = TagItem(id = "tag-1", name = "ml-systems", unreadCount = 2)
        val dispatched = mutableListOf<MainAction>()
        val feedsFlow =
            MutableStateFlow(
                FeedsUiState(
                    isInitialLoading = false,
                    feeds = listOf(feed, archivedFeed),
                    tags = listOf(tag),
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
                        when (action) {
                            is MainAction.SetFeedSortOrder ->
                                feedsFlow.value =
                                    feedsFlow.value.copy(
                                        settings =
                                            feedsFlow.value.settings.copy(
                                                feedSortOrder = action.sortOrder
                                            )
                                    )
                            is MainAction.SetShowArchivedFeeds ->
                                feedsFlow.value =
                                    feedsFlow.value.copy(
                                        filterState =
                                            feedsFlow.value.filterState.copy(
                                                showArchived = action.show
                                            )
                                    )
                            else -> Unit
                        }
                    },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.onNodeWithText("Feeds & Tags").assertDoesNotExist()
        composeRule.onNodeWithTag("feeds_filter_drawer").assertDoesNotExist()
        composeRule.onNodeWithTag("feed_row_feed-1").assertExists()
        composeRule.onNodeWithText("arxiv.org").assertExists()
        composeRule.onNodeWithTag("archived_feed_row_feed-archived-1").assertDoesNotExist()

        composeRule.onNodeWithTag("feeds_sort_btn").performClick()
        composeRule.onNodeWithTag("feeds_sort_subscribed").assertExists()
        composeRule.onNodeWithTag("feeds_sort_unread").assertExists().performClick()

        composeRule.onNodeWithTag("feeds_filter_btn").performClick()
        composeRule.onNodeWithTag("feeds_filter_drawer").assertExists()
        composeRule.onNodeWithText("#ml-systems (2)").assertExists()
        composeRule.onNodeWithTag("feeds_show_archived_chip").assertExists().performClick()

        composeRule.onNodeWithTag("archived_feed_row_feed-archived-1").assertExists()
        composeRule.onNodeWithText("legacy.example.com · 1 new").assertExists()
        composeRule.onNodeWithTag("unarchive_feed_feed-archived-1").performClick()
        org.junit.Assert.assertTrue(
            dispatched.contains(MainAction.ToggleFeedArchive("feed-archived-1"))
        )
    }

    @Test
    fun settingsTabNavigatesBetweenHubAndVisualDockAndServerSubpages() {
        val dispatched = mutableListOf<MainAction>()
        val navBackStackFlow = MutableStateFlow(tabBaseBackStack(AppTab.SETTINGS))
        val slices =
            MainScreenSlices.fromStatic(navBackStack = tabBaseBackStack(AppTab.SETTINGS))
                .copy(navBackStack = navBackStackFlow)
        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices = slices,
                    onAction = { action ->
                        dispatched.add(action)
                        when (action) {
                            is MainAction.OpenSettingsSubpage ->
                                navBackStackFlow.value =
                                    tabBaseBackStack(AppTab.SETTINGS) +
                                        RocheNavKey.SettingsPage(action.page)
                            MainAction.CloseSettingsSubpage,
                            MainAction.ResetSettingsToHub ->
                                navBackStackFlow.value = tabBaseBackStack(AppTab.SETTINGS)
                            else -> Unit
                        }
                    },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.onNodeWithTag("settings_server_row").performScrollTo().assertExists()
        composeRule.onNodeWithTag("settings_appearance_row").performScrollTo().assertExists()
        composeRule.onNodeWithTag("settings_nav_row").performScrollTo().assertExists()
        composeRule.onNodeWithTag("settings_data_row").performScrollTo().assertExists()
        composeRule
            .onNodeWithText("Home · Inbox · Lists · Feeds · Boards")
            .performScrollTo()
            .assertExists()
        composeRule.onNodeWithTag("settings_unpinned_tab_starred").performScrollTo().assertExists()
        composeRule.onNodeWithTag("settings_unpinned_tab_boards").assertDoesNotExist()
        composeRule.onNodeWithTag("settings_unpinned_tab_diary").performScrollTo().assertExists()
        composeRule.onNodeWithTag("settings_unpinned_tab_queue").performScrollTo().assertExists()
        composeRule.onNodeWithTag("settings_unpinned_tab_offline").performScrollTo().assertExists()
        composeRule.onNodeWithTag("settings_unpinned_tab_settings").assertDoesNotExist()

        composeRule.onNodeWithTag("settings_appearance_row").performScrollTo().performClick()
        composeRule.onNodeWithTag("theme_system_btn").assertExists()
        composeRule.onNodeWithTag("theme_dark_btn").assertExists()
        composeRule.onNodeWithTag("theme_paper_btn").assertExists()
        composeRule.onNodeWithTag("collection_draws_home_toggle").performScrollTo().assertExists()
        composeRule.onNodeWithTag("settings_subpage_back_btn").performClick()

        composeRule.onNodeWithTag("settings_data_row").performScrollTo().performClick()
        composeRule.onNodeWithTag("import_opml_btn").assertExists()
        composeRule.onNodeWithTag("export_opml_btn").assertExists()
        composeRule.onNodeWithTag("settings_subpage_back_btn").performClick()

        composeRule.onNodeWithTag("settings_nav_row").performScrollTo().performClick()
        composeRule.onNodeWithText("Navigation Bar").assertExists()
        composeRule.onNodeWithTag("dock_slot_1").performClick()
        composeRule.onNodeWithTag("dock_candidate_offline").performClick()
        composeRule.onNodeWithTag("reset_bottom_nav_btn").assertDoesNotExist()
        composeRule.onNodeWithTag("nav_settings_more_btn").performClick()
        composeRule.onNodeWithTag("reset_bottom_nav_btn").performClick()
        org.junit.Assert.assertFalse(dispatched.contains(MainAction.ResetBottomNavTabs))
        composeRule.onNodeWithTag("confirm_reset_bottom_nav_btn").performClick()
        org.junit.Assert.assertTrue(
            dispatched.contains(MainAction.SetBottomNavSlot(1, AppTab.OFFLINE))
        )
        org.junit.Assert.assertTrue(dispatched.contains(MainAction.ResetBottomNavTabs))
        composeRule.onNodeWithTag("settings_subpage_back_btn").performClick()

        composeRule.onNodeWithTag("settings_server_row").performScrollTo().performClick()
        composeRule.onNodeWithText("Server & Pairing").assertExists()
        composeRule.onNodeWithTag("server_url_input").assertExists()
        composeRule.onNodeWithTag("pairing_code_input").assertExists()
        composeRule.onNodeWithTag("bearer_token_input").assertExists()
    }

    @Test
    fun readerTypographyDrawerAndSearchScopeFiltersRenderAndDispatch() {
        val dispatched = mutableListOf<MainAction>()
        val entry =
            createSampleEntry()
                .copy(contentHtml = "<h2>Architecture</h2><p>Autoregressive decoding details.</p>")
        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices =
                        MainScreenSlices.fromStatic(
                            navBackStack =
                                listOf(
                                    RocheNavKey.Tab(AppTab.HOME),
                                    RocheNavKey.Search,
                                    RocheNavKey.Reader(entry.id),
                                ),
                            readerState =
                                ReaderUiState(
                                    selectedReaderEntryId = entry.id,
                                    entryById = mapOf(entry.id to entry),
                                    isSearchOpen = true,
                                ),
                            searchState =
                                SearchUiState(
                                    isSearchOpen = true,
                                    searchQuery = "Wait-free",
                                    searchResults = listOf(entry),
                                    allEntries = listOf(entry),
                                ),
                        ),
                    onAction = { dispatched.add(it) },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.onNodeWithText("← Search").assertExists()
        composeRule.onNodeWithTag("reader_typography_btn").performClick()
        composeRule.onNodeWithTag("reader_typography_drawer").assertExists()
        composeRule.onNodeWithTag("reader_theme_system_btn").assertExists()
        composeRule.onNodeWithText("SECTIONS (1)").assertExists()
        composeRule
            .onNode(
                hasText("Architecture") and hasAnyAncestor(hasTestTag("reader_typography_drawer"))
            )
            .assertExists()
        composeRule.onNodeWithTag("reader_font_larger_btn").performClick()
        org.junit.Assert.assertTrue(dispatched.any { it is MainAction.SetReaderFontScale })
    }

    @Test
    fun searchOverlayRendersScopeStripMatchSnippetAndCloseButton() {
        val dispatched = mutableListOf<MainAction>()
        val entry = createSampleEntry()
        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices =
                        MainScreenSlices.fromStatic(
                            navBackStack = listOf(RocheNavKey.Tab(AppTab.HOME), RocheNavKey.Search),
                            searchState =
                                SearchUiState(
                                    isSearchOpen = true,
                                    searchQuery = "Wait-free",
                                    searchResults = listOf(entry),
                                ),
                        ),
                    onAction = { dispatched.add(it) },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.onNodeWithTag("search_overlay").assertExists()
        composeRule.onNodeWithTag("search_fab").assertDoesNotExist()
        composeRule.onNodeWithTag("search_scope_papers").assertExists()
        composeRule.onNodeWithTag("search_match_snippet_${entry.id}").assertExists()
        composeRule.onNodeWithTag("search_scope_videos").performScrollTo().performClick()
        composeRule.onNodeWithText("No results in Videos for \"Wait-free\".").assertExists()
        composeRule.onNodeWithTag("close_search_btn").performClick()
        org.junit.Assert.assertTrue(dispatched.contains(MainAction.CloseSearch))
    }

    @Test
    fun homeTabRendersWidgetsAndFloatingMagnifyingGlassOpensSearch() {
        val sample = createSampleEntry()
        val navBackStackFlow = MutableStateFlow(listOf<RocheNavKey>(RocheNavKey.Tab(AppTab.HOME)))
        val shellFlow =
            MutableStateFlow(ShellUiState(activeTab = AppTab.HOME, isInitialLoading = false))
        val searchFlow = MutableStateFlow(SearchUiState(allEntries = listOf(sample)))
        val slices =
            MainScreenSlices.fromStatic(
                    homeState = HomeUiState(isInitialLoading = false, allEntries = listOf(sample)),
                    inboxState =
                        InboxUiState(
                            isInitialLoading = false,
                            visibleEntries = listOf(sample),
                            allEntries = listOf(sample),
                        ),
                )
                .copy(
                    navBackStack = navBackStackFlow,
                    shellState = shellFlow,
                    searchState = searchFlow,
                )
        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices = slices,
                    onAction = { action ->
                        when (action) {
                            MainAction.OpenSearch -> {
                                searchFlow.update { it.copy(isSearchOpen = true) }
                                navBackStackFlow.value =
                                    listOf(RocheNavKey.Tab(AppTab.HOME), RocheNavKey.Search)
                            }
                            MainAction.CloseSearch -> {
                                searchFlow.update { it.copy(isSearchOpen = false) }
                                navBackStackFlow.value = listOf(RocheNavKey.Tab(AppTab.HOME))
                            }
                            else -> {}
                        }
                    },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.onNodeWithTag("home_screen").assertExists()
        composeRule.onNodeWithTag("home_widget_pulse").assertDoesNotExist()
        composeRule.onNodeWithTag("home_widget_collection_draw").assertDoesNotExist()
        composeRule.onNodeWithTag("home_bottom_two_column_row").assertDoesNotExist()
        composeRule.onNodeWithTag("home_widget_recent_diary").assertDoesNotExist()
        composeRule.onNodeWithTag("home_open_diary_btn").assertDoesNotExist()
        composeRule.onNodeWithTag("home_widget_inbox").assertExists()
        composeRule.onNodeWithTag("home_open_inbox_btn").assertExists()
        composeRule.onNodeWithTag("home_spare_settings_btn").assertExists()
        composeRule.onNodeWithTag("home_search_btn").assertDoesNotExist()
        composeRule.onNodeWithTag("home_widget_queue_want").performScrollTo().assertExists()
        composeRule.onNodeWithTag("home_open_queue_btn").performScrollTo().assertExists()
        composeRule.onNodeWithTag("home_open_offline_btn").performScrollTo().assertExists()
        val saveFabBounds =
            composeRule.onNodeWithTag("save_fab").assertExists().fetchSemanticsNode().boundsInRoot
        val searchFabBounds =
            composeRule.onNodeWithTag("search_fab").assertExists().fetchSemanticsNode().boundsInRoot
        org.junit.Assert.assertTrue(
            "Expected search_fab above save_fab without overlap",
            searchFabBounds.bottom <= saveFabBounds.top,
        )
        composeRule.onNodeWithTag("global_sync_indicator").assertDoesNotExist()

        shellFlow.update { it.copy(isSyncing = true) }
        composeRule.onNodeWithTag("global_sync_indicator").assertExists()
        composeRule.onNodeWithTag("global_sync_pill").assertDoesNotExist()
        shellFlow.update { it.copy(isSyncing = false) }

        composeRule.onNodeWithTag("search_fab").performClick()
        composeRule.onNodeWithTag("search_overlay").assertExists()
        composeRule.onNodeWithTag("close_search_btn").performClick()
        composeRule.onNodeWithTag("home_screen").assertExists()
    }

    @Test
    fun homeTabShowsCollectionDrawWidgetWhenEnabledAndInvokesOpenAndJumpActions() {
        val draw =
            CollectionDrawSnapshot(
                collectionId = "col-jazz-canon",
                collectionTitle = "Jazz Canon",
                entryId = "album-entry-11",
                title = "Sample Album",
                creator = "Sample Artist",
                releaseDate = "1972",
                tags = listOf("rock"),
                drawNumber = 11,
                totalCount = 50,
                youtubeMusicId = "OLAK5uy_sample_playlist",
                wikipediaUrl = "https://en.wikipedia.org/wiki/Sample_Album",
            )
        val openedDraws = mutableListOf<CollectionDrawSnapshot>()
        val actions = mutableListOf<MainAction>()

        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices =
                        MainScreenSlices.fromStatic(
                            homeState =
                                HomeUiState(
                                    isInitialLoading = false,
                                    catalog =
                                        CatalogSnapshot(
                                            generators =
                                                listOf(
                                                    CollectionGeneratorState(
                                                        collectionId = "col-jazz-canon",
                                                        collectionTitle = "Jazz Canon",
                                                        enabled = true,
                                                        currentDraw = draw,
                                                        consumedCount = 10,
                                                        abandonedCount = 0,
                                                        totalCount = 50,
                                                    )
                                                )
                                        ),
                                )
                        ),
                    onAction = { actions.add(it) },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                    onOpenCollectionDraw = { openedDraws.add(it) },
                )
            }
        }

        composeRule.onNodeWithTag("home_widget_inbox").assertExists()
        composeRule.onNodeWithTag("home_bottom_two_column_row").assertExists()
        composeRule.onNodeWithTag("home_widget_queue_want").assertExists()
        composeRule.onNodeWithTag("home_widget_collection_draw").assertExists()
        composeRule.onNodeWithTag("home_widget_recent_diary").assertDoesNotExist()

        val inboxBounds = composeRule.onNodeWithTag("home_widget_inbox").getUnclippedBoundsInRoot()
        val queueBounds =
            composeRule.onNodeWithTag("home_widget_queue_want").getUnclippedBoundsInRoot()
        val drawBounds =
            composeRule.onNodeWithTag("home_widget_collection_draw").getUnclippedBoundsInRoot()
        org.junit.Assert.assertTrue(inboxBounds.width > queueBounds.width)
        org.junit.Assert.assertTrue(inboxBounds.width > drawBounds.width)
        org.junit.Assert.assertTrue(queueBounds.top >= inboxBounds.bottom)
        org.junit.Assert.assertTrue(drawBounds.top >= inboxBounds.bottom)
        org.junit.Assert.assertTrue(drawBounds.left >= queueBounds.right)

        composeRule.onNodeWithTag("home_open_offline_btn").assertExists()
        composeRule.onNodeWithTag("collection_draw_cover").assertExists()
        composeRule.onNodeWithText("Sample Album  1972").assertExists()
        composeRule.onNodeWithText("Sample Artist").assertExists()
        composeRule.onNodeWithText("rock", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithTag("collection_draw_wiki_btn").assertExists()
        composeRule.onNodeWithTag("collection_draw_rank_btn").assertExists()
        composeRule.onNodeWithTag("collection_draw_skip_btn").assertExists()

        composeRule.onNodeWithTag("collection_draw_cover").performScrollTo().performClick()
        org.junit.Assert.assertEquals(listOf(draw), openedDraws)

        composeRule
            .onNodeWithTag("collection_draw_header_open_list_btn")
            .performScrollTo()
            .performClick()
        composeRule.onNodeWithTag("collection_draw_rank_btn").performScrollTo().performClick()
        composeRule.onNodeWithTag("collection_draw_skip_btn").performScrollTo().performClick()
        org.junit.Assert.assertEquals(
            listOf(
                MainAction.OpenCatalogCollection("col-jazz-canon"),
                MainAction.OpenDrawNoteDialog(
                    "col-jazz-canon",
                    DrawNoteDialogMode.FINISH_AND_RANK,
                ),
                MainAction.OpenDrawNoteDialog(
                    "col-jazz-canon",
                    DrawNoteDialogMode.ABANDON,
                ),
            ),
            actions,
        )
    }

    @Test
    fun homeTabKeepsFullWidthInboxWithTwoBottomColumnsOnWideViewport() {
        val entries =
            (1..6).map { index ->
                createSampleEntry()
                    .copy(
                        id = "wide-entry-$index",
                        title = "Full-Width Headline #$index",
                        readProgress = 0.0,
                    )
            }
        val draw =
            CollectionDrawSnapshot(
                collectionId = "col-1001-albums",
                collectionTitle = "1001 Albums",
                entryId = "album-wide-1",
                title = "Kind of Blue",
                creator = "Miles Davis",
                releaseDate = "1959",
                tags = listOf("jazz"),
                drawNumber = 14,
                totalCount = 1001,
                wikipediaUrl = "https://en.wikipedia.org/wiki/Kind_of_Blue",
            )
        composeRule.setContent {
            RocheTheme {
                Box(modifier = Modifier.requiredSize(width = 720.dp, height = 640.dp)) {
                    MainScreen(
                        slices =
                            MainScreenSlices.fromStatic(
                                homeState =
                                    HomeUiState(
                                        isInitialLoading = false,
                                        allEntries = entries,
                                        catalog =
                                            CatalogSnapshot(
                                                generators =
                                                    listOf(
                                                        CollectionGeneratorState(
                                                            collectionId = "col-1001-albums",
                                                            collectionTitle = "1001 Albums",
                                                            enabled = true,
                                                            currentDraw = draw,
                                                            consumedCount = 13,
                                                            abandonedCount = 0,
                                                            totalCount = 1001,
                                                        )
                                                    )
                                            ),
                                    )
                            ),
                        onAction = {},
                        onShareEntry = {},
                        onOpenExternalUrl = {},
                    )
                }
            }
        }

        composeRule.onNodeWithTag("home_widget_inbox").assertExists()
        composeRule.onNodeWithTag("home_bottom_two_column_row").assertExists()
        composeRule.onNodeWithTag("home_widget_queue_want").assertExists()
        composeRule.onNodeWithTag("home_widget_collection_draw").assertExists()
        composeRule.onNodeWithTag("home_open_offline_btn").assertExists()
        composeRule.onNodeWithText("Collection Draw").assertExists()
        composeRule.onNodeWithTag("home_widget_recent_diary").assertDoesNotExist()

        val inboxBounds = composeRule.onNodeWithTag("home_widget_inbox").getUnclippedBoundsInRoot()
        val queueBounds =
            composeRule.onNodeWithTag("home_widget_queue_want").getUnclippedBoundsInRoot()
        val drawBounds =
            composeRule.onNodeWithTag("home_widget_collection_draw").getUnclippedBoundsInRoot()
        org.junit.Assert.assertTrue(inboxBounds.width >= 600.dp)
        org.junit.Assert.assertTrue(inboxBounds.width > queueBounds.width)
        org.junit.Assert.assertTrue(inboxBounds.width > drawBounds.width)
        org.junit.Assert.assertTrue(queueBounds.top >= inboxBounds.bottom)
        org.junit.Assert.assertTrue(drawBounds.top >= inboxBounds.bottom)
        org.junit.Assert.assertTrue(drawBounds.left >= queueBounds.right)
    }

    @Test
    fun backFromReaderPreservesExactScrollPositionInInboxList() {
        val entries =
            (0 until 40).map { index ->
                createSampleEntry()
                    .copy(
                        id = "entry-$index",
                        title = "Scrollable Article Headline #$index",
                        contentType = ContentType.ARTICLE,
                        isFavorite = false,
                        isCachedOffline = false,
                    )
            }
        val navBackStackFlow = MutableStateFlow(tabBaseBackStack(AppTab.INBOX))
        val entryById = entries.associateBy { it.id }
        val readerFlow =
            MutableStateFlow(ReaderUiState(entryById = entryById, activeTab = AppTab.INBOX))
        val slices =
            MainScreenSlices.fromStatic(
                    navBackStack = tabBaseBackStack(AppTab.INBOX),
                    inboxState =
                        InboxUiState(
                            isInitialLoading = false,
                            visibleEntries = entries,
                            allEntries = entries,
                        ),
                )
                .copy(navBackStack = navBackStackFlow, readerState = readerFlow)

        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices = slices,
                    onAction = { action ->
                        when (action) {
                            is MainAction.OpenReader -> {
                                readerFlow.update {
                                    it.copy(
                                        selectedReaderEntryId = action.entryId,
                                        activeReaderEntry = entryById[action.entryId],
                                    )
                                }
                                navBackStackFlow.value =
                                    tabBaseBackStack(AppTab.INBOX) +
                                        RocheNavKey.Reader(action.entryId)
                            }
                            MainAction.CloseReader -> {
                                readerFlow.update {
                                    it.copy(selectedReaderEntryId = null, activeReaderEntry = null)
                                }
                                navBackStackFlow.value = tabBaseBackStack(AppTab.INBOX)
                            }
                            else -> {}
                        }
                    },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.onNodeWithTag("inbox_list").performScrollToIndex(30)
        composeRule.onNodeWithText("Scrollable Article Headline #30").assertIsDisplayed()
        composeRule.onNodeWithText("Scrollable Article Headline #0").assertDoesNotExist()

        composeRule.onNodeWithText("Scrollable Article Headline #30").performClick()
        composeRule.onNodeWithText("← Inbox").assertIsDisplayed()

        composeRule.onNodeWithText("← Inbox").performClick()
        composeRule.onNodeWithText("Scrollable Article Headline #30").assertIsDisplayed()
        composeRule.onNodeWithText("Scrollable Article Headline #0").assertDoesNotExist()
    }

    @Test
    fun feedsTabShowsArchivedOnlyEmptyMessageWhenAllFeedsAreArchived() {
        val archivedFeed =
            FeedItem(
                id = "feed-archived-only",
                title = "Archived Journal",
                url = "https://journal.example.com/rss.xml",
                siteUrl = "https://journal.example.com",
                feedType = FeedType.RSS,
                unreadCount = 0,
                isActive = false,
            )

        val feedsFlow =
            MutableStateFlow(
                FeedsUiState(
                    isInitialLoading = false,
                    feeds = listOf(archivedFeed),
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
                        if (action is MainAction.SetShowArchivedFeeds) {
                            feedsFlow.value =
                                feedsFlow.value.copy(
                                    filterState =
                                        feedsFlow.value.filterState.copy(showArchived = action.show)
                                )
                        }
                    },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule
            .onNodeWithText("No active feeds. Enable Show paused in Filter to view paused feeds.")
            .assertExists()
        composeRule.onNodeWithTag("empty_show_archived_btn").assertExists().performClick()
        composeRule.onNodeWithTag("archived_feed_row_feed-archived-only").assertExists()
    }

    @Test
    fun inboxShowsLoadingStateInsteadOfEmptyMessageDuringInitialDbLoad() {
        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices =
                        MainScreenSlices.fromStatic(
                            navBackStack = tabBaseBackStack(AppTab.INBOX),
                            shellState =
                                ShellUiState(activeTab = AppTab.INBOX, isInitialLoading = true),
                            inboxState = InboxUiState(isInitialLoading = true),
                        ),
                    onAction = {},
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.onNodeWithTag("inbox_loading_state").assertExists()
        composeRule.onNodeWithText("Loading inbox…").assertExists()
        composeRule.onNodeWithText("0").assertDoesNotExist()
        composeRule.onNodeWithText("Your inbox is empty.").assertDoesNotExist()
    }

    @Test
    fun queueTabMiniPlayerAndFullscreenPodcastPlayerRenderAndDispatchActions() {
        val dispatched = mutableListOf<MainAction>()
        val audioEntry =
            createSampleEntry()
                .copy(
                    id = "ep-audio-1",
                    feedId = "feed-podcast-1",
                    feedTitle = "Oxide and Friends",
                    title = "Async Rust in Production",
                    contentType = ContentType.AUDIO,
                    audioUrl = "https://cdn.oxide.computer/ep1.mp3",
                    duration = "01:12:00",
                    isCachedOffline = false,
                )
        val articleEntry =
            createSampleEntry()
                .copy(
                    id = "art-queued-1",
                    title = "Wait-Free Ring Buffers",
                    contentType = ContentType.ARTICLE,
                )

        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices =
                        MainScreenSlices.fromStatic(
                            navBackStack =
                                tabBaseBackStack(AppTab.QUEUE) +
                                    RocheNavKey.FullscreenPlayer(audioEntry.id),
                            readerState =
                                ReaderUiState(
                                    entryById =
                                        listOf(audioEntry, articleEntry).associateBy { it.id },
                                    audioQueueEntryIds = listOf(audioEntry.id, articleEntry.id),
                                ),
                        ),
                    playerStateFlow =
                        MutableStateFlow(
                            com.grayvines.roche.playback.PodcastPlayerState(
                                currentEntryId = audioEntry.id,
                                isPlaying = true,
                                positionMs = 120_000L,
                                durationMs = 3_600_000L,
                                playbackSpeed = 2.65f,
                            )
                        ),
                    onAction = { dispatched.add(it) },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.onNodeWithTag("fullscreen_podcast_player").assertExists()
        composeRule.onNodeWithTag("player_album_artwork").performClick()
        org.junit.Assert.assertTrue(dispatched.contains(MainAction.TogglePlayPause))
        composeRule.onNodeWithTag("player_speed_btn").assertExists()
        composeRule.onNodeWithTag("player_rewind_btn").performClick()
        org.junit.Assert.assertTrue(dispatched.contains(MainAction.SkipPlayerBySeconds(-15)))
        composeRule.onNodeWithTag("player_ff_btn").performClick()
        org.junit.Assert.assertTrue(dispatched.contains(MainAction.SkipPlayerBySeconds(30)))
        composeRule.onNodeWithTag("player_skip_next_btn").performClick()
        org.junit.Assert.assertTrue(dispatched.contains(MainAction.SkipToNextQueuedAudio))
        composeRule.onNodeWithTag("player_star_btn").performClick()
        org.junit.Assert.assertTrue(dispatched.contains(MainAction.ToggleStar(audioEntry.id)))
    }

    @Test
    fun queueTabDisplaysUnifiedInProgressAndWantQueue() {
        val inProgressArticle =
            createSampleEntry()
                .copy(
                    id = "art-in-progress-1",
                    title = "Halfway Through Compilers",
                    status = ItemStatus.UNREAD,
                    readProgress = 0.42,
                )
        val startedBook =
            DiaryEntryItem(
                id = "log-book-1",
                entryId = "book-started-1",
                kind = EntryKind.BOOK,
                title = "The Brothers Karamazov",
                creators = listOf("Fyodor Dostoevsky"),
                releaseYear = 1880,
                ts = "2026-11-20T10:00:00Z",
                monthKey = "2026-11",
                dateLabel = "Nov 20",
                status = ConsumptionStatus.STARTED,
                notes = "Part I",
                tier = null,
            )
        val wantQueueSummary =
            CatalogListSummary(
                collectionId = WANT_TO_READ_COLLECTION_ID,
                slug = "want:read",
                title = "Queue",
                isDynamic = false,
                role = CollectionRole.WANT,
                entryCount = 2,
                isPriorityScoped = false,
            )
        val overlappingWantRow =
            RankedCatalogEntry(
                entry =
                    CatalogEntryItem(
                        id = "art-in-progress-1",
                        kind = EntryKind.ARTICLE,
                        title = "Halfway Through Compilers",
                        creators = emptyList(),
                        url = "https://example.com/compilers",
                        publishedAt = null,
                        releaseYear = null,
                        summary = null,
                        thumbnailUrl = null,
                        identifiers = emptyList(),
                    ),
                rank = 1,
                mean = 0.0,
                variance = 1.0,
                scoreOutOfTen = 5.0,
                tier = null,
            )
        val freshWantRow =
            overlappingWantRow.copy(
                entry =
                    overlappingWantRow.entry.copy(
                        id = "art-queued-fresh",
                        title = "Fresh Queued Essay",
                    ),
                rank = 2,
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
                                    entryById = mapOf(inProgressArticle.id to inProgressArticle),
                                    catalog =
                                        CatalogSnapshot(
                                            wantQueues = listOf(wantQueueSummary),
                                            activeStartedEntries = listOf(startedBook),
                                            wantToReadEntryIds =
                                                setOf("art-in-progress-1", "art-queued-fresh"),
                                            wantEntryIds =
                                                setOf("art-in-progress-1", "art-queued-fresh"),
                                        ),
                                    activeWantQueue =
                                        CatalogCollectionUiState(
                                            collectionId = WANT_TO_READ_COLLECTION_ID,
                                            entries = listOf(overlappingWantRow, freshWantRow),
                                            totalCount = 2,
                                            isLoaded = true,
                                        ),
                                ),
                        ),
                    onAction = {},
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.onNodeWithTag("queue_list").assertExists()
        composeRule.onNodeWithTag("queue_in_progress_section").assertExists()
        composeRule.onNodeWithTag("queue_in_progress_art-in-progress-1").assertExists()
        composeRule.onNodeWithTag("queue_in_progress_book-started-1").assertExists()
        composeRule.onNodeWithTag("want_row_art-in-progress-1").assertExists()
        composeRule.onNodeWithTag("want_row_art-queued-fresh").assertExists()
        composeRule.onNodeWithText("42%", useUnmergedTree = true).assertExists()
    }

    @Test
    fun homeTabShowsContinueWidgetAndDeduplicatesInboxAndWantQueue() {
        val inProgressArticle =
            createSampleEntry()
                .copy(
                    id = "art-home-continue-1",
                    title = "Halfway Through Distributed Systems",
                    status = ItemStatus.UNREAD,
                    readProgress = 0.55,
                )
        val wantQueueSummary =
            CatalogListSummary(
                collectionId = WANT_TO_READ_COLLECTION_ID,
                slug = "want:read",
                title = "Queue",
                isDynamic = false,
                role = CollectionRole.WANT,
                entryCount = 1,
                isPriorityScoped = false,
            )
        val queuedPreviewRow =
            RankedCatalogEntry(
                entry =
                    CatalogEntryItem(
                        id = "art-home-continue-1",
                        kind = EntryKind.ARTICLE,
                        title = "Halfway Through Distributed Systems",
                        creators = emptyList(),
                        url = "https://example.com/dist-sys",
                        publishedAt = null,
                        releaseYear = null,
                        summary = null,
                        thumbnailUrl = null,
                        identifiers = emptyList(),
                    ),
                rank = 1,
                mean = 0.0,
                variance = 1.0,
                scoreOutOfTen = 5.0,
                tier = null,
            )

        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices =
                        MainScreenSlices.fromStatic(
                            homeState =
                                HomeUiState(
                                    isInitialLoading = false,
                                    allEntries = listOf(inProgressArticle),
                                    catalog =
                                        CatalogSnapshot(
                                            wantQueues = listOf(wantQueueSummary),
                                            wantToReadPreview = listOf(queuedPreviewRow),
                                            wantToReadEntryIds = setOf("art-home-continue-1"),
                                            wantEntryIds = setOf("art-home-continue-1"),
                                        ),
                                )
                        ),
                    onAction = {},
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.onNodeWithTag("home_widget_continue").assertExists()
        composeRule.onNodeWithTag("home_continue_item_art-home-continue-1").assertExists()
        composeRule.onNodeWithTag("home_inbox_item_art-home-continue-1").assertDoesNotExist()
        composeRule.onNodeWithTag("home_want_item_art-home-continue-1").assertDoesNotExist()
        composeRule
            .onNodeWithText("All unread items are currently in Continue above.")
            .performScrollTo()
            .assertExists()
        composeRule
            .onNodeWithText("All saved items are currently in Continue above.")
            .performScrollTo()
            .assertExists()
    }

    @Test
    fun homeQueueRendersCatalogCreatorsAndYearAndLongPressOpensQueueContextTarget() {
        val wantQueueSummary =
            CatalogListSummary(
                collectionId = WANT_TO_READ_COLLECTION_ID,
                slug = "want:read",
                title = "Queue",
                isDynamic = false,
                role = CollectionRole.WANT,
                entryCount = 2,
                isPriorityScoped = true,
            )
        val bookItem =
            RankedCatalogEntry(
                entry =
                    CatalogEntryItem(
                        id = "bk-home-1",
                        kind = EntryKind.BOOK,
                        title = "Piranesi",
                        creators = listOf("Susanna Clarke"),
                        url = null,
                        publishedAt = null,
                        releaseYear = 2020,
                        thumbnailUrl = null,
                        summary = null,
                        identifiers = emptyList(),
                    ),
                rank = 1,
                mean = 0.0,
                variance = 1.0,
                scoreOutOfTen = 5.0,
                tier = null,
            )
        val actions = mutableListOf<MainAction>()
        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices =
                        MainScreenSlices.fromStatic(
                            navBackStack = tabBaseBackStack(AppTab.HOME),
                            homeState =
                                HomeUiState(
                                    isInitialLoading = false,
                                    catalog =
                                        CatalogSnapshot(
                                            wantQueues = listOf(wantQueueSummary),
                                            wantToReadPreview = listOf(bookItem),
                                            wantEntryIds = setOf("bk-home-1", "bk-home-2"),
                                        ),
                                ),
                        ),
                    onAction = actions::add,
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.onNodeWithTag("home_want_item_bk-home-1").performScrollTo().assertIsDisplayed()
        composeRule
            .onNodeWithText("Susanna Clarke · 2020 · Book", useUnmergedTree = true)
            .assertExists()
        composeRule.onNodeWithTag("home_want_item_bk-home-1").performTouchInput { longClick() }
        val openCtx = actions.last() as MainAction.OpenCatalogEntryContextSheet
        org.junit.Assert.assertEquals(WANT_TO_READ_COLLECTION_ID, openCtx.target.sourceCollectionId)
        org.junit.Assert.assertEquals("Queue", openCtx.target.sourceCollectionTitle)
        org.junit.Assert.assertTrue(openCtx.target.isWantQueueSource)
        org.junit.Assert.assertTrue(openCtx.target.canModifySourceList)
        org.junit.Assert.assertTrue(openCtx.target.canRankInSourceList)
    }

    private fun createSampleEntry(): InboxEntry =
        InboxEntry(
            id = "item-1",
            feedId = "feed-arxiv-cs-lg",
            feedTitle = "arXiv cs.LG",
            title = "Speculative Decoding with Quantized Draft Models on Edge NPU Targets",
            url = "https://arxiv.org/abs/2603.11842",
            author = "Chen, Alvarez, K. Sato",
            summary = "Wait-free verification schedules reduce token latency.",
            contentText = null,
            contentHtml = "<p>Autoregressive decoding from large language models.</p>",
            contentType = ContentType.PDF,
            status = ItemStatus.UNREAD,
            isFavorite = true,
            isCachedOffline = true,
            publishedAt = "18m",
            createdAt = "2026-03-29T10:00:00Z",
            readProgress = 0.35,
            thumbnailMediaId = "media-paper-1",
            duration = null,
            tags = listOf("llm-inference"),
        )
}
