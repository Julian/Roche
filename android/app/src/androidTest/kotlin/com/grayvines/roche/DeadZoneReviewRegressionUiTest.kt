package com.grayvines.roche

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.accessibility.enableAccessibilityChecks
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.tryPerformAccessibilityChecks
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.catalog.CollectionGeneratorState
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.model.LinkCandidate
import com.grayvines.roche.model.PodcastFeedSettings
import com.grayvines.roche.playback.cast.ChromecastUiState
import com.grayvines.roche.playback.smarttube.PairedSmartTubeDevice
import com.grayvines.roche.playback.smarttube.SmartTubeUiState
import com.grayvines.roche.ui.boards.BoardLoadMoreErrorFooter
import com.grayvines.roche.ui.catalog.ActiveCollectionDrawListCard
import com.grayvines.roche.ui.catalog.HomeCollectionDrawWidget
import com.grayvines.roche.ui.inbox.PodcastFiltersCardShell
import com.grayvines.roche.ui.player.CastDevicesPanel
import com.grayvines.roche.ui.reader.LinkEntryBottomSheet
import com.grayvines.roche.ui.reader.PdfTruncationNoticeCard
import com.grayvines.roche.ui.reader.ReaderAudioPlayerCard
import com.grayvines.roche.ui.reader.ReaderStaticVideoStrip
import com.grayvines.roche.ui.reader.ReaderUncachedPdfCard
import com.grayvines.roche.ui.settings.HomeDrawsStatusLines
import com.grayvines.roche.ui.settings.SettingsUiState
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.RocheTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DeadZoneReviewRegressionUiTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Before
    fun setupAccessibilityChecks() {
        composeRule.enableAccessibilityChecks()
    }

    @Test
    fun activeDrawNonMusicFallsBackToDetailAndResolvingGuardsDoubleTaps() {
        val actions = mutableListOf<MainAction>()
        var openCount = 0
        val bookDraw =
            CollectionDrawSnapshot(
                collectionId = "col-books",
                collectionSlug = "great_books",
                collectionTitle = "Great Books",
                entryId = "book-1",
                kind = EntryKind.BOOK,
                title = "The Left Hand of Darkness",
                creator = "Ursula K. Le Guin",
                releaseDate = "1969",
                tags = listOf("sci-fi"),
                drawNumber = 3,
                totalCount = 100,
                remainingCount = 97,
            )
        var resolving by mutableStateOf(false)
        val musicDraw =
            bookDraw.copy(
                collectionId = "col-albums",
                entryId = "album-1",
                kind = EntryKind.ALBUM,
                title = "Kind of Blue",
                creator = "Miles Davis",
                releaseDate = "1959",
            )

        composeRule.setContent {
            RocheTheme {
                Column {
                    ActiveCollectionDrawListCard(
                        draw = bookDraw,
                        onAction = { actions.add(it) },
                        onOpen = { openCount += 1 },
                    )
                    ActiveCollectionDrawListCard(
                        draw = musicDraw,
                        onAction = { actions.add(it) },
                        onOpen = { openCount += 1 },
                        isResolvingMusic = resolving,
                    )
                }
            }
        }

        composeRule.onRoot().tryPerformAccessibilityChecks()
        composeRule
            .onNodeWithText("The Left Hand of Darkness", useUnmergedTree = true)
            .performClick()
        assertEquals(listOf(MainAction.OpenCatalogDetailSheet("book-1")), actions)
        assertEquals(0, openCount)

        composeRule.runOnIdle { resolving = true }
        composeRule
            .onNodeWithTag("collection_draw_resolving_spinner", useUnmergedTree = true)
            .assertIsDisplayed()
        composeRule.onNodeWithText("Kind of Blue", useUnmergedTree = true).performClick()
        assertEquals(0, openCount)
    }

    @Test
    fun homeDrawBlankMetadataPassesAccessibilityAndPlaceholderOpensList() {
        val actions = mutableListOf<MainAction>()
        val blankDraw =
            CollectionDrawSnapshot(
                collectionId = "col-misc",
                collectionSlug = "misc",
                collectionTitle = "Misc Canon",
                entryId = "item-1",
                kind = EntryKind.BOOK,
                title = "Untitled Note",
                creator = "",
                releaseDate = "",
                tags = emptyList(),
                drawNumber = 1,
                totalCount = 10,
                remainingCount = 9,
            )
        val activeGen =
            CollectionGeneratorState(
                collectionId = "col-misc",
                collectionSlug = "misc",
                collectionTitle = "Misc Canon",
                enabled = true,
                currentDraw = blankDraw,
                consumedCount = 0,
                abandonedCount = 0,
                totalCount = 10,
            )
        val emptyGen =
            activeGen.copy(collectionId = "col-done", currentDraw = null, consumedCount = 10)

        composeRule.setContent {
            RocheTheme {
                Column {
                    HomeCollectionDrawWidget(
                        generator = activeGen,
                        onAction = { actions.add(it) },
                        onOpenExternalUrl = {},
                        onOpenCollectionDraw = {},
                        isCompactColumn = false,
                    )
                    HomeCollectionDrawWidget(
                        generator = emptyGen,
                        onAction = { actions.add(it) },
                        onOpenExternalUrl = {},
                        onOpenCollectionDraw = {},
                        isCompactColumn = false,
                    )
                }
            }
        }

        composeRule.onRoot().tryPerformAccessibilityChecks()
        composeRule.onNodeWithTag("collection_draw_view_list_btn").performClick()
        assertEquals(listOf(MainAction.OpenCatalogCollection("col-done")), actions)
    }

    @Test
    fun homeDrawsStatusLinesStacksVerticallyWithoutOverlap() {
        val gen1 = sampleGenerator("col-1", "1001 Albums", "Kind of Blue", "Miles Davis")
        val gen2 = sampleGenerator("col-2", "1001 Films", "Stalker", "Andrei Tarkovsky")
        val state =
            SettingsUiState(
                settings = Settings(showCollectionDrawsOnHome = true),
                enabledGenerators = listOf(gen1, gen2),
            )

        composeRule.setContent { RocheTheme { HomeDrawsStatusLines(state = state) } }

        composeRule.onRoot().tryPerformAccessibilityChecks()
        val firstBounds =
            composeRule.onNodeWithText("1001 Albums", substring = true).getUnclippedBoundsInRoot()
        val secondBounds =
            composeRule.onNodeWithText("1001 Films", substring = true).getUnclippedBoundsInRoot()
        assertTrue(secondBounds.top >= firstBounds.bottom)
    }

    @Test
    fun pdfCardsAndTruncationNoticeInvokeActionsOnWholeCardTap() {
        var downloads = 0
        val externalUrls = mutableListOf<String>()
        var pdfDownloading by mutableStateOf(false)

        composeRule.setContent {
            RocheTheme {
                Column {
                    ReaderUncachedPdfCard(
                        externalUrl = "https://example.com/paper.pdf",
                        isDownloading = pdfDownloading,
                        onDownloadPdf = { downloads += 1 },
                        onOpenExternalUrl = { externalUrls.add(it) },
                    )
                    PdfTruncationNoticeCard(
                        renderedPages = 20,
                        totalPages = 50,
                        externalUrl = "https://example.com/long.pdf",
                        onOpenExternalUrl = { externalUrls.add(it) },
                    )
                }
            }
        }

        composeRule.onRoot().tryPerformAccessibilityChecks()
        composeRule
            .onNodeWithText("Download the PDF", substring = true, useUnmergedTree = true)
            .performClick()
        assertEquals(1, downloads)

        composeRule.runOnIdle { pdfDownloading = true }
        composeRule.onNodeWithTag("reader_downloading_pdf_indicator").assertIsDisplayed()

        composeRule.onNodeWithText("Open in browser instead", useUnmergedTree = true).performClick()
        composeRule
            .onNodeWithText(
                "Showing the first 20 of 50 pages",
                substring = true,
                useUnmergedTree = true,
            )
            .performClick()
        assertEquals(
            listOf("https://example.com/paper.pdf", "https://example.com/long.pdf"),
            externalUrls,
        )
    }

    @Test
    fun podcastFiltersLoadMoreFooterAndBusySmartTubeBehaveCleanly() {
        var expanded by mutableStateOf(false)
        var loadMoreRetries = 0
        val actions = mutableListOf<MainAction>()
        val tv =
            PairedSmartTubeDevice(
                id = "tv-busy",
                name = "Bedroom TV",
                screenId = "scr-2",
                loungeToken = "tok-2",
                tokenExpiresAtMs = 1_800_000_000_000L,
            )

        composeRule.setContent {
            RocheTheme {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    PodcastFiltersCardShell(
                        settings = PodcastFeedSettings(includeFilter = "interview"),
                        hasActive = true,
                        hasDirty = false,
                        expanded = expanded,
                        includeDraft = "interview",
                        excludeDraft = "",
                        minDurDraft = "",
                        parsedMin = null,
                        onToggleExpanded = { expanded = !expanded },
                        onIncludeChange = {},
                        onExcludeChange = {},
                        onMinDurChange = {},
                        onSave = {},
                        onClear = {},
                    )
                    BoardLoadMoreErrorFooter(
                        errorMessage = "Network timeout",
                        onRetry = { loadMoreRetries += 1 },
                    )
                    CastDevicesPanel(
                        castState = ChromecastUiState(isAvailable = false),
                        smartTubeState =
                            SmartTubeUiState(devices = listOf(tv), isConnecting = true),
                        onAction = { actions.add(it) },
                    )
                }
            }
        }

        composeRule.onRoot().tryPerformAccessibilityChecks()
        composeRule
            .onNodeWithText("Include: interview", substring = true, useUnmergedTree = true)
            .performClick()
        assertTrue(expanded)

        composeRule.onNodeWithTag("board_load_more_btn").performScrollTo().performClick()
        assertEquals(1, loadMoreRetries)

        composeRule.onNodeWithTag("smarttube_toggle_tv-busy").performScrollTo().assertIsNotEnabled()
        composeRule.onNodeWithTag("smarttube_remove_tv-busy").performScrollTo().assertIsNotEnabled()
        assertTrue(MainAction.ConnectSmartTube("tv-busy") !in actions)
        assertTrue(MainAction.RemoveSmartTubeDevice("tv-busy") !in actions)
    }

    @Test
    fun readerStaticVideoAndAudioCardsInvokeActionsAndPassAtf() {
        val watched = mutableListOf<String>()
        var queuedTv = 0
        var savedOffline = 0
        val videoEntry =
            InboxEntry(
                id = "vid-1",
                feedId = "feed-yt",
                feedTitle = "Tech Channel",
                title = "Deep Dive Video",
                url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                author = "Speaker",
                summary = null,
                contentText = null,
                contentHtml = null,
                contentType = ContentType.VIDEO,
                status = ItemStatus.UNREAD,
                isFavorite = false,
                isCachedOffline = false,
                publishedAt = "1h",
                createdAt = "2026-12-25T10:00:00Z",
                readProgress = 0.0,
                thumbnailMediaId = null,
                duration = "12:34",
                tags = emptyList(),
                entryKind = EntryKind.VIDEO,
            )
        val audioEntry =
            InboxEntry(
                id = "pod-1",
                feedId = "feed-pod",
                feedTitle = "Longform Podcast",
                title = "Episode 99",
                url = "https://example.com/ep99",
                author = "Host",
                summary = null,
                contentText = null,
                contentHtml = null,
                contentType = ContentType.AUDIO,
                status = ItemStatus.UNREAD,
                isFavorite = false,
                isCachedOffline = false,
                publishedAt = "2h",
                createdAt = "2026-12-25T09:00:00Z",
                readProgress = 0.0,
                thumbnailMediaId = null,
                duration = "45:00",
                tags = emptyList(),
                entryKind = EntryKind.PODCAST_EPISODE,
            )

        composeRule.setContent {
            RocheTheme {
                Column {
                    ReaderStaticVideoStrip(
                        videoEntry = videoEntry,
                        isSmartTubeConnected = true,
                        onWatchExternal = { watched.add(it) },
                        onQueueOnSmartTube = { queuedTv += 1 },
                    )
                    ReaderAudioPlayerCard(
                        entry = audioEntry,
                        playerState = null,
                        isDownloadingOffline = false,
                        isInAudioUpNext = false,
                        onTogglePlay = {},
                        onOpenPlayer = {},
                        onToggleOffline = { savedOffline += 1 },
                        onPlayNext = {},
                        onToggleAudioUpNext = {},
                    )
                }
            }
        }

        composeRule.onRoot().tryPerformAccessibilityChecks()
        composeRule.onNodeWithTag("reader_static_video_watch_btn").performClick()
        composeRule.onNodeWithTag("reader_static_video_queue_btn").performClick()
        composeRule.onNodeWithTag("reader_audio_offline_btn").performClick()
        assertEquals(listOf("https://www.youtube.com/watch?v=dQw4w9WgXcQ"), watched)
        assertEquals(1, queuedTv)
        assertEquals(1, savedOffline)
    }

    @Test
    fun linkEntryCandidateRowLinksOnTitleTapAndPassesAtf() {
        val linked = mutableListOf<String>()
        val candidate =
            LinkCandidate(
                entryId = "cand-1",
                title = "Deep Dive Episode 42",
                url = "https://example.com/ep42",
                feedId = "feed-pod-1",
                feedTitle = "Podcast Feed",
                feedType = FeedType.PODCAST,
                entryKind = EntryKind.PODCAST_EPISODE,
                contentType = ContentType.AUDIO,
                publishedAt = "1h",
                duration = "45:00",
            )

        composeRule.setContent {
            RocheTheme {
                LinkEntryBottomSheet(
                    sourceEntryTitle = "YouTube Video 42",
                    query = "42",
                    candidates = listOf(candidate),
                    onQueryChange = {},
                    onLinkTarget = { linked.add(it) },
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithTag("link_entry_bottom_sheet").assertIsDisplayed()
        composeRule.onRoot().tryPerformAccessibilityChecks()
        composeRule.onNodeWithText("Deep Dive Episode 42", useUnmergedTree = true).performClick()
        assertEquals(listOf("cand-1"), linked)
    }

    private fun sampleGenerator(
        id: String,
        collectionTitle: String,
        title: String,
        creator: String,
    ): CollectionGeneratorState =
        CollectionGeneratorState(
            collectionId = id,
            collectionSlug = id,
            collectionTitle = collectionTitle,
            enabled = true,
            currentDraw =
                CollectionDrawSnapshot(
                    collectionId = id,
                    collectionSlug = id,
                    collectionTitle = collectionTitle,
                    entryId = "entry-$id",
                    title = title,
                    creator = creator,
                    releaseDate = "1979",
                    drawNumber = 1,
                    totalCount = 100,
                    remainingCount = 99,
                ),
            consumedCount = 1,
            abandonedCount = 0,
            totalCount = 100,
        )
}
