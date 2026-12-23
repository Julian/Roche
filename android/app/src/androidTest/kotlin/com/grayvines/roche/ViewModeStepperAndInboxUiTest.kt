package com.grayvines.roche

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.CoverAspectBucket
import com.grayvines.roche.model.DisplayViewMode
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.INBOX_VIDEO_VIEW_MODE_SCOPE_KEY
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.InboxFormatFilter
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.model.MAX_GRID_COLUMNS
import com.grayvines.roche.model.MIN_GRID_COLUMNS
import com.grayvines.roche.model.ViewModeConfig
import com.grayvines.roche.model.ViewModeOverride
import com.grayvines.roche.model.applyViewModeChange
import com.grayvines.roche.model.resolveViewModeConfig
import com.grayvines.roche.ui.catalog.CatalogCollectionUiState
import com.grayvines.roche.ui.components.CoverArtworkFrame
import com.grayvines.roche.ui.components.LocalContentPaneWidthDp
import com.grayvines.roche.ui.components.RocheCoverLazyGrid
import com.grayvines.roche.ui.components.ViewModeMenuButton
import com.grayvines.roche.ui.shell.InboxUiState
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainScreen
import com.grayvines.roche.ui.shell.MainScreenSlices
import com.grayvines.roche.ui.shell.QueueUiState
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

class ViewModeStepperAndInboxUiTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun stepperEnforcesTouchTargetsBoundsAndSingularGrammarAtConstrainedWidth() {
        val defaultConfig = ViewModeConfig(DisplayViewMode.GRID, showLabels = true)
        composeRule.setContent {
            RocheTheme {
                var savedOverride by remember { mutableStateOf<ViewModeOverride?>(null) }
                val config = resolveViewModeConfig(defaultConfig, savedOverride)
                CompositionLocalProvider(LocalContentPaneWidthDp provides 360) {
                    Column(modifier = Modifier.width(360.dp).fillMaxSize()) {
                        ViewModeMenuButton(
                            config = config,
                            defaultConfig = defaultConfig,
                            aspectBucket = CoverAspectBucket.SQUARE,
                            onViewModeChange = { change ->
                                savedOverride = applyViewModeChange(savedOverride, change)
                            },
                            testTagPrefix = "constrained_view_mode",
                        )
                        RocheCoverLazyGrid(
                            config = config,
                            aspectBucket = CoverAspectBucket.SQUARE,
                            gridState = rememberLazyGridState(),
                            bottomPadding = 0.dp,
                            testTag = "constrained_grid",
                        ) {
                            items(items = listOf("a", "b", "c", "d"), key = { it }) { id ->
                                CoverArtworkFrame(
                                    aspectRatio = 1f,
                                    painter = null,
                                    modifier = Modifier.testTag("tile_$id"),
                                    fallbackContent = { Box(Modifier.fillMaxSize()) },
                                )
                            }
                        }
                    }
                }
            }
        }

        // At 360dp square labeled, default is 2 columns: tile_a and tile_b share row 1, tile_c is
        // row 2.
        val tileA = composeRule.onNodeWithTag("tile_a").getUnclippedBoundsInRoot()
        val tileB = composeRule.onNodeWithTag("tile_b").getUnclippedBoundsInRoot()
        val tileC = composeRule.onNodeWithTag("tile_c").getUnclippedBoundsInRoot()
        assertTrue(abs((tileA.top - tileB.top).value) <= 2f)
        assertTrue(tileC.top > tileA.bottom)

        composeRule.onNodeWithTag("constrained_view_mode_btn").performClick()

        // Stepper buttons must meet 48dp minimum touch targets (allowing float px->dp rounding).
        val minTouchTarget = 47.9.dp
        val decBounds =
            composeRule.onNodeWithTag("constrained_view_mode_cols_dec").getUnclippedBoundsInRoot()
        val incBounds =
            composeRule.onNodeWithTag("constrained_view_mode_cols_inc").getUnclippedBoundsInRoot()
        assertTrue(
            "Expected dec width >= 48dp, got ${decBounds.width}",
            decBounds.width >= minTouchTarget,
        )
        assertTrue(
            "Expected dec height >= 48dp, got ${decBounds.height}",
            decBounds.height >= minTouchTarget,
        )
        assertTrue(
            "Expected inc width >= 48dp, got ${incBounds.width}",
            incBounds.width >= minTouchTarget,
        )
        assertTrue(
            "Expected inc height >= 48dp, got ${incBounds.height}",
            incBounds.height >= minTouchTarget,
        )

        // Stepper readout must match actual rendered default (2).
        val valueNode = composeRule.onNodeWithTag("constrained_view_mode_cols_value")
        assertEquals(
            "2 columns per row",
            valueNode
                .fetchSemanticsNode()
                .config
                .getOrNull(SemanticsProperties.ContentDescription)
                ?.firstOrNull(),
        )

        // Step down to 1: singular grammar and dec disabled, inc enabled.
        composeRule.onNodeWithTag("constrained_view_mode_cols_dec").performClick()
        assertEquals(
            "1 column per row",
            valueNode
                .fetchSemanticsNode()
                .config
                .getOrNull(SemanticsProperties.ContentDescription)
                ?.firstOrNull(),
        )
        composeRule.onNodeWithTag("constrained_view_mode_cols_dec").assertIsNotEnabled()
        composeRule.onNodeWithTag("constrained_view_mode_cols_inc").assertIsEnabled()

        // Step up to MAX_GRID_COLUMNS (8): inc disabled, dec enabled.
        repeat(MAX_GRID_COLUMNS - MIN_GRID_COLUMNS) {
            composeRule.onNodeWithTag("constrained_view_mode_cols_inc").performClick()
        }
        assertEquals(
            "$MAX_GRID_COLUMNS columns per row",
            valueNode
                .fetchSemanticsNode()
                .config
                .getOrNull(SemanticsProperties.ContentDescription)
                ?.firstOrNull(),
        )
        composeRule.onNodeWithTag("constrained_view_mode_cols_inc").assertIsNotEnabled()
        composeRule.onNodeWithTag("constrained_view_mode_cols_dec").assertIsEnabled()
    }

    @Test
    fun inboxVideoFilterSupportsViewModeStepperAndLabelsToggle() {
        val entries =
            listOf(
                sampleVideoEntry("vid-1", "Understanding Rust Atomics"),
                sampleVideoEntry("vid-2", "Inside SQLite B-Trees"),
            )
        val inboxFlow =
            MutableStateFlow(
                InboxUiState(
                    isInitialLoading = false,
                    allEntries = entries,
                    visibleEntries = entries,
                    activeFormatFilter = InboxFormatFilter.VIDEOS,
                )
            )
        val slices =
            MainScreenSlices.fromStatic(
                    navBackStack = tabBaseBackStack(AppTab.INBOX),
                    inboxState = inboxFlow.value,
                )
                .copy(inboxState = inboxFlow)

        composeRule.setContent {
            RocheTheme {
                MainScreen(
                    slices = slices,
                    onAction = { action ->
                        if (action is MainAction.UpdateViewMode) {
                            inboxFlow.update { cur ->
                                val next =
                                    applyViewModeChange(
                                        cur.settings.viewModeOverrides[action.scopeKey],
                                        action.change,
                                    )
                                val updated =
                                    if (next == null || next.isEmpty) {
                                        cur.settings.viewModeOverrides - action.scopeKey
                                    } else {
                                        cur.settings.viewModeOverrides + (action.scopeKey to next)
                                    }
                                cur.copy(settings = cur.settings.copy(viewModeOverrides = updated))
                            }
                        }
                    },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.onNodeWithTag("inbox_cover_grid").assertExists()
        composeRule.onNodeWithTag("inbox_view_mode_btn").performClick()
        composeRule.onNodeWithTag("inbox_view_mode_toggle_labels").performClick()
        composeRule.onNodeWithTag("inbox_gallery_grid").assertExists()
        assertEquals(
            ViewModeOverride(showLabels = false),
            inboxFlow.value.settings.viewModeOverrides[INBOX_VIDEO_VIEW_MODE_SCOPE_KEY],
        )

        composeRule.onNodeWithTag("inbox_view_mode_cols_inc").performClick()
        assertTrue(
            inboxFlow.value.settings.viewModeOverrides[INBOX_VIDEO_VIEW_MODE_SCOPE_KEY]?.columns !=
                null
        )

        composeRule.onNodeWithTag("inbox_view_mode_cols_dec").performClick()
        composeRule.onNodeWithTag("inbox_view_mode_toggle_labels").performClick()
        assertNull(inboxFlow.value.settings.viewModeOverrides[INBOX_VIDEO_VIEW_MODE_SCOPE_KEY])
        composeRule.onNodeWithTag("inbox_cover_grid").assertExists()
    }

    @Test
    fun queueListToGridScrollsWantChromeIntoViewWhenAudioUpNextExceedsViewport() {
        val tallAudioQueue =
            (1..12).map { idx ->
                sampleVideoEntry("ep-$idx", "Episode $idx")
                    .copy(contentType = ContentType.AUDIO, entryKind = EntryKind.PODCAST_EPISODE)
            }
        val booksQueue =
            CatalogListSummary(
                collectionId = "col-want-books",
                slug = "want:books",
                title = "Want Books",
                isDynamic = false,
                role = CollectionRole.WANT,
                entryCount = 2,
                isPriorityScoped = true,
            )
        val wantItems =
            listOf(
                sampleBookEntry("bk-1", "Designing Data-Intensive Applications", 1),
                sampleBookEntry("bk-2", "Database Internals", 2),
            )
        val queueFlow =
            MutableStateFlow(
                QueueUiState(
                    isInitialLoading = false,
                    queueEntries = tallAudioQueue,
                    catalog = CatalogSnapshot(wantQueues = listOf(booksQueue)),
                    selectedWantCollectionId = booksQueue.collectionId,
                    activeWantQueue =
                        CatalogCollectionUiState(
                            collectionId = booksQueue.collectionId,
                            entries = wantItems,
                            totalCount = wantItems.size,
                            kindCounts = listOf(EntryKind.BOOK to 2),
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
                        if (action is MainAction.UpdateViewMode) {
                            queueFlow.update { cur ->
                                val next =
                                    applyViewModeChange(
                                        cur.settings.viewModeOverrides[action.scopeKey],
                                        action.change,
                                    )
                                val updated =
                                    if (next == null || next.isEmpty) {
                                        cur.settings.viewModeOverrides - action.scopeKey
                                    } else {
                                        cur.settings.viewModeOverrides + (action.scopeKey to next)
                                    }
                                cur.copy(settings = cur.settings.copy(viewModeOverrides = updated))
                            }
                        }
                    },
                    onShareEntry = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        // Scroll past the 12-item Audio Up Next section to reach Want Queue in LIST mode.
        composeRule
            .onNodeWithTag("queue_list")
            .performScrollToNode(hasTestTag("queue_view_mode_btn"))
        composeRule.onNodeWithTag("queue_view_mode_btn").performClick()
        composeRule.onNodeWithTag("queue_view_mode_option_grid").performClick()

        // Switching LIST -> GRID keeps the Want Queue chrome scrolled into view and menu open.
        composeRule.onNodeWithTag("want_queue_cover_grid").assertExists()
        composeRule.onNodeWithTag("queue_view_mode_cols_value").assertExists()
        composeRule.onNodeWithTag("queue_view_mode_option_grid").performClick()
    }

    private fun sampleBookEntry(id: String, title: String, rank: Int): RankedCatalogEntry =
        RankedCatalogEntry(
            entry =
                CatalogEntryItem(
                    id = id,
                    kind = EntryKind.BOOK,
                    title = title,
                    creators = listOf("Author"),
                    url = "https://example.com/$id",
                    publishedAt = null,
                    releaseYear = 2024,
                    summary = null,
                    thumbnailUrl = null,
                    identifiers = emptyList(),
                ),
            rank = rank,
            mean = 1.0,
            variance = 0.2,
            scoreOutOfTen = 8.5,
            tier = null,
        )

    private fun sampleVideoEntry(id: String, title: String): InboxEntry =
        InboxEntry(
            id = id,
            feedId = "feed-yt",
            feedTitle = "Systems TV",
            title = title,
            url = "https://youtube.com/watch?v=$id",
            author = "Systems TV",
            summary = null,
            contentText = null,
            contentHtml = null,
            contentType = ContentType.VIDEO,
            status = ItemStatus.UNREAD,
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-10-18T12:00:00Z",
            createdAt = "2026-10-18T12:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = "14:20",
            tags = emptyList(),
            thumbnailUrl = "https://i.ytimg.com/vi/$id/hqdefault.jpg",
            audioUrl = null,
            entryKind = EntryKind.VIDEO,
        )
}
