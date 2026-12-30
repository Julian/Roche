package com.grayvines.roche

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.accessibility.enableAccessibilityChecks
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.tryPerformAccessibilityChecks
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardSummary
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.BoardOrderMode
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.ListStatusFilter
import com.grayvines.roche.model.ThemeMode
import com.grayvines.roche.ui.boards.BoardsUiState
import com.grayvines.roche.ui.catalog.CatalogCollectionUiState
import com.grayvines.roche.ui.catalog.CreateCustomListBottomSheet
import com.grayvines.roche.ui.diary.EditDiaryLogBottomSheet
import com.grayvines.roche.ui.inbox.AddUrlOrFeedBottomSheet
import com.grayvines.roche.ui.shell.AddSheetMode
import com.grayvines.roche.ui.shell.ListsUiState
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainScreen
import com.grayvines.roche.ui.shell.MainScreenSlices
import com.grayvines.roche.ui.shell.tabBaseBackStack
import com.grayvines.roche.ui.theme.RocheTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class UnifiedFilterAndSheetsUiTest {
    @get:Rule val composeRule = createComposeRule()

    @Before
    fun enableAtf() {
        composeRule.enableAccessibilityChecks()
    }

    @Test
    fun addUrlOrFeedSheetHandlesPodcastToggleYoutubeAndArxivAutoDetection() {
        var savedUrl = ""
        var savedType: FeedType? = null
        var dismissed = false

        composeRule.setContent {
            RocheTheme(themeMode = ThemeMode.LIGHT) {
                AddUrlOrFeedBottomSheet(
                    initialUrl = "",
                    defaultMode = AddSheetMode.SUBSCRIBE_FEED,
                    onDismiss = { dismissed = true },
                    onSave = { url, _, _, _, feedType, _ ->
                        savedUrl = url
                        savedType = feedType
                    },
                )
            }
        }

        // Blank subscribe sheet has submit disabled and 3-option feed type selector visible;
        // passes ATF
        composeRule.onNodeWithTag("add_sheet_submit_btn").assertIsNotEnabled()
        composeRule.onNodeWithTag("add_feed_type_selector").assertIsDisplayed()
        composeRule.onNodeWithTag("add_feed_type_auto").assertIsDisplayed()
        composeRule.onNodeWithTag("add_feed_type_rss").assertIsDisplayed()
        composeRule.onNodeWithTag("add_feed_type_podcast").assertIsDisplayed()
        composeRule.onRoot().tryPerformAccessibilityChecks()

        // Switching to Queue on a blank form and back to Subscribe Feed works cleanly
        composeRule.onNodeWithTag("add_mode_want_to_read").performClick()
        composeRule.onNodeWithTag("add_mode_subscribe_feed").performClick()

        // YouTube video URL hides feed type selector and announces YouTube detection
        composeRule
            .onNodeWithTag("add_sheet_url_input")
            .performTextReplacement("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        composeRule.onNodeWithTag("add_feed_youtube_detected").assertIsDisplayed()
        composeRule.onNodeWithTag("add_feed_type_selector").assertDoesNotExist()

        // arXiv feed hides feed type selector and announces arXiv detection
        composeRule
            .onNodeWithTag("add_sheet_url_input")
            .performTextReplacement("https://rss.arxiv.org/rss/cs.AI")
        composeRule.onNodeWithTag("add_feed_arxiv_detected").assertIsDisplayed()
        composeRule.onNodeWithTag("add_feed_type_selector").assertDoesNotExist()

        // Podcast URL restores feed type selector, announces auto-detection, and honors explicit
        // Podcast selection
        composeRule
            .onNodeWithTag("add_sheet_url_input")
            .performTextReplacement("https://example.com/podcast.xml")
        composeRule.onNodeWithTag("add_feed_podcast_detected").assertIsDisplayed()
        composeRule.onNodeWithTag("add_feed_type_podcast").performScrollTo().performClick()
        composeRule.onNodeWithTag("add_sheet_submit_btn").assertIsEnabled().performClick()
        assertEquals("https://example.com/podcast.xml", savedUrl)
        assertEquals(FeedType.PODCAST, savedType)
        assertFalse(dismissed)
    }

    @Test
    fun createCustomListBottomSheetValidatesTrimsAndGuardsUnsavedDraft() {
        var createdTitle = ""
        var dismissed = false

        composeRule.setContent {
            RocheTheme(themeMode = ThemeMode.LIGHT) {
                CreateCustomListBottomSheet(
                    onDismiss = { dismissed = true },
                    onCreate = { createdTitle = it },
                )
            }
        }

        composeRule.onNodeWithTag("create_list_confirm_btn").assertIsNotEnabled()
        composeRule.onRoot().tryPerformAccessibilityChecks()

        composeRule.onNodeWithTag("create_list_title_field").performTextReplacement("  Sci-Fi  ")
        composeRule.onNodeWithTag("create_list_cancel_btn").performClick()
        composeRule.onNodeWithTag("discard_changes_dialog").assertIsDisplayed()
        composeRule.onNodeWithTag("discard_changes_keep_btn").performClick()
        assertFalse(dismissed)

        composeRule.onNodeWithTag("create_list_confirm_btn").assertIsEnabled().performClick()
        assertEquals("Sci-Fi", createdTitle)
    }

    @Test
    fun boardsMultiBoardHeaderSwitcherSelectsBoardAndPassesAtf() {
        val dispatched = mutableListOf<MainAction>()
        val hn = sampleBoard(id = "board-hn", title = "Hacker News")
        val lobsters = sampleBoard(id = "board-lob", title = "Lobsters", isPaused = true)

        composeRule.setContent {
            RocheTheme(themeMode = ThemeMode.DARK) {
                MainScreen(
                    slices =
                        MainScreenSlices.fromStatic(
                            navBackStack = tabBaseBackStack(AppTab.BOARDS),
                            boardsState =
                                BoardsUiState(
                                    isInitialLoading = false,
                                    boards = listOf(hn, lobsters),
                                    boardItemsByBoardId =
                                        mapOf(hn.id to listOf(sampleStory(hn.id))),
                                    selectedBoardId = hn.id,
                                ),
                        ),
                    onAction = { dispatched.add(it) },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.onNodeWithTag("board_switcher_btn").assertIsDisplayed()
        composeRule.onRoot().tryPerformAccessibilityChecks()

        composeRule.onNodeWithTag("board_switcher_btn").performClick()
        composeRule.onNodeWithTag("board_chip_board-lob").performClick()
        assertTrue(dispatched.contains(MainAction.SelectBoard("board-lob")))
    }

    @Test
    fun rankedListUnifiedFilterDrawerMultiselectStatusTierAndTypePassesAtf() {
        val dispatched = mutableListOf<MainAction>()
        val list =
            CatalogListSummary(
                collectionId = "col-canon",
                slug = "canon",
                title = "2026 Canon",
                isDynamic = false,
                role = CollectionRole.LIST,
                entryCount = 2,
                isPriorityScoped = false,
            )
        val entries =
            listOf(
                sampleRanked("e-1", EntryKind.BOOK, "Dune", 'S'),
                sampleRanked("e-2", EntryKind.ALBUM, "Kind of Blue", 'A'),
            )
        composeRule.setContent {
            RocheTheme(themeMode = ThemeMode.LIGHT) {
                MainScreen(
                    slices =
                        MainScreenSlices.fromStatic(
                            navBackStack = tabBaseBackStack(AppTab.LISTS),
                            listsState =
                                ListsUiState(
                                    isInitialLoading = false,
                                    catalog = CatalogSnapshot(lists = listOf(list)),
                                    selectedCatalogCollectionId = list.collectionId,
                                    activeCollection =
                                        CatalogCollectionUiState(
                                            collectionId = list.collectionId,
                                            entries = entries,
                                            totalCount = 2,
                                            allTotalCount = 2,
                                            filteredTotalCount = 2,
                                            selectedStatus = ListStatusFilter.ALL,
                                            defaultStatus = ListStatusFilter.ALL,
                                            tierCounts = mapOf('S' to 1, 'A' to 1),
                                            kindCounts =
                                                listOf(EntryKind.BOOK to 1, EntryKind.ALBUM to 1),
                                            isLoaded = true,
                                        ),
                                ),
                        ),
                    onAction = { dispatched.add(it) },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        // Open unified filter drawer and verify multiselect Status + Tier + Media Type
        composeRule.onNodeWithTag("list_filter_btn").performClick()
        composeRule.onNodeWithTag("list_filter_drawer").assertIsDisplayed()
        composeRule.onRoot().tryPerformAccessibilityChecks()

        // Unchecking "New" from ALL yields ENGAGED (Started & Finished)
        composeRule.onNodeWithTag("list_status_new").performClick()
        assertTrue(
            dispatched.contains(
                MainAction.SetCatalogCollectionStatusFilter("col-canon", ListStatusFilter.ENGAGED)
            )
        )

        composeRule.onNodeWithTag("list_tier_s").performClick()
        assertTrue(dispatched.contains(MainAction.SetCatalogCollectionTierFilter("col-canon", 'S')))

        composeRule.onNodeWithTag("list_kind_book").performClick()
        assertTrue(
            dispatched.contains(
                MainAction.SetCatalogCollectionKindFilter("col-canon", EntryKind.BOOK)
            )
        )
    }

    @Test
    fun editDiaryLogBottomSheetPassesAtfInLightTheme() {
        val log =
            DiaryEntryItem(
                id = "log-atf-1",
                entryId = "entry-1",
                title = "Stalker",
                kind = EntryKind.MOVIE,
                creators = listOf("Andrei Tarkovsky"),
                releaseYear = 1979,
                ts = "2026-04-01T12:00:00Z",
                monthKey = "2026-04",
                dateLabel = "Apr 1",
                status = ConsumptionStatus.CONSUMED,
                notes = "Atmospheric.",
                tier = 'S',
                thumbnailUrl = null,
            )

        composeRule.setContent {
            RocheTheme(themeMode = ThemeMode.LIGHT) {
                EditDiaryLogBottomSheet(
                    log = log,
                    onDismiss = {},
                    onSave = { _, _, _ -> },
                    onDelete = {},
                )
            }
        }

        composeRule.onNodeWithTag("edit_diary_bottom_sheet").assertIsDisplayed()
        composeRule.onRoot().tryPerformAccessibilityChecks()
    }

    private fun sampleBoard(id: String, title: String, isPaused: Boolean = false): BoardSummary =
        BoardSummary(
            id = id,
            adapterType = BoardAdapterType.HACKER_NEWS,
            sourceKey = "top",
            sourceUrl = "https://news.ycombinator.com",
            sourceConfigJson = """{"section":"top"}""",
            title = title,
            orderMode = BoardOrderMode.RANKED,
            pollInterval = 60,
            isActive = !isPaused,
            lastPolledAt = "2026-06-01T10:00:00Z",
            snapshotFetchedAt = "2026-06-01T10:00:00Z",
            visibleItemCount = 1,
            dismissedItemCount = 0,
        )

    private fun sampleStory(boardId: String): BoardItemView =
        BoardItemView(
            boardId = boardId,
            externalId = "story-1",
            rank = 1,
            title = "Designing Reliable Distributed Storage",
            url = "https://example.com/storage",
            discussionUrl = "https://news.ycombinator.com/item?id=1",
            author = "alice",
            domain = "example.com",
            publishedAt = "2026-06-01T09:00:00Z",
            score = 240,
            commentCount = 85,
            summary = null,
            selfTextHtml = null,
        )

    private fun sampleRanked(
        id: String,
        kind: EntryKind,
        title: String,
        tier: Char,
    ): RankedCatalogEntry =
        RankedCatalogEntry(
            entry =
                CatalogEntryItem(
                    id = id,
                    kind = kind,
                    title = title,
                    creators = listOf("Author"),
                    url = null,
                    publishedAt = null,
                    releaseYear = 1965,
                    summary = null,
                    thumbnailUrl = null,
                    identifiers = emptyList(),
                ),
            rank = 1,
            mean = 1.0,
            variance = 0.5,
            scoreOutOfTen = 9.0,
            tier = tier,
        )
}
