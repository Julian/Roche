package com.grayvines.roche

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.data.catalog.CatalogEntryDetailResult
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.ui.catalog.CatalogCollectionUiState
import com.grayvines.roche.ui.catalog.CatalogDetailScreen
import com.grayvines.roche.ui.catalog.CatalogDetailUiState
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainScreen
import com.grayvines.roche.ui.shell.MainScreenSlices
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

class ViewModesAndDetailParityUiTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun catalogDetailScreenRendersPortraitBookCoverAutoEnrichesAndShowsEnrichingBanner() {
        val dispatched = mutableListOf<MainAction>()
        val book =
            CatalogEntryItem(
                id = "book-detail-1",
                kind = EntryKind.BOOK,
                title = "The Left Hand of Darkness",
                creators = listOf("Ursula K. Le Guin"),
                url = null,
                publishedAt = null,
                releaseYear = 1969,
                summary = null,
                thumbnailUrl = null,
                identifiers = emptyList(),
            )
        val detailFlow =
            MutableStateFlow(
                CatalogDetailUiState(
                    entryStack = listOf(book.id),
                    catalogDetail = CatalogEntryDetailResult(entry = book),
                    hasBearerToken = true,
                )
            )

        composeRule.setContent {
            RocheTheme {
                val detailState by detailFlow.collectAsState()
                CatalogDetailScreen(
                    entryId = book.id,
                    state = detailState,
                    onAction = { action ->
                        dispatched.add(action)
                        if (action is MainAction.RefreshCatalogEntryMetadata) {
                            detailFlow.update { cur ->
                                cur.copy(
                                    enrichingCatalogEntryIds =
                                        cur.enrichingCatalogEntryIds + action.entryId
                                )
                            }
                        }
                    },
                    onShareLink = { _, _ -> },
                    onOpenCollectionDraw = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.waitForIdle()
        assertEquals(
            listOf(MainAction.RefreshCatalogEntryMetadata(book.id, forceRefresh = false)),
            dispatched.filterIsInstance<MainAction.RefreshCatalogEntryMetadata>(),
        )

        assertPortraitCoverBounds(minWidth = 80.dp, maxWidth = 96.dp)
        composeRule.onNodeWithTag("catalog_detail_enriching_banner").assertExists()
        composeRule.onNodeWithText("Fetching book cover & metadata…").assertExists()

        detailFlow.update { cur ->
            cur.copy(
                catalogDetail =
                    CatalogEntryDetailResult(
                        entry = book.copy(thumbnailUrl = "https://covers.example.com/dune.jpg")
                    ),
                enrichingCatalogEntryIds = emptySet(),
            )
        }
        composeRule.waitForIdle()
        assertPortraitCoverBounds(minWidth = 120.dp, maxWidth = 200.dp)
    }

    private fun assertPortraitCoverBounds(
        minWidth: androidx.compose.ui.unit.Dp,
        maxWidth: androidx.compose.ui.unit.Dp,
    ) {
        val bounds =
            composeRule.onNodeWithTag("catalog_detail_portrait_cover").getUnclippedBoundsInRoot()
        assertTrue(
            "Expected portrait width in $minWidth..$maxWidth, got ${bounds.width}",
            bounds.width in minWidth..maxWidth,
        )
        val aspectRatio = bounds.height.value / bounds.width.value
        assertTrue(
            "Expected 2:3 portrait cover ratio (~1.5), got $aspectRatio (${bounds.width} x ${bounds.height})",
            abs(aspectRatio - 1.5f) <= 0.1f,
        )
    }

    @Test
    fun starredPodcastsChipDefaultsToGalleryPureSquareArtwork() {
        val article =
            InboxEntry(
                id = "star-art-1",
                feedId = "feed-1",
                feedTitle = "Systems Weekly",
                title = "Notes on Systems",
                url = "https://example.com/art-1",
                author = "Ada",
                summary = "Summary",
                contentText = "Body",
                contentHtml = "<p>Body</p>",
                contentType = ContentType.ARTICLE,
                status = ItemStatus.UNREAD,
                isFavorite = true,
                isCachedOffline = false,
                publishedAt = "2026-10-18T12:00:00Z",
                createdAt = "2026-10-18T12:00:00Z",
                readProgress = 0.0,
                thumbnailMediaId = null,
                duration = null,
                tags = emptyList(),
                thumbnailUrl = "https://cdn.example.com/art.jpg",
                audioUrl = null,
                entryKind = EntryKind.ARTICLE,
            )
        val podcastShow =
            RankedCatalogEntry(
                entry =
                    CatalogEntryItem(
                        id = "star-pod-1",
                        kind = EntryKind.PODCAST,
                        title = "Hardcore History",
                        creators = listOf("Dan Carlin"),
                        url = "https://example.com/pod-1",
                        publishedAt = null,
                        releaseYear = 2006,
                        summary = null,
                        thumbnailUrl = "https://cdn.example.com/hh.jpg",
                        identifiers = emptyList(),
                    ),
                rank = 1,
                mean = 1.0,
                variance = 0.2,
                scoreOutOfTen = 9.0,
                tier = 'S',
            )
        val starredFlow =
            MutableStateFlow(
                StarredUiState(
                    isInitialLoading = false,
                    starredEntries = listOf(article),
                    catalog =
                        CatalogSnapshot(starredEntryIds = setOf(article.id, podcastShow.entry.id)),
                    starredCollection =
                        CatalogCollectionUiState(
                            collectionId = STARRED_COLLECTION_ID,
                            entries = listOf(podcastShow),
                            totalCount = 2,
                            kindCounts = listOf(EntryKind.PODCAST to 1, EntryKind.ARTICLE to 1),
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
                        if (action is MainAction.SetStarredKindFilter) {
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
                        }
                    },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.onNodeWithTag("starred_list").assertExists()
        composeRule.onNodeWithTag("starred_filter_btn").performClick()
        composeRule.onNodeWithTag("starred_filter_podcasts").performClick()
        composeRule.onNodeWithTag("starred_filter_btn").performClick()
        composeRule.onNodeWithTag("starred_gallery_grid").assertExists()
        composeRule.onNodeWithTag("starred_cover_grid").assertDoesNotExist()
        composeRule.onNodeWithTag("starred_list").assertDoesNotExist()

        val tile = composeRule.onNodeWithTag("starred_catalog_tile_star-pod-1")
        val bounds = tile.getUnclippedBoundsInRoot()
        assertTrue("Expected non-empty gallery tile width", bounds.width > 40.dp)
        assertTrue(
            "Expected pure 1:1 gallery tile with zero caption below, got ${bounds.width} x ${bounds.height}",
            abs((bounds.height - bounds.width).value) <= 2f,
        )
        val node = tile.fetchSemanticsNode()
        val descriptions = node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        assertTrue(
            "Expected contentDescription containing Hardcore History, got $descriptions",
            descriptions.any { "Hardcore History" in it },
        )
        assertNull(node.config.getOrNull(SemanticsProperties.Text))
        assertTrue(node.children.isEmpty())
    }
}
