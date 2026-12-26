package com.grayvines.roche

import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardReaderContent
import com.grayvines.roche.data.boards.BoardSummary
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.BoardOrderMode
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.model.TagItem
import com.grayvines.roche.ui.boards.BoardReaderUiState
import com.grayvines.roche.ui.boards.BoardStoryContextTarget
import com.grayvines.roche.ui.boards.BoardsUiState
import com.grayvines.roche.ui.shell.ActiveModalSheet
import com.grayvines.roche.ui.shell.InboxUiState
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainScreen
import com.grayvines.roche.ui.shell.MainScreenSlices
import com.grayvines.roche.ui.shell.ModalUiState
import com.grayvines.roche.ui.shell.OfflineUiState
import com.grayvines.roche.ui.shell.RocheNavKey
import com.grayvines.roche.ui.shell.SettingsNavKey
import com.grayvines.roche.ui.shell.tabBaseBackStack
import com.grayvines.roche.ui.theme.RocheTheme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class TopBarOverflowConsistencyTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun unscopedInboxPlacesOverflowRightmostAndGuardsDismissAll() {
        val dispatched = mutableListOf<MainAction>()
        val entry = sampleEntry()
        val tag = TagItem(id = "tag-1", name = "systems", unreadCount = 1)

        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices =
                        MainScreenSlices.fromStatic(
                            navBackStack = tabBaseBackStack(AppTab.INBOX),
                            inboxState =
                                InboxUiState(
                                    isInitialLoading = false,
                                    visibleEntries = listOf(entry),
                                    allEntries = listOf(entry),
                                    tags = listOf(tag),
                                ),
                        ),
                    onAction = { dispatched.add(it) },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        val filterBounds =
            composeRule.onNodeWithTag("inbox_tag_filter_btn").getUnclippedBoundsInRoot()
        val moreBounds = composeRule.onNodeWithTag("inbox_more_btn").getUnclippedBoundsInRoot()
        assertTrue(
            "Expected MoreDots overflow to sit right of Filter button",
            moreBounds.left > filterBounds.left,
        )
        composeRule.onNodeWithTag("archive_all_btn").assertDoesNotExist()

        composeRule.onNodeWithTag("inbox_more_btn").performClick()
        composeRule.onNodeWithText("Dismiss All").assertExists()
        composeRule.onNodeWithTag("archive_all_btn").performClick()
        assertFalse(dispatched.any { it is MainAction.ArchiveVisibleEntries })

        composeRule.onNodeWithTag("confirm_archive_all_btn").performClick()
        assertTrue(
            dispatched.any {
                it is MainAction.ArchiveVisibleEntries &&
                    it.olderThanDays == null &&
                    it.expectedMaxCount == 1
            }
        )
    }

    @Test
    fun tagScopedInboxPlacesOverflowRightmostAndGuardsDismissAll() {
        val dispatched = mutableListOf<MainAction>()
        val entry = sampleEntry()
        val tag = TagItem(id = "tag-1", name = "systems", unreadCount = 1)

        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices =
                        MainScreenSlices.fromStatic(
                            navBackStack =
                                tabBaseBackStack(AppTab.INBOX) +
                                    RocheNavKey.ScopedInbox(feedId = null, tag = "systems"),
                            inboxState =
                                InboxUiState(
                                    isInitialLoading = false,
                                    visibleEntries = listOf(entry),
                                    allEntries = listOf(entry),
                                    tags = listOf(tag),
                                    selectedTag = "systems",
                                ),
                        ),
                    onAction = { dispatched.add(it) },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        val filterBounds =
            composeRule.onNodeWithTag("inbox_tag_filter_btn").getUnclippedBoundsInRoot()
        val moreBounds = composeRule.onNodeWithTag("inbox_more_btn").getUnclippedBoundsInRoot()
        assertTrue(
            "Expected MoreDots overflow to sit right of Filter button",
            moreBounds.left > filterBounds.left,
        )
        composeRule.onNodeWithTag("archive_all_btn").assertDoesNotExist()

        composeRule.onNodeWithTag("inbox_more_btn").performClick()
        composeRule.onNodeWithTag("archive_all_btn").performClick()
        composeRule.onNodeWithTag("confirm_archive_all_btn").performClick()
        assertTrue(
            dispatched.any {
                it is MainAction.ArchiveVisibleEntries &&
                    it.olderThanDays == null &&
                    it.expectedMaxCount == 1
            }
        )
    }

    @Test
    fun scopedFeedInboxPlacesFeedSettingsRightmostWithoutBareDismissButton() {
        val dispatched = mutableListOf<MainAction>()
        val feed =
            FeedItem(
                id = "feed-1",
                title = "Systems Blog",
                url = "https://systems.example.com/rss.xml",
                siteUrl = "https://systems.example.com",
                feedType = FeedType.RSS,
                unreadCount = 1,
            )
        val entry = sampleEntry(feedId = feed.id)
        val tag = TagItem(id = "tag-1", name = "systems", unreadCount = 1)

        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices =
                        MainScreenSlices.fromStatic(
                            navBackStack =
                                tabBaseBackStack(AppTab.FEEDS) +
                                    RocheNavKey.ScopedInbox(feedId = feed.id, tag = null),
                            inboxState =
                                InboxUiState(
                                    isInitialLoading = false,
                                    visibleEntries = listOf(entry),
                                    allEntries = listOf(entry),
                                    feeds = listOf(feed),
                                    tags = listOf(tag),
                                    selectedFeedId = feed.id,
                                ),
                        ),
                    onAction = { dispatched.add(it) },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        val filterBounds =
            composeRule.onNodeWithTag("inbox_tag_filter_btn").getUnclippedBoundsInRoot()
        val settingsBounds =
            composeRule.onNodeWithTag("inbox_scoped_feed_settings_btn").getUnclippedBoundsInRoot()
        assertTrue(
            "Expected Feed settings MoreDots to sit right of Filter button",
            settingsBounds.left > filterBounds.left,
        )
        composeRule.onNodeWithTag("archive_all_btn").assertDoesNotExist()
        composeRule.onNodeWithTag("inbox_more_btn").assertDoesNotExist()

        composeRule.onNodeWithTag("inbox_scoped_feed_settings_btn").performClick()
        assertTrue(dispatched.contains(MainAction.OpenFeedContextSheet(feed.id)))
    }

    @Test
    fun boardReaderPlacesMoreRightmostAndOpensStoryContextSheet() {
        val dispatched = mutableListOf<MainAction>()
        val board = sampleBoard()
        val story = sampleBoardStory(board.id)
        val readerState =
            BoardReaderUiState(
                boardId = board.id,
                externalId = story.externalId,
                initialItem = story,
                content =
                    BoardReaderContent(
                        boardId = board.id,
                        externalId = story.externalId,
                        item = story,
                        contentHtml = "<p>Readable story paragraph.</p>",
                        contentText = "Readable story paragraph.",
                        extractionFailed = false,
                        fetchError = null,
                    ),
                isLoading = false,
            )

        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices =
                        MainScreenSlices.fromStatic(
                            navBackStack =
                                tabBaseBackStack(AppTab.BOARDS) +
                                    RocheNavKey.BoardReader(board.id, story.externalId),
                            boardsState =
                                BoardsUiState(
                                    isInitialLoading = false,
                                    boards = listOf(board),
                                    boardItemsByBoardId = mapOf(board.id to listOf(story)),
                                    selectedBoardId = board.id,
                                    selectedReaderBoardId = board.id,
                                    selectedReaderExternalId = story.externalId,
                                    readerState = readerState,
                                ),
                        ),
                    onAction = { dispatched.add(it) },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        val starBounds =
            composeRule.onNodeWithTag("board_reader_star_btn").getUnclippedBoundsInRoot()
        val moreBounds =
            composeRule.onNodeWithTag("board_reader_more_btn").getUnclippedBoundsInRoot()
        assertTrue(
            "Expected BoardReader MoreDots to sit right of Star button",
            moreBounds.left > starBounds.left,
        )
        composeRule.onNodeWithTag("board_reader_dismiss_btn").assertDoesNotExist()

        composeRule.onNodeWithTag("board_reader_more_btn").performClick()
        assertTrue(
            dispatched.contains(
                MainAction.OpenBoardStoryContextSheet(
                    board.id,
                    story.externalId,
                    story,
                    fromBoardReader = true,
                )
            )
        )
    }

    @Test
    fun boardStoryContextSheetDismissClosesOpenReader() {
        val dispatched = mutableListOf<MainAction>()
        val board = sampleBoard()
        val story = sampleBoardStory(board.id)

        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices =
                        MainScreenSlices.fromStatic(
                            navBackStack =
                                tabBaseBackStack(AppTab.BOARDS) +
                                    RocheNavKey.BoardReader(board.id, story.externalId),
                            boardsState =
                                BoardsUiState(
                                    isInitialLoading = false,
                                    boards = listOf(board),
                                    boardItemsByBoardId = mapOf(board.id to listOf(story)),
                                    selectedBoardId = board.id,
                                    selectedReaderBoardId = board.id,
                                    selectedReaderExternalId = story.externalId,
                                ),
                            modalState =
                                ModalUiState(
                                    activeModal =
                                        ActiveModalSheet.BoardStoryContext(
                                            BoardStoryContextTarget(
                                                board.id,
                                                story.externalId,
                                                story,
                                            )
                                        ),
                                    boards = listOf(board),
                                    boardItemsByBoardId = mapOf(board.id to listOf(story)),
                                ),
                        ),
                    onAction = { dispatched.add(it) },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.onNodeWithTag("board_ctx_dismiss").performScrollTo().performClick()
        assertTrue(
            dispatched.contains(
                MainAction.DismissBoardItem(
                    boardId = board.id,
                    externalId = story.externalId,
                    title = story.title,
                    itemUrl = story.url,
                    closeReaderIfOpen = true,
                )
            )
        )
    }

    @Test
    fun offlineVaultGuardsRemovePlayedBehindOverflowMenuAndConfirmDialog() {
        val dispatched = mutableListOf<MainAction>()
        val playedEntry =
            sampleEntry(
                id = "offline-played-1",
                status = ItemStatus.ARCHIVED,
                isCachedOffline = true,
            )

        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices =
                        MainScreenSlices.fromStatic(
                            navBackStack = tabBaseBackStack(AppTab.OFFLINE),
                            offlineState =
                                OfflineUiState(
                                    isInitialLoading = false,
                                    offlineEntries = listOf(playedEntry),
                                    offlineBytesByEntryId = mapOf(playedEntry.id to 4096L),
                                    totalOfflineCacheBytes = 4096L,
                                ),
                        ),
                    onAction = { dispatched.add(it) },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.onNodeWithTag("offline_remove_played_btn").assertDoesNotExist()
        composeRule.onNodeWithTag("offline_more_btn").performClick()
        composeRule.onNodeWithText("Remove Played (1)").assertExists()
        composeRule.onNodeWithTag("offline_remove_played_btn").performClick()
        assertFalse(dispatched.contains(MainAction.EvictPlayedOfflineEntries))

        composeRule.onNodeWithTag("offline_confirm_remove_played_btn").performClick()
        assertTrue(dispatched.contains(MainAction.EvictPlayedOfflineEntries))
    }

    @Test
    fun offlineVaultHidesOverflowButtonWhenNoPlayedEntriesExist() {
        val unplayedEntry =
            sampleEntry(
                id = "offline-unplayed-1",
                status = ItemStatus.UNREAD,
                isCachedOffline = true,
            )

        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices =
                        MainScreenSlices.fromStatic(
                            navBackStack = tabBaseBackStack(AppTab.OFFLINE),
                            offlineState =
                                OfflineUiState(
                                    isInitialLoading = false,
                                    offlineEntries = listOf(unplayedEntry),
                                    offlineBytesByEntryId = mapOf(unplayedEntry.id to 2048L),
                                    totalOfflineCacheBytes = 2048L,
                                ),
                        ),
                    onAction = {},
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.onNodeWithTag("offline_more_btn").assertDoesNotExist()
        composeRule.onNodeWithTag("offline_remove_played_btn").assertDoesNotExist()
    }

    @Test
    fun boardsHeaderPlacesOptionsButtonRightmostNextToAddButton() {
        val dispatched = mutableListOf<MainAction>()
        val board = sampleBoard()

        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices =
                        MainScreenSlices.fromStatic(
                            navBackStack = tabBaseBackStack(AppTab.BOARDS),
                            boardsState =
                                BoardsUiState(
                                    isInitialLoading = false,
                                    boards = listOf(board),
                                    boardItemsByBoardId =
                                        mapOf(board.id to listOf(sampleBoardStory(board.id))),
                                    selectedBoardId = board.id,
                                ),
                        ),
                    onAction = { dispatched.add(it) },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        val filterBounds =
            composeRule.onNodeWithTag("board_inline_filter_toggle").getUnclippedBoundsInRoot()
        val viewModeBounds =
            composeRule.onNodeWithTag("boards_view_mode_btn").getUnclippedBoundsInRoot()
        val optionsBounds =
            composeRule.onNodeWithTag("board_settings_btn").getUnclippedBoundsInRoot()
        assertTrue(
            "Expected ViewMode button right of Filter button",
            viewModeBounds.left > filterBounds.left,
        )
        assertTrue(
            "Expected Board options MoreDots rightmost",
            optionsBounds.left > viewModeBounds.left,
        )

        composeRule.onNodeWithTag("board_switcher_btn").performClick()
        composeRule.onNodeWithTag("board_selector_add_chip").performClick()
        assertTrue(dispatched.contains(MainAction.OpenAddBoardSheet))

        composeRule.onNodeWithTag("board_settings_btn").performClick()
        assertTrue(dispatched.contains(MainAction.OpenEditBoardSheet(board.id)))
    }

    @Test
    fun navigationSettingsGuardsResetBehindOverflowMenuAndConfirmDialog() {
        val dispatched = mutableListOf<MainAction>()

        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices =
                        MainScreenSlices.fromStatic(
                            navBackStack =
                                tabBaseBackStack(AppTab.SETTINGS) +
                                    RocheNavKey.SettingsPage(SettingsNavKey.Navigation)
                        ),
                    onAction = { dispatched.add(it) },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.onNodeWithTag("reset_bottom_nav_btn").assertDoesNotExist()
        composeRule.onNodeWithTag("nav_settings_more_btn").performClick()
        composeRule.onNodeWithText("Reset to defaults").assertExists()
        composeRule.onNodeWithTag("reset_bottom_nav_btn").performClick()
        assertFalse(dispatched.contains(MainAction.ResetBottomNavTabs))

        composeRule.onNodeWithText("Cancel").performClick()
        assertFalse(dispatched.contains(MainAction.ResetBottomNavTabs))

        composeRule.onNodeWithTag("nav_settings_more_btn").performClick()
        composeRule.onNodeWithTag("reset_bottom_nav_btn").performClick()
        composeRule.onNodeWithTag("confirm_reset_bottom_nav_btn").performClick()
        assertTrue(dispatched.contains(MainAction.ResetBottomNavTabs))
    }

    private fun sampleEntry(
        id: String = "entry-1",
        feedId: String = "feed-1",
        status: ItemStatus = ItemStatus.UNREAD,
        isCachedOffline: Boolean = false,
    ): InboxEntry =
        InboxEntry(
            id = id,
            feedId = feedId,
            feedTitle = "Systems Blog",
            title = "Deterministic Concurrency Testing",
            url = "https://systems.example.com/$id",
            author = "Ada",
            summary = "Summary text",
            contentText = "Body text",
            contentHtml = "<p>Body text</p>",
            contentType = ContentType.ARTICLE,
            status = status,
            isFavorite = false,
            isCachedOffline = isCachedOffline,
            publishedAt = "2026-06-01T12:00:00Z",
            createdAt = "2026-06-01T12:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = null,
            tags = listOf("systems"),
        )

    private fun sampleBoard(): BoardSummary =
        BoardSummary(
            id = "board-hn",
            adapterType = BoardAdapterType.HACKER_NEWS,
            sourceKey = "top",
            sourceUrl = "https://news.ycombinator.com/",
            sourceConfigJson = """{"section":"top"}""",
            title = "Hacker News",
            orderMode = BoardOrderMode.RANKED,
            pollInterval = 30,
            isActive = true,
            snapshotFetchedAt = "2026-11-23T19:50:00Z",
        )

    private fun sampleBoardStory(boardId: String): BoardItemView =
        BoardItemView(
            boardId = boardId,
            externalId = "4201",
            rank = 1,
            title = "Lock-Free Ring Buffers in Practice",
            url = "https://systems.example.com/ring-buffers",
            discussionUrl = "https://news.ycombinator.com/item?id=4201",
            author = "pg",
            domain = "systems.example.com",
            publishedAt = "2026-11-23T18:00:00Z",
            score = 245,
            commentCount = 87,
            summary = null,
            selfTextHtml = null,
            fetchedAt = "2026-11-23T19:00:00Z",
        )
}
