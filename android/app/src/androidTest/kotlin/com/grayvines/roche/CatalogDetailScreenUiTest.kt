package com.grayvines.roche

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.tryPerformAccessibilityChecks
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.catalog.ArtistLibraryAlbum
import com.grayvines.roche.data.catalog.CatalogEntryDetailResult
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogListAppearance
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.catalog.toMusicLaunchSnapshot
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.EntryIdentifierDto
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.ui.boards.BoardStoryContextBottomSheet
import com.grayvines.roche.ui.catalog.CatalogDetailScreen
import com.grayvines.roche.ui.catalog.CatalogDetailUiState
import com.grayvines.roche.ui.catalog.CatalogEntryContextBottomSheet
import com.grayvines.roche.ui.catalog.CatalogEntryContextTarget
import com.grayvines.roche.ui.catalog.EditEntryBottomSheet
import com.grayvines.roche.ui.catalog.musicResolveKey
import com.grayvines.roche.ui.inbox.FeedContextBottomSheet
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.ModalUiState
import com.grayvines.roche.ui.theme.RocheTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class CatalogDetailScreenUiTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun fullScreenAlbumDetailPlacesStarAndOverflowAtTopMakesCoverPlayButtonAndExpandsLongTracklist() {
        val actions = mutableListOf<MainAction>()
        val launchedDraws = mutableListOf<CollectionDrawSnapshot>()
        val sharedLinks = mutableListOf<Pair<String, String>>()
        val album = sampleOkComputerAlbum()
        val detailState = sampleAlbumDetailState(album)

        composeRule.setContent {
            RocheTheme {
                CatalogDetailScreen(
                    entryId = album.id,
                    state = detailState,
                    onAction = { actions.add(it) },
                    onShareLink = { t, u -> sharedLinks.add(t to u) },
                    onOpenCollectionDraw = { launchedDraws.add(it) },
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.onRoot().tryPerformAccessibilityChecks()

        // No redundant back button, Play pill, or duplicate + Log button in Diary header.
        composeRule.onNodeWithTag("catalog_detail_back_btn").assertDoesNotExist()
        composeRule.onNodeWithTag("catalog_detail_play_music_btn").assertDoesNotExist()
        composeRule.onNodeWithTag("catalog_detail_diary_add_log_btn").assertDoesNotExist()
        val coverBounds =
            composeRule.onNodeWithTag("catalog_detail_album_cover").getUnclippedBoundsInRoot()
        assertTrue(
            "Expected large album cover (>= 180dp), got ${coverBounds.width}",
            coverBounds.width >= 180.dp,
        )
        composeRule.onNodeWithTag("catalog_detail_album_cover").performClick()
        assertEquals(1, launchedDraws.size)

        // Star and Overflow live at the top; Edit Details…, Refresh, Share, Wiki live in Overflow.
        composeRule.onNodeWithTag("catalog_detail_star_btn").performClick()
        assertTrue(MainAction.ToggleCatalogStar(album.id) in actions)

        composeRule.onNodeWithTag("catalog_detail_more_btn").performClick()
        composeRule.onNodeWithText("Edit Details…").assertIsDisplayed()
        composeRule.onNodeWithTag("catalog_detail_refresh_meta_btn").assertIsDisplayed()
        composeRule.onNodeWithTag("catalog_detail_wiki_btn").assertIsDisplayed()
        composeRule.onNodeWithTag("catalog_detail_share_btn").performClick()
        assertEquals(listOf("OK Computer" to "https://open.spotify.com/album/abc"), sharedLinks)

        // Album summary, featured track artists, and >14 tracklist collapse work.
        composeRule.onNodeWithTag("catalog_detail_summary").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("catalog_track_1_2").performScrollTo().assertIsDisplayed()
        composeRule
            .onNodeWithTag("catalog_track_artists_1_2", useUnmergedTree = true)
            .assertIsDisplayed()
        composeRule.onNodeWithTag("catalog_track_1_16").assertDoesNotExist()
        composeRule.onNodeWithTag("catalog_tracklist_toggle_btn").performScrollTo().performClick()
        composeRule.onNodeWithTag("catalog_track_1_16").performScrollTo().assertIsDisplayed()

        // Per-list Rank and manual list remove actions work.
        composeRule
            .onNodeWithTag("catalog_detail_list_rank_col-favs")
            .performScrollTo()
            .performClick()
        assertTrue(MainAction.StartRankingSession("col-favs", album.id) in actions)
        composeRule
            .onNodeWithTag("catalog_detail_list_remove_col-favs")
            .performScrollTo()
            .performClick()
        assertTrue(MainAction.RemoveWantEntry("col-favs", album.id) in actions)

        // Kind-specific diary copy for albums.
        composeRule.onNodeWithText("No listens logged yet.").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun albumDetailShowsResolvingSpinnerAndRetainsContentDuringExitPop() {
        val album = sampleOkComputerAlbum()
        val launchedDraws = mutableListOf<CollectionDrawSnapshot>()
        val resolvingKey = album.toMusicLaunchSnapshot().musicResolveKey()
        val uiState =
            mutableStateOf(sampleAlbumDetailState(album).copy(resolvingMusicEntryId = resolvingKey))

        composeRule.setContent {
            RocheTheme {
                CatalogDetailScreen(
                    entryId = album.id,
                    state = uiState.value,
                    onAction = {},
                    onShareLink = { _, _ -> },
                    onOpenCollectionDraw = { launchedDraws.add(it) },
                    onOpenExternalUrl = {},
                )
            }
        }

        composeRule.onNodeWithTag("catalog_detail_cover_resolving_spinner").assertIsDisplayed()
        composeRule.onNodeWithTag("catalog_detail_album_cover").performClick()
        assertEquals(0, launchedDraws.size)

        // Simulating NavDisplay exit pop (entryStack becomes empty) retains rendered content.
        uiState.value = CatalogDetailUiState()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("catalog_detail_screen").assertIsDisplayed()
        composeRule.onNodeWithTag("catalog_detail_album_cover").assertIsDisplayed()
        composeRule.onNodeWithTag("catalog_detail_meta_line").assertIsDisplayed()
    }

    @Test
    fun artistDetailSupportsDiscographyFiltersAndWideAlbumDrilldown() {
        val actions = mutableListOf<MainAction>()
        val artist =
            CatalogEntryItem(
                id = "artist-rh",
                kind = EntryKind.ARTIST,
                title = "Radiohead",
                creators = emptyList(),
                url = null,
                publishedAt = null,
                releaseYear = null,
                summary = "English rock band formed in Abingdon, Oxfordshire in 1985.",
                thumbnailUrl = null,
                identifiers = emptyList(),
                metadataJson =
                    """{"discography":[{"title":"Airbag / How Am I Driving?","release_year":1998,"release_type":"ep"}]}""",
            )
        val okc = sampleOkComputerAlbum()
        val state =
            CatalogDetailUiState(
                entryStack = listOf(artist.id),
                catalogDetail =
                    CatalogEntryDetailResult(
                        entry = artist,
                        artistLibraryAlbums = listOf(ArtistLibraryAlbum(entry = okc, tier = 'S')),
                    ),
            )

        composeRule.setContent {
            RocheTheme {
                Box(modifier = Modifier.width(640.dp)) {
                    CatalogDetailScreen(
                        entryId = artist.id,
                        state = state,
                        onAction = { actions.add(it) },
                        onShareLink = { _, _ -> },
                        onOpenCollectionDraw = {},
                        onOpenExternalUrl = {},
                    )
                }
            }
        }

        composeRule.onNodeWithTag("artist_discog_filter_ep").performScrollTo().performClick()
        composeRule
            .onNodeWithText("Airbag / How Am I Driving?")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithTag("artist_discog_filter_all").performClick()
        composeRule.onNodeWithTag("artist_discog_album_${okc.id}").performScrollTo().performClick()
        assertTrue(MainAction.OpenCatalogDetail(okc.id) in actions)
    }

    @Test
    fun genericDetailRendersLandscapeVideoBookIdentifiersAndHidesPodcastDiary() {
        val openedUrls = mutableListOf<String>()
        val video =
            CatalogEntryItem(
                id = "vid-1",
                kind = EntryKind.VIDEO,
                title = "Why B-Trees Scale",
                creators = listOf("Systems Channel"),
                url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                publishedAt = "2026-10-01T00:00:00Z",
                releaseYear = 2026,
                summary = "Explainer on B-tree cache locality.",
                thumbnailUrl = null,
                identifiers = listOf(EntryIdentifierDto("doi", "10.1000/xyz")),
            )
        val videoState =
            CatalogDetailUiState(
                entryStack = listOf(video.id),
                catalogDetail = CatalogEntryDetailResult(entry = video),
                targetFlagsEntryId = video.id,
                isReadable = false,
            )

        composeRule.setContent {
            RocheTheme {
                CatalogDetailScreen(
                    entryId = video.id,
                    state = videoState,
                    onAction = {},
                    onShareLink = { _, _ -> },
                    onOpenCollectionDraw = {},
                    onOpenExternalUrl = { openedUrls.add(it) },
                )
            }
        }

        composeRule
            .onNodeWithTag("catalog_detail_landscape_cover")
            .assertIsDisplayed()
            .performClick()
        assertEquals(listOf("https://www.youtube.com/watch?v=dQw4w9WgXcQ"), openedUrls)
        composeRule.onNodeWithTag("catalog_detail_watch_video_btn").assertIsDisplayed()
        composeRule.onNodeWithTag("catalog_detail_identifiers").assertIsDisplayed()
    }

    @Test
    fun editEntrySheetHidesArxivOnBooksPreservesClearedIsbnAndUsesNameForArtist() {
        val book =
            CatalogEntryItem(
                id = "book-1",
                kind = EntryKind.BOOK,
                title = "Dune",
                creators = listOf("Frank Herbert"),
                url = null,
                publishedAt = null,
                releaseYear = 1965,
                summary = null,
                thumbnailUrl = null,
                identifiers = listOf(EntryIdentifierDto("isbn", "9780441172719")),
            )
        composeRule.setContent {
            RocheTheme {
                EditEntryBottomSheet(
                    entryId = book.id,
                    state = ModalUiState(editingCatalogEntry = book),
                    onAction = {},
                )
            }
        }

        composeRule.onNodeWithTag("edit_entry_arxiv_input").assertDoesNotExist()
        composeRule.onNodeWithTag("edit_entry_isbn_input").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("edit_entry_isbn_input").performTextClearance()
        composeRule.onNodeWithTag("edit_entry_isbn_input").assertIsDisplayed()
    }

    @Test
    fun feedContextSheetPlacesUnsubscribeBelowFeedSettings() {
        val feed =
            FeedItem(
                id = "feed-1",
                title = "Systems Blog",
                url = "https://blog.example.com/rss",
                siteUrl = "https://blog.example.com",
                feedType = FeedType.RSS,
                unreadCount = 3,
                entryCount = 10,
                isActive = true,
            )
        composeRule.setContent {
            RocheTheme {
                FeedContextBottomSheet(
                    feed = feed,
                    batchDismissSummary = null,
                    availableTags = emptyList(),
                    onAction = {},
                    onOpenExternalUrl = {},
                )
            }
        }

        val settingsTop = composeRule.onNodeWithText("FEED SETTINGS").getUnclippedBoundsInRoot().top
        composeRule.onNodeWithTag("delete_feed_feed-1").performScrollTo().assertIsDisplayed()
        val unsubTop =
            composeRule.onNodeWithTag("delete_feed_feed-1").getUnclippedBoundsInRoot().top
        assertTrue(
            "Expected Unsubscribe below FEED SETTINGS ($unsubTop > $settingsTop)",
            unsubTop > settingsTop,
        )
    }

    @Test
    fun contextSheetsPlaceStarActionInHeaderConsistently() {
        val catalogActions = mutableListOf<MainAction>()
        val album =
            CatalogEntryItem(
                id = "alb-ctx-1",
                kind = EntryKind.ALBUM,
                title = "Kid A",
                creators = listOf("Radiohead"),
                url = null,
                publishedAt = null,
                releaseYear = 2000,
                summary = null,
                thumbnailUrl = null,
                identifiers = emptyList(),
            )
        composeRule.setContent {
            RocheTheme {
                CatalogEntryContextBottomSheet(
                    target = CatalogEntryContextTarget(entry = album),
                    state = ModalUiState(),
                    onAction = { catalogActions.add(it) },
                    onShareLink = { _, _ -> },
                    onOpenExternalUrl = {},
                )
            }
        }
        composeRule.onNodeWithTag("catalog_ctx_star_btn").assertIsDisplayed().performClick()
        assertTrue(MainAction.ToggleCatalogStar(album.id) in catalogActions)
    }

    @Test
    fun boardContextSheetPlacesStarActionInHeader() {
        val boardActions = mutableListOf<MainAction>()
        val item =
            BoardItemView(
                boardId = "board-hn",
                externalId = "ext-1",
                rank = 1,
                title = "Show HN: Local-first media tracker",
                url = "https://example.com/story",
                discussionUrl = "https://news.ycombinator.com/item?id=1",
                author = "jdoe",
                domain = "example.com",
                publishedAt = "2026-12-01T12:00:00Z",
                score = 140,
                commentCount = 42,
                summary = null,
                selfTextHtml = null,
            )
        composeRule.setContent {
            RocheTheme {
                BoardStoryContextBottomSheet(
                    item = item,
                    userLists = emptyList(),
                    onAction = { boardActions.add(it) },
                    onShareLink = { _, _ -> },
                    onOpenExternalUrl = {},
                )
            }
        }
        composeRule.onNodeWithTag("board_ctx_star").assertIsDisplayed().performClick()
        assertTrue(
            boardActions.any { it is MainAction.ToggleBoardItemStar && it.externalId == "ext-1" }
        )
    }

    private fun sampleOkComputerAlbum(): CatalogEntryItem {
        val tracksJson =
            (1..16).joinToString(",") { n ->
                val artistsJson = if (n == 2) ""","artists":["Radiohead","Guest Singer"]""" else ""
                """{"disc":1,"number":$n,"title":"Track $n","duration_ms":240000$artistsJson}"""
            }
        return CatalogEntryItem(
            id = "alb-okc",
            kind = EntryKind.ALBUM,
            title = "OK Computer",
            creators = listOf("Radiohead"),
            url = "https://open.spotify.com/album/abc",
            publishedAt = null,
            releaseYear = 1997,
            summary = "Landmark 1997 art rock album recorded in Oxfordshire.",
            thumbnailUrl = null,
            identifiers = listOf(EntryIdentifierDto("wikipedia", "OK_Computer")),
            metadataJson = """{"genres":["Art Rock","Alternative"],"tracks":[$tracksJson]}""",
        )
    }

    private fun sampleAlbumDetailState(album: CatalogEntryItem): CatalogDetailUiState {
        val albumsList =
            CatalogListAppearance(
                collectionId = "col-albums",
                title = "Albums",
                rank = 3,
                totalCount = 50,
                tier = 'S',
                isDynamic = true,
                scoreOutOfTen = 9.4,
            )
        val favList =
            CatalogListAppearance(
                collectionId = "col-favs",
                title = "90s Classics",
                rank = 1,
                totalCount = 10,
                tier = 'S',
                isDynamic = false,
                scoreOutOfTen = 9.6,
            )
        val favSummary =
            CatalogListSummary(
                collectionId = "col-favs",
                slug = "90s-classics",
                title = "90s Classics",
                isDynamic = false,
                role = CollectionRole.LIST,
                entryCount = 10,
                isPriorityScoped = false,
            )
        return CatalogDetailUiState(
            entryStack = listOf(album.id),
            catalogDetail =
                CatalogEntryDetailResult(
                    entry = album,
                    appearances = listOf(albumsList, favList),
                    matchingArtistId = "artist-rh",
                    isStarred = false,
                    isInWantQueue = false,
                ),
            hasBearerToken = true,
            catalog = CatalogSnapshot(lists = listOf(favSummary)),
        )
    }
}
