package com.grayvines.roche

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.data.WorkspaceSearchResult
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.CatalogSearchEntryMatch
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryIdentifierDto
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.ui.catalog.CatalogCollectionUiState
import com.grayvines.roche.ui.catalog.CatalogEntryContextMembership
import com.grayvines.roche.ui.catalog.CatalogEntryContextTarget
import com.grayvines.roche.ui.search.SearchUiState
import com.grayvines.roche.ui.shell.ActiveModalSheet
import com.grayvines.roche.ui.shell.ListsUiState
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainScreen
import com.grayvines.roche.ui.shell.MainScreenSlices
import com.grayvines.roche.ui.shell.ModalUiState
import com.grayvines.roche.ui.shell.RocheNavKey
import com.grayvines.roche.ui.shell.StarredUiState
import com.grayvines.roche.ui.shell.tabBaseBackStack
import com.grayvines.roche.ui.theme.RocheTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class CatalogEntryContextSheetTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun longPressOnManualListEntryOpensContextSheetInsteadOfRanking() {
        val actions = mutableListOf<MainAction>()
        val listA = sampleManualList("col-scifi", "Sci-Fi Canon", entryCount = 2)
        val listB = sampleManualList("col-summer", "Summer Reads", entryCount = 1)
        val entry1 = sampleBook("book-1", "Dune", "Frank Herbert", 1965)
        val entry2 = sampleBook("book-2", "Hyperion", "Dan Simmons", 1989)

        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices =
                        MainScreenSlices.fromStatic(
                            navBackStack = tabBaseBackStack(AppTab.LISTS),
                            listsState =
                                ListsUiState(
                                    isInitialLoading = false,
                                    selectedCatalogCollectionId = listA.collectionId,
                                    catalog = CatalogSnapshot(lists = listOf(listA, listB)),
                                    activeCollection =
                                        CatalogCollectionUiState(
                                            collectionId = listA.collectionId,
                                            entries =
                                                listOf(
                                                    RankedCatalogEntry(
                                                        entry1,
                                                        1,
                                                        1.0,
                                                        0.2,
                                                        9.0,
                                                        'S',
                                                    ),
                                                    RankedCatalogEntry(
                                                        entry2,
                                                        2,
                                                        0.0,
                                                        0.2,
                                                        5.0,
                                                        'B',
                                                    ),
                                                ),
                                            totalCount = 2,
                                            isLoaded = true,
                                        ),
                                ),
                        ),
                    onAction = { actions.add(it) },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.onNodeWithTag("ranked_entry_row_book-1").performTouchInput { longClick() }

        assertFalse(actions.any { it is MainAction.StartRankingSession })
        val openAction =
            actions.filterIsInstance<MainAction.OpenCatalogEntryContextSheet>().single()
        assertEquals("book-1", openAction.target.entry.id)
        assertEquals("col-scifi", openAction.target.sourceCollectionId)
        assertTrue(openAction.target.canModifySourceList)
        assertTrue(openAction.target.canRankInSourceList)
    }

    @Test
    fun longPressOnStarredAndSearchCatalogEntriesOpensContextSheetInsteadOfRanking() {
        val actions = mutableListOf<MainAction>()
        val entry1 = sampleBook("book-1", "Dune", "Frank Herbert", 1965)
        val entry2 = sampleBook("book-2", "Hyperion", "Dan Simmons", 1989)

        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices =
                        MainScreenSlices.fromStatic(
                            navBackStack = tabBaseBackStack(AppTab.STARRED),
                            starredState =
                                StarredUiState(
                                    isInitialLoading = false,
                                    catalog =
                                        CatalogSnapshot(
                                            starredEntryIds = setOf(entry1.id, entry2.id)
                                        ),
                                    starredCollection =
                                        CatalogCollectionUiState(
                                            collectionId = STARRED_COLLECTION_ID,
                                            entries =
                                                listOf(
                                                    RankedCatalogEntry(
                                                        entry1,
                                                        1,
                                                        1.0,
                                                        0.2,
                                                        9.0,
                                                        'S',
                                                    ),
                                                    RankedCatalogEntry(
                                                        entry2,
                                                        2,
                                                        0.0,
                                                        0.2,
                                                        5.0,
                                                        'B',
                                                    ),
                                                ),
                                            totalCount = 2,
                                            isLoaded = true,
                                        ),
                                ),
                        ),
                    onAction = { actions.add(it) },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.onNodeWithTag("starred_rank_btn").assertDoesNotExist()
        composeRule.onNodeWithTag("starred_catalog_row_book-1").performTouchInput { longClick() }

        assertFalse(actions.any { it is MainAction.StartRankingSession })
        val openAction =
            actions.filterIsInstance<MainAction.OpenCatalogEntryContextSheet>().single()
        assertEquals(STARRED_COLLECTION_ID, openAction.target.sourceCollectionId)
        assertFalse(openAction.target.canModifySourceList)
        assertFalse(openAction.target.canRankInSourceList)
    }

    @Test
    fun longPressOnSearchCatalogMatchOpensContextSheet() {
        val actions = mutableListOf<MainAction>()
        val entry = sampleBook("book-search-1", "Solaris", "Stanislaw Lem", 1961)

        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices =
                        MainScreenSlices.fromStatic(
                            navBackStack = listOf(RocheNavKey.Tab(AppTab.HOME), RocheNavKey.Search),
                            searchState =
                                SearchUiState(
                                    isSearchOpen = true,
                                    searchQuery = "Solaris",
                                    workspaceSearch =
                                        WorkspaceSearchResult(
                                            matchedCatalogEntries =
                                                listOf(CatalogSearchEntryMatch(entry, 'A')),
                                            catalogTotalCount = 1,
                                        ),
                                ),
                        ),
                    onAction = { actions.add(it) },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.onNodeWithTag("search_catalog_match_book-search-1").performTouchInput {
            longClick()
        }

        val openAction =
            actions.filterIsInstance<MainAction.OpenCatalogEntryContextSheet>().single()
        assertEquals("book-search-1", openAction.target.entry.id)
    }

    @Test
    fun listContextSheetExposesMoveAddRemoveValidationAndExplicitRankActions() {
        val actions = mutableListOf<MainAction>()
        val listA =
            sampleManualList("col-scifi", "Sci-Fi Canon", slug = "sci_fi_canon", entryCount = 2)
        val listB =
            sampleManualList("col-summer", "Summer Reads", slug = "summer_reads", entryCount = 4)
        val listC =
            sampleManualList("col-winter", "Winter Reads", slug = "winter_reads", entryCount = 1)
        val drawList =
            sampleManualList(
                "col-draw",
                "Daily Draw",
                slug = "daily_draw",
                entryCount = 9,
                hasGenerator = true,
            )
        val entry = sampleBook("book-1", "Dune", "Frank Herbert", 1965)
        val target =
            CatalogEntryContextTarget(
                entry = entry,
                sourceCollectionId = listA.collectionId,
                sourceCollectionTitle = listA.title,
                canModifySourceList = true,
                canRankInSourceList = true,
                rank = 1,
                tier = 'S',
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
                                    selectedCatalogCollectionId = listA.collectionId,
                                    catalog =
                                        CatalogSnapshot(
                                            lists = listOf(listA, listB, listC, drawList)
                                        ),
                                ),
                            modalState =
                                ModalUiState(
                                    activeTab = AppTab.LISTS,
                                    catalog =
                                        CatalogSnapshot(
                                            lists = listOf(listA, listB, listC, drawList)
                                        ),
                                    activeModal = ActiveModalSheet.CatalogEntryContext(target),
                                    catalogEntryContextMembership =
                                        CatalogEntryContextMembership(
                                            entryId = entry.id,
                                            collectionIds =
                                                setOf(listA.collectionId, listC.collectionId),
                                        ),
                                ),
                        ),
                    onAction = { actions.add(it) },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.onNodeWithTag("catalog_entry_context_sheet").assertExists()
        composeRule.onNodeWithTag("catalog_ctx_move_to_list_btn").performScrollTo().performClick()
        composeRule.onNodeWithTag("catalog_entry_list_picker_sheet").assertExists()
        composeRule.onNodeWithText("Move to List").assertExists()
        composeRule.onNodeWithTag("catalog_ctx_pick_list_col-scifi").assertDoesNotExist()
        composeRule.onNodeWithTag("catalog_ctx_pick_list_col-draw").assertDoesNotExist()
        composeRule.onNodeWithText("In list").assertExists()
        composeRule
            .onNodeWithTag("catalog_ctx_pick_list_col-summer")
            .performScrollTo()
            .performClick()
        assertTrue(
            MainAction.MoveCatalogEntryToList("col-scifi", "col-summer", "book-1") in actions
        )

        // Reserved/source title validation keeps submit disabled and surfaces inline error.
        composeRule
            .onNodeWithTag("catalog_ctx_new_list_input")
            .performScrollTo()
            .performTextInput("Up Next")
        composeRule
            .onNodeWithTag("catalog_ctx_new_list_error", useUnmergedTree = true)
            .assertExists()
        composeRule.onNodeWithTag("catalog_ctx_new_list_submit_btn").assertIsNotEnabled()
        composeRule.onNodeWithTag("catalog_ctx_new_list_input").performTextReplacement("Favorites")
        composeRule
            .onNodeWithTag("catalog_ctx_new_list_submit_btn")
            .performScrollTo()
            .performClick()
        assertTrue(
            MainAction.CreateCustomListWithEntry("Favorites", "book-1", "col-scifi") in actions
        )

        // Return to main menu and test Add picker (excludes already-member col-winter).
        composeRule.onNodeWithTag("catalog_ctx_picker_back_btn").performScrollTo().performClick()
        composeRule.onNodeWithTag("catalog_ctx_add_to_list_btn").performScrollTo().performClick()
        composeRule.onNodeWithText("Add to List").assertExists()
        composeRule.onNodeWithTag("catalog_ctx_pick_list_col-winter").assertDoesNotExist()
        composeRule
            .onNodeWithTag("catalog_ctx_pick_list_col-summer")
            .performScrollTo()
            .performClick()
        assertTrue(MainAction.AddCatalogEntryToList("col-summer", "book-1") in actions)

        composeRule.onNodeWithTag("catalog_ctx_picker_back_btn").performScrollTo().performClick()
        composeRule
            .onNodeWithTag("catalog_ctx_remove_from_list_btn")
            .performScrollTo()
            .performClick()
        assertTrue(MainAction.RemoveWantEntry("col-scifi", "book-1") in actions)

        composeRule.onNodeWithTag("catalog_ctx_rank_btn").performScrollTo().performClick()
        assertTrue(MainAction.StartRankingSession("col-scifi", "book-1") in actions)
    }

    @Test
    fun contextSheetAdaptsForReadableEntriesAndStarredWikipediaEntries() {
        val actions = mutableListOf<MainAction>()
        val article =
            CatalogEntryItem(
                id = "art-1",
                kind = EntryKind.ARTICLE,
                title = "Readable Essay",
                creators = listOf("Author"),
                url = null,
                publishedAt = null,
                releaseYear = 2026,
                summary = null,
                thumbnailUrl = null,
                identifiers = listOf(EntryIdentifierDto("wikipedia", "Readable_Essay")),
            )
        val readerItem =
            InboxEntry(
                id = "art-1",
                feedId = null,
                feedTitle = "Saved",
                title = "Readable Essay",
                url = "https://example.com/essay",
                author = "Author",
                summary = null,
                contentText = null,
                contentHtml = null,
                contentType = ContentType.ARTICLE,
                status = ItemStatus.UNREAD,
                isFavorite = true,
                isCachedOffline = false,
                publishedAt = null,
                createdAt = "2026-06-01T00:00:00Z",
                readProgress = 0.0,
                thumbnailMediaId = null,
                duration = null,
                tags = emptyList(),
            )
        val target =
            CatalogEntryContextTarget(
                entry = article,
                sourceCollectionId = STARRED_COLLECTION_ID,
                sourceCollectionTitle = "Starred",
                canModifySourceList = false,
                canRankInSourceList = true,
            )

        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices =
                        MainScreenSlices.fromStatic(
                            navBackStack = tabBaseBackStack(AppTab.STARRED),
                            modalState =
                                ModalUiState(
                                    activeTab = AppTab.STARRED,
                                    entryById = mapOf(readerItem.id to readerItem),
                                    activeModal = ActiveModalSheet.CatalogEntryContext(target),
                                ),
                        ),
                    onAction = { actions.add(it) },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.onNodeWithTag("catalog_ctx_open_reader_btn").assertExists()
        composeRule.onNodeWithTag("catalog_ctx_view_details_btn").assertExists()
        composeRule.onNodeWithTag("catalog_ctx_rank_btn").assertDoesNotExist()
        composeRule.onNodeWithTag("catalog_ctx_reader_options_btn").performScrollTo().assertExists()
        composeRule.onNodeWithTag("catalog_ctx_move_to_list_btn").assertDoesNotExist()
        composeRule.onNodeWithTag("catalog_ctx_share_btn").performScrollTo().assertExists()
        composeRule.onNodeWithTag("catalog_ctx_open_wiki_btn").performScrollTo().assertExists()
        composeRule.onNodeWithText("Remove from Starred").performScrollTo().performClick()
        assertTrue(MainAction.ToggleCatalogStar("art-1") in actions)
    }

    private fun sampleManualList(
        id: String,
        title: String,
        slug: String = id,
        entryCount: Int,
        hasGenerator: Boolean = false,
    ): CatalogListSummary =
        CatalogListSummary(
            collectionId = id,
            slug = slug,
            title = title,
            isDynamic = false,
            role = CollectionRole.LIST,
            entryCount = entryCount,
            isPriorityScoped = false,
            hasGenerator = hasGenerator,
        )

    private fun sampleBook(
        id: String,
        title: String,
        author: String,
        year: Int,
    ): CatalogEntryItem =
        CatalogEntryItem(
            id = id,
            kind = EntryKind.BOOK,
            title = title,
            creators = listOf(author),
            url = "https://example.com/$id",
            publishedAt = null,
            releaseYear = year,
            summary = null,
            thumbnailUrl = null,
            identifiers = emptyList(),
        )
}
