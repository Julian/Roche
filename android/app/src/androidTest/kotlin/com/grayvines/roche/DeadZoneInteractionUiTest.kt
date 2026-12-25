package com.grayvines.roche

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.accessibility.enableAccessibilityChecks
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.tryPerformAccessibilityChecks
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.grayvines.roche.data.boards.BoardSummary
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.catalog.CollectionGeneratorState
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.BoardOrderMode
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.playback.cast.ChromecastUiState
import com.grayvines.roche.playback.smarttube.PairedSmartTubeDevice
import com.grayvines.roche.playback.smarttube.SmartTubeUiState
import com.grayvines.roche.ui.boards.BoardErrorBanner
import com.grayvines.roche.ui.boards.BoardPausedBanner
import com.grayvines.roche.ui.catalog.ActiveCollectionDrawListCard
import com.grayvines.roche.ui.catalog.HomeCollectionDrawWidget
import com.grayvines.roche.ui.components.RocheSectionHeader
import com.grayvines.roche.ui.player.CastDevicesPanel
import com.grayvines.roche.ui.reader.ReaderAudioPlayerCard
import com.grayvines.roche.ui.reader.ReaderStaticVideoStrip
import com.grayvines.roche.ui.shell.DrawNoteDialogMode
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.theme.RocheTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DeadZoneInteractionUiTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Before
    fun setupAccessibilityChecks() {
        composeRule.enableAccessibilityChecks()
    }

    @Test
    fun activeCollectionDrawListCardOpensFromTitleAndSubtitleWithoutPlayButton() {
        val actions = mutableListOf<MainAction>()
        var openCount = 0
        val draw = sampleAlbumDraw()

        composeRule.setContent {
            RocheTheme {
                ActiveCollectionDrawListCard(
                    draw = draw,
                    onAction = { actions.add(it) },
                    onOpen = { openCount += 1 },
                )
            }
        }

        composeRule.onNodeWithText("Play").assertDoesNotExist()
        composeRule.onNodeWithTag("companion_draw_open_btn").assertDoesNotExist()
        composeRule.onNodeWithText("Kind of Blue", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("Miles Davis · 1959", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onRoot().tryPerformAccessibilityChecks()

        composeRule.onNodeWithText("Kind of Blue", useUnmergedTree = true).performClick()
        composeRule.onNodeWithText("Miles Davis · 1959", useUnmergedTree = true).performClick()
        assertEquals(2, openCount)

        composeRule.onNodeWithTag("companion_draw_open_area").performTouchInput { longClick() }
        composeRule.onNodeWithTag("companion_draw_finish_btn").performClick()
        composeRule.onNodeWithTag("companion_draw_abandon_btn").performClick()
        assertEquals(
            listOf(
                MainAction.OpenCatalogDetailSheet("album-kind-of-blue"),
                MainAction.OpenDrawNoteDialog("col-1001", DrawNoteDialogMode.FINISH_AND_RANK),
                MainAction.OpenDrawNoteDialog("col-1001", DrawNoteDialogMode.ABANDON),
            ),
            actions,
        )
    }

    @Test
    fun homeCollectionDrawNonCompactMetadataOpensDetail() {
        val actions = mutableListOf<MainAction>()
        val openedDraws = mutableListOf<CollectionDrawSnapshot>()
        val draw = sampleAlbumDraw()
        val generator =
            CollectionGeneratorState(
                collectionId = draw.collectionId,
                collectionSlug = draw.collectionSlug,
                collectionTitle = draw.collectionTitle,
                enabled = true,
                currentDraw = draw,
                consumedCount = 13,
                abandonedCount = 0,
                totalCount = 1001,
            )

        composeRule.setContent {
            RocheTheme {
                HomeCollectionDrawWidget(
                    generator = generator,
                    onAction = { actions.add(it) },
                    onOpenExternalUrl = {},
                    onOpenCollectionDraw = { openedDraws.add(it) },
                    isCompactColumn = false,
                )
            }
        }

        composeRule.onRoot().tryPerformAccessibilityChecks()
        composeRule.onNodeWithTag("collection_draw_media_meta").performClick()
        composeRule.onNodeWithTag("collection_draw_cover").performClick()
        assertEquals(listOf(MainAction.OpenCatalogDetailSheet(draw.entryId)), actions)
        assertEquals(listOf(draw), openedDraws)
    }

    @Test
    fun readerAudioCardAndStaticVideoStripRespondAcrossMainBody() {
        var openedPlayer = 0
        var toggledPlay = 0
        val watchedUrls = mutableListOf<String>()
        val podcastEntry = samplePodcastEntry()
        val videoEntry = sampleVideoEntry()

        composeRule.setContent {
            RocheTheme {
                Column {
                    ReaderAudioPlayerCard(
                        entry = podcastEntry,
                        playerState = null,
                        isDownloadingOffline = false,
                        isInAudioUpNext = false,
                        onTogglePlay = { toggledPlay += 1 },
                        onOpenPlayer = { openedPlayer += 1 },
                        onToggleOffline = {},
                        onPlayNext = {},
                        onToggleAudioUpNext = {},
                    )
                    ReaderStaticVideoStrip(
                        videoEntry = videoEntry,
                        isSmartTubeConnected = false,
                        onWatchExternal = { watchedUrls.add(it) },
                    )
                }
            }
        }

        composeRule.onNodeWithText("Player").assertDoesNotExist()
        composeRule.onRoot().tryPerformAccessibilityChecks()
        composeRule.onNodeWithText("Podcast episode", useUnmergedTree = true).performClick()
        composeRule.onNodeWithTag("reader_audio_play_btn").performClick()
        composeRule
            .onNodeWithText("YouTube upload · static image", useUnmergedTree = true)
            .performClick()

        assertEquals(1, openedPlayer)
        assertEquals(1, toggledPlay)
        assertEquals(listOf(videoEntry.url), watchedUrls)
    }

    @Test
    fun smartTubeRowBoardBannersAndDualSectionHeaderRespondAcrossBody() {
        val actions = mutableListOf<MainAction>()
        var resumedBoard = 0
        var retriedBoard = 0
        var primaryHeaderClicks = 0
        var secondaryHeaderClicks = 0
        val tv =
            PairedSmartTubeDevice(
                id = "tv-1",
                name = "Living Room TV",
                screenId = "scr-1",
                loungeToken = "tok-test",
                tokenExpiresAtMs = 1_800_000_000_000L,
            )
        val pausedBoard = samplePausedBoard()

        composeRule.setContent {
            RocheTheme {
                Column {
                    RocheSectionHeader(
                        label = "Queue",
                        badgeText = "3",
                        actionLabel = "All →",
                        actionTestTag = "test_header_all",
                        onActionClick = { primaryHeaderClicks += 1 },
                        secondaryActionLabel = "Offline (2)",
                        secondaryActionTestTag = "test_header_offline",
                        onSecondaryActionClick = { secondaryHeaderClicks += 1 },
                    )
                    BoardPausedBanner(board = pausedBoard, onResume = { resumedBoard += 1 })
                    BoardErrorBanner(errorMessage = "HTTP 502", onRetry = { retriedBoard += 1 })
                    CastDevicesPanel(
                        castState = ChromecastUiState(isAvailable = false),
                        smartTubeState = SmartTubeUiState(devices = listOf(tv)),
                        onAction = { actions.add(it) },
                    )
                }
            }
        }

        composeRule.onRoot().tryPerformAccessibilityChecks()
        composeRule.onNodeWithText("QUEUE", useUnmergedTree = true).performClick()
        composeRule.onNodeWithTag("test_header_offline").performClick()
        composeRule.onNodeWithText("Hacker News is paused", useUnmergedTree = true).performClick()
        composeRule.onNodeWithText("HTTP 502", useUnmergedTree = true).performClick()
        composeRule.onNodeWithText("Living Room TV", useUnmergedTree = true).performClick()

        assertEquals(1, primaryHeaderClicks)
        assertEquals(1, secondaryHeaderClicks)
        assertEquals(1, resumedBoard)
        assertEquals(1, retriedBoard)
        assertTrue(MainAction.ConnectSmartTube("tv-1") in actions)
    }

    private fun sampleAlbumDraw(): CollectionDrawSnapshot =
        CollectionDrawSnapshot(
            collectionId = "col-1001",
            collectionSlug = "1001_albums",
            collectionTitle = "1001 Albums",
            entryId = "album-kind-of-blue",
            kind = EntryKind.ALBUM,
            title = "Kind of Blue",
            creator = "Miles Davis",
            releaseDate = "1959",
            tags = listOf("jazz", "modal jazz"),
            drawNumber = 14,
            totalCount = 1001,
            remainingCount = 988,
            wikipediaUrl = "https://en.wikipedia.org/wiki/Kind_of_Blue",
        )

    private fun samplePodcastEntry(): InboxEntry =
        InboxEntry(
            id = "pod-1",
            feedId = "feed-pod",
            feedTitle = "Design Cast",
            title = "Touch Targets",
            url = "https://example.com/pod/1",
            author = "Host",
            summary = null,
            contentText = null,
            contentHtml = null,
            contentType = ContentType.AUDIO,
            status = ItemStatus.UNREAD,
            isFavorite = false,
            isCachedOffline = true,
            publishedAt = "1h",
            createdAt = "2026-12-25T10:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = "24:00",
            tags = emptyList(),
            entryKind = EntryKind.PODCAST_EPISODE,
        )

    private fun sampleVideoEntry(): InboxEntry =
        InboxEntry(
            id = "vid-1",
            feedId = "feed-yt",
            feedTitle = "Tech Talks",
            title = "Static Audio Upload",
            url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            author = "Speaker",
            summary = null,
            contentText = null,
            contentHtml = null,
            contentType = ContentType.VIDEO,
            status = ItemStatus.UNREAD,
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2h",
            createdAt = "2026-12-25T09:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = "12:34",
            tags = emptyList(),
        )

    private fun samplePausedBoard(): BoardSummary =
        BoardSummary(
            id = "board-hn",
            adapterType = BoardAdapterType.HACKER_NEWS,
            sourceKey = "hn:top",
            sourceUrl = "https://news.ycombinator.com",
            sourceConfigJson = "{}",
            title = "Hacker News",
            orderMode = BoardOrderMode.RANKED,
            pollInterval = 60,
            isActive = false,
        )
}
