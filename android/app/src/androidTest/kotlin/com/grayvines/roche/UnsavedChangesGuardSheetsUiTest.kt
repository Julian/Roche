package com.grayvines.roche

import android.view.KeyEvent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.test.platform.app.InstrumentationRegistry
import com.grayvines.roche.data.boards.BoardSummary
import com.grayvines.roche.data.catalog.CatalogEntryDetailResult
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.BoardOrderMode
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.playback.cast.ChromecastUiState
import com.grayvines.roche.playback.smarttube.SmartTubeUiState
import com.grayvines.roche.ui.boards.EditBoardBottomSheet
import com.grayvines.roche.ui.catalog.CatalogDetailBottomSheet
import com.grayvines.roche.ui.catalog.CatalogEntryContextBottomSheet
import com.grayvines.roche.ui.catalog.CatalogEntryContextMembership
import com.grayvines.roche.ui.catalog.CatalogEntryContextTarget
import com.grayvines.roche.ui.catalog.EditEntryBottomSheet
import com.grayvines.roche.ui.inbox.EntryContextBottomSheet
import com.grayvines.roche.ui.inbox.FeedContextBottomSheet
import com.grayvines.roche.ui.settings.SettingsCastPage
import com.grayvines.roche.ui.settings.SettingsServerPage
import com.grayvines.roche.ui.settings.SettingsUiState
import com.grayvines.roche.ui.shell.ActiveModalSheet
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.ModalUiState
import com.grayvines.roche.ui.theme.RocheTheme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class UnsavedChangesGuardSheetsUiTest {
    @get:Rule val composeRule = createComposeRule()

    private fun pressSystemBack(expectGuardDialog: Boolean = true) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val maxAttempts = if (expectGuardDialog) 3 else 1
        repeat(maxAttempts) {
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            composeRule.waitForIdle()
            if (!expectGuardDialog) return
            val shown = runCatching {
                composeRule.waitUntil(timeoutMillis = 600L) {
                    composeRule
                        .onAllNodesWithTag("discard_changes_dialog")
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                }
                true
            }
                .getOrDefault(false)
            if (shown) return
        }
    }

    @Test
    fun nestedEditEntrySheetOverCatalogDetailGuardsOnlyTopSheet() {
        val actions = mutableListOf<MainAction>()
        val entry = sampleBook("entry-nested", "The Left Hand of Darkness")
        var showEdit by mutableStateOf(true)
        var showDetail by mutableStateOf(true)
        val handleAction: (MainAction) -> Unit = { action ->
            actions.add(action)
            if (action == MainAction.CloseCatalogDetailSheet) showDetail = false
            if (action == MainAction.CloseEditEntrySheet) showEdit = false
        }

        composeRule.setContent {
            RocheTheme {
                val modalState =
                    ModalUiState(
                        catalogDetail = CatalogEntryDetailResult(entry = entry),
                        activeModal =
                            ActiveModalSheet.CatalogDetail(
                                entryStack = listOf(entry.id),
                                editingEntryId = entry.id,
                            ),
                        editingCatalogEntry = entry,
                    )
                if (showDetail) {
                    CatalogDetailBottomSheet(
                        entryId = entry.id,
                        state = modalState,
                        onAction = handleAction,
                        onOpenCollectionDraw = {},
                        onOpenExternalUrl = {},
                    )
                }
                if (showEdit) {
                    EditEntryBottomSheet(
                        entryId = entry.id,
                        state = modalState,
                        onAction = handleAction,
                    )
                }
            }
        }

        composeRule
            .onNodeWithTag("edit_entry_title_input")
            .performTextReplacement("Left Hand Draft")
        pressSystemBack()
        composeRule.onNodeWithTag("discard_changes_dialog").assertIsDisplayed()
        assertTrue(showEdit && showDetail)

        composeRule.onNodeWithTag("discard_changes_confirm_btn").performClick()
        composeRule.waitForIdle()
        assertFalse(showEdit)
        assertTrue(showDetail)
        assertTrue(MainAction.CloseEditEntrySheet in actions)
        assertFalse(MainAction.CloseCatalogDetailSheet in actions)
    }

    @Test
    fun catalogEntryContextPickerBackAndScrimGuardUnsavedNewListName() {
        val actions = mutableListOf<MainAction>()
        val listA =
            CatalogListSummary(
                collectionId = "col-scifi",
                slug = "sci_fi",
                title = "Sci-Fi",
                isDynamic = false,
                role = CollectionRole.LIST,
                entryCount = 2,
                isPriorityScoped = false,
                hasGenerator = false,
            )
        val entry = sampleBook("book-ctx", "Solaris")
        val target =
            CatalogEntryContextTarget(
                entry = entry,
                sourceCollectionId = listA.collectionId,
                sourceCollectionTitle = listA.title,
                canModifySourceList = true,
                canRankInSourceList = true,
            )

        composeRule.setContent {
            RocheTheme {
                CatalogEntryContextBottomSheet(
                    target = target,
                    state =
                        ModalUiState(
                            catalog = CatalogSnapshot(lists = listOf(listA)),
                            catalogEntryContextMembership =
                                CatalogEntryContextMembership(
                                    entryId = entry.id,
                                    collectionIds = setOf(listA.collectionId),
                                ),
                        ),
                    onAction = { actions.add(it) },
                    onShareLink = { _, _ -> },
                    onOpenExternalUrl = {},
                )
            }
        }

        // Open Move to List picker and enter an unsaved new list title
        composeRule.onNodeWithTag("catalog_ctx_move_to_list_btn").performScrollTo().performClick()
        composeRule
            .onNodeWithTag("catalog_ctx_new_list_input")
            .performScrollTo()
            .performTextInput("Draft Shelf")

        // Back button prompts and Keep Editing preserves draft
        composeRule.onNodeWithTag("catalog_ctx_picker_back_btn").performScrollTo().performClick()
        composeRule.onNodeWithTag("discard_changes_dialog").assertIsDisplayed()
        assertFalse(MainAction.CloseCatalogEntryContextSheet in actions)
        composeRule.onNodeWithTag("discard_changes_keep_btn").performClick()
        composeRule
            .onNodeWithTag("catalog_ctx_new_list_input")
            .performScrollTo()
            .assertTextContains("Draft Shelf")

        // System Back prompts, and confirming Discard returns to main menu without closing sheet
        pressSystemBack()
        composeRule.onNodeWithTag("discard_changes_dialog").assertIsDisplayed()
        composeRule.onNodeWithTag("discard_changes_confirm_btn").performClick()
        composeRule.onNodeWithTag("catalog_entry_context_sheet").assertExists()
        assertFalse(MainAction.CloseCatalogEntryContextSheet in actions)

        // Re-open picker, dirty again, tap scrim -> Discard closes the whole sheet
        composeRule.onNodeWithTag("catalog_ctx_move_to_list_btn").performScrollTo().performClick()
        composeRule
            .onNodeWithTag("catalog_ctx_new_list_input")
            .performScrollTo()
            .performTextInput("Draft Shelf 2")
        composeRule.onAllNodes(isDialog()).onLast().performTouchInput {
            click(Offset(centerX, 24f))
        }
        composeRule.onNodeWithTag("discard_changes_dialog").assertIsDisplayed()
        composeRule.onNodeWithTag("discard_changes_confirm_btn").performClick()
        assertTrue(MainAction.CloseCatalogEntryContextSheet in actions)
    }

    @Test
    fun editBoardSheetGuardsClosingPauseActionWhenDirty() {
        val actions = mutableListOf<MainAction>()
        val board =
            BoardSummary(
                id = "board-1",
                adapterType = BoardAdapterType.HACKER_NEWS,
                sourceKey = "top",
                sourceUrl = "https://news.ycombinator.com/",
                sourceConfigJson = "{}",
                title = "Hacker News",
                isActive = true,
                pollInterval = 30,
                orderMode = BoardOrderMode.RANKED,
                lastPolledAt = null,
                lastError = null,
                consecutiveFailures = 0,
                snapshotFetchedAt = null,
                visibleItemCount = 30,
                bufferedItemCount = 5,
                dismissedItemCount = 0,
            )

        composeRule.setContent {
            RocheTheme {
                EditBoardBottomSheet(
                    board = board,
                    isRefreshing = false,
                    onAction = { actions.add(it) },
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule
            .onNodeWithTag("edit_board_title_input")
            .performScrollTo()
            .performTextReplacement("HN Custom Draft")
        composeRule.onNodeWithTag("edit_board_toggle_pause_btn").performScrollTo().performClick()

        composeRule.onNodeWithTag("discard_changes_dialog").assertIsDisplayed()
        assertFalse(actions.any { it is MainAction.UpdateBoard })

        composeRule.onNodeWithTag("discard_changes_keep_btn").performClick()
        composeRule
            .onNodeWithTag("edit_board_title_input")
            .performScrollTo()
            .assertTextContains("HN Custom Draft")

        composeRule.onNodeWithTag("edit_board_toggle_pause_btn").performScrollTo().performClick()
        composeRule.onNodeWithTag("discard_changes_confirm_btn").performClick()
        assertTrue(MainAction.UpdateBoard(boardId = board.id, isActive = false) in actions)
    }

    @Test
    fun feedContextPodcastFiltersDiscardDoesNotAutoSave() {
        val actions = mutableListOf<MainAction>()
        var showSheet by mutableStateOf(true)
        val podcastFeed =
            FeedItem(
                id = "pod-1",
                title = "Design Radio",
                url = "https://example.com/podcast.xml",
                siteUrl = "https://example.com",
                feedType = FeedType.PODCAST,
                unreadCount = 3,
            )

        composeRule.setContent {
            RocheTheme {
                if (showSheet) {
                    FeedContextBottomSheet(
                        feed = podcastFeed,
                        onAction = { action ->
                            actions.add(action)
                            if (action == MainAction.CloseFeedContextSheet) {
                                showSheet = false
                            }
                        },
                        onOpenExternalUrl = {},
                    )
                }
            }
        }

        // Expand Episode Filters and type an unsaved include filter
        composeRule.onNodeWithTag("podcast_filters_toggle").performScrollTo().performClick()
        composeRule
            .onNodeWithTag("podcast_include_filter_input")
            .performScrollTo()
            .performTextInput("interview")
        composeRule
            .onNodeWithTag("podcast_filters_unsaved_badge", useUnmergedTree = true)
            .assertExists()

        // Pressing system Back prompts instead of silently auto-saving filters on dispose
        pressSystemBack()
        composeRule.onNodeWithTag("discard_changes_dialog").assertIsDisplayed()
        composeRule.onNodeWithTag("discard_changes_confirm_btn").performClick()
        composeRule.waitForIdle()

        assertFalse(showSheet)
        assertTrue(MainAction.CloseFeedContextSheet in actions)
        assertFalse(actions.any { it is MainAction.UpdatePodcastFeedSettings })
    }

    @Test
    fun settingsServerAndCastPagesGuardHeaderBackAndSystemBack() {
        var serverBackCount = 0
        var castBackCount = 0
        var showCastPage by mutableStateOf(false)
        var keyboard: SoftwareKeyboardController? = null
        var focusManager: FocusManager? = null

        composeRule.setContent {
            RocheTheme {
                keyboard = LocalSoftwareKeyboardController.current
                focusManager = LocalFocusManager.current
                if (!showCastPage) {
                    SettingsServerPage(
                        state =
                            SettingsUiState(
                                settings = Settings(serverUrl = ""),
                                hasBearerToken = false,
                            ),
                        onAction = {},
                        onBack = { serverBackCount += 1 },
                    )
                } else {
                    SettingsCastPage(
                        castState = ChromecastUiState(),
                        smartTubeState = SmartTubeUiState(),
                        onAction = {},
                        onBack = { castBackCount += 1 },
                    )
                }
            }
        }

        // Server page: type pairing code -> header Back and system Back both prompt
        composeRule
            .onNodeWithTag("pairing_code_input")
            .performScrollTo()
            .performTextInput("PAIR-9999")
        composeRule.onNodeWithTag("settings_subpage_back_btn").performClick()
        composeRule.onNodeWithTag("discard_changes_dialog").assertIsDisplayed()
        assertTrue(serverBackCount == 0)
        composeRule.onNodeWithTag("discard_changes_keep_btn").performClick()

        composeRule.runOnUiThread {
            keyboard?.hide()
            focusManager?.clearFocus()
        }
        composeRule.waitForIdle()
        pressSystemBack()
        composeRule.onNodeWithTag("discard_changes_dialog").assertIsDisplayed()
        composeRule.onNodeWithTag("discard_changes_confirm_btn").performClick()
        assertTrue(serverBackCount == 1)

        // Cast page: type TV pairing code -> header Back prompts and Discard invokes onBack
        showCastPage = true
        composeRule.waitForIdle()
        composeRule
            .onNodeWithTag("smarttube_pair_code_input")
            .performScrollTo()
            .performTextInput("123456")
        composeRule.onNodeWithTag("settings_subpage_back_btn").performClick()
        composeRule.onNodeWithTag("discard_changes_dialog").assertIsDisplayed()
        assertTrue(castBackCount == 0)
        composeRule.onNodeWithTag("discard_changes_confirm_btn").performClick()
        assertTrue(castBackCount == 1)
    }

    @Test
    fun entryAndFeedContextPairedActionsGuardAtomicallyWithoutDoublePrompt() {
        val entryActions = mutableListOf<MainAction>()
        val article =
            InboxEntry(
                id = "art-guard",
                feedId = "feed-guard",
                feedTitle = "Essay Feed",
                title = "Deep Systems Note",
                url = "https://example.com/systems",
                author = "Author",
                summary = null,
                contentText = null,
                contentHtml = null,
                contentType = ContentType.ARTICLE,
                status = ItemStatus.UNREAD,
                isFavorite = false,
                isCachedOffline = false,
                publishedAt = null,
                createdAt = "2026-06-01T00:00:00Z",
                readProgress = 0.0,
                thumbnailMediaId = null,
                duration = null,
                tags = emptyList(),
            )
        val feedActions = mutableListOf<MainAction>()
        val feed =
            FeedItem(
                id = "feed-guard",
                title = "Essay Feed",
                url = "https://example.com/feed.xml",
                siteUrl = "https://example.com",
                feedType = FeedType.RSS,
                unreadCount = 2,
            )
        var showFeedSheet by mutableStateOf(false)

        composeRule.setContent {
            RocheTheme {
                if (!showFeedSheet) {
                    EntryContextBottomSheet(
                        entry = article,
                        availableTags = emptyList(),
                        onAction = { entryActions.add(it) },
                        onShareEntry = {},
                        onOpenExternalUrl = {},
                    )
                } else {
                    FeedContextBottomSheet(
                        feed = feed,
                        onAction = { feedActions.add(it) },
                        onOpenExternalUrl = {},
                    )
                }
            }
        }

        // Dirty custom #tag -> tap paired "Fetch Full Article" -> Keep Editing dispatches neither
        composeRule.onNodeWithTag("entry_tag_input").performScrollTo().performTextInput("systems")
        composeRule.onNodeWithTag("context_fetch_full_article_btn").performScrollTo().performClick()
        composeRule.onNodeWithTag("discard_changes_dialog").assertIsDisplayed()
        assertFalse(MainAction.CloseContextSheet in entryActions)
        assertFalse(MainAction.FetchFullArticle(article.id) in entryActions)

        composeRule.onNodeWithTag("discard_changes_keep_btn").performClick()
        composeRule.onNodeWithTag("discard_changes_dialog").assertDoesNotExist()
        assertTrue(entryActions.isEmpty())

        // Confirming Discard dispatches both CloseContextSheet and FetchFullArticle once
        composeRule.onNodeWithTag("context_fetch_full_article_btn").performScrollTo().performClick()
        composeRule.onNodeWithTag("discard_changes_confirm_btn").performClick()
        composeRule.onNodeWithTag("discard_changes_dialog").assertDoesNotExist()
        assertTrue(MainAction.CloseContextSheet in entryActions)
        assertTrue(MainAction.FetchFullArticle(article.id) in entryActions)

        // FeedContextBottomSheet: dirty rename -> "Refresh Feed Now" -> Discard dispatches both
        // without re-opening a second confirmation dialog
        showFeedSheet = true
        composeRule.waitForIdle()
        composeRule
            .onNodeWithTag("feed_rename_input")
            .performScrollTo()
            .performTextReplacement("Renamed Essay Feed")
        composeRule.onNodeWithTag("feed_refresh_now_btn").performScrollTo().performClick()
        composeRule.onNodeWithTag("discard_changes_dialog").assertIsDisplayed()
        assertTrue(feedActions.isEmpty())
        composeRule.onNodeWithTag("discard_changes_confirm_btn").performClick()
        composeRule.onNodeWithTag("discard_changes_dialog").assertDoesNotExist()
        assertTrue(MainAction.CloseFeedContextSheet in feedActions)
        assertTrue(MainAction.RefreshFeed(feed.id) in feedActions)
    }

    private fun sampleBook(id: String, title: String): CatalogEntryItem =
        CatalogEntryItem(
            id = id,
            kind = EntryKind.BOOK,
            title = title,
            creators = listOf("Ursula K. Le Guin"),
            url = "https://example.com/$id",
            publishedAt = "1969-03-01T00:00:00Z",
            releaseYear = 1969,
            summary = "Science fiction classic",
            thumbnailUrl = null,
            identifiers = emptyList(),
        )
}
