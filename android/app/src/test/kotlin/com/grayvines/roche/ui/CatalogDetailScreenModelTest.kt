package com.grayvines.roche.ui

import com.grayvines.roche.data.UrlLibraryMatch
import com.grayvines.roche.data.catalog.AlbumTrackItem
import com.grayvines.roche.data.catalog.CatalogEntryDetailResult
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogListAppearance
import com.grayvines.roche.data.catalog.toMusicLaunchSnapshot
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.ui.catalog.CatalogDetailUiState
import com.grayvines.roche.ui.catalog.buildAlbumHeroMetaLine
import com.grayvines.roche.ui.catalog.buildCatalogDetailModel
import com.grayvines.roche.ui.catalog.computeCollapsedTrackCount
import com.grayvines.roche.ui.catalog.diaryEmptyStateCopy
import com.grayvines.roche.ui.catalog.formatAppearanceStanding
import com.grayvines.roche.ui.catalog.formatLoggedCountLabel
import com.grayvines.roche.ui.catalog.musicResolveKey
import com.grayvines.roche.ui.catalog.resolveDistinctTrackArtists
import com.grayvines.roche.ui.reader.ReaderUiState
import com.grayvines.roche.ui.reader.TappedReaderLink
import com.grayvines.roche.ui.reader.buildReaderLinkOrigin
import com.grayvines.roche.ui.reader.readerBackLabel
import com.grayvines.roche.ui.reader.resolveReaderEndCardModel
import com.grayvines.roche.ui.reader.resolveReaderLinkActionSheetPresentation
import com.grayvines.roche.ui.shell.MAX_CATALOG_DETAIL_STACK_DEPTH
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.RocheNavController
import com.grayvines.roche.ui.shell.RocheNavKey
import com.grayvines.roche.ui.shell.catalogDetailStack
import com.grayvines.roche.ui.shell.computeChromeFlags
import com.grayvines.roche.ui.shell.popActionForTopKey
import com.grayvines.roche.ui.shell.selectedCatalogDetailEntryId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CatalogDetailScreenModelTest {

    @Test
    fun `RocheNavController pushes pops cycles caps redirects and prunes CatalogDetail stack`() {
        val nav =
            RocheNavController(listOf(RocheNavKey.Tab(AppTab.HOME), RocheNavKey.Tab(AppTab.LISTS)))
        nav.openCatalogDetail("alb-1")
        nav.openCatalogDetail("artist-1")
        nav.openCatalogDetail("alb-2")
        assertEquals(listOf("alb-1", "artist-1", "alb-2"), nav.current().catalogDetailStack)
        assertEquals("alb-2", nav.current().selectedCatalogDetailEntryId)
        assertEquals(MainAction.PopCatalogDetail, popActionForTopKey(nav.current().last()))

        val chrome = computeChromeFlags(nav.current().last())
        assertFalse(chrome.showChrome)
        assertFalse(chrome.hasFab)

        // Navigating back to an existing entry in the stack unwinds the cycle cleanly.
        nav.openCatalogDetail("alb-1")
        assertEquals(listOf("alb-1"), nav.current().catalogDetailStack)

        // Redirecting a merged entry updates the stack key and deduplicates existing canonical.
        nav.openCatalogDetail("dup-1")
        assertTrue(nav.redirectCatalogDetailToCanonical("dup-1", "canon-1"))
        assertEquals(listOf("alb-1", "canon-1"), nav.current().catalogDetailStack)

        // Archive-style clearRemovedEntries keeps CatalogDetail; delete-style prunes it.
        nav.clearRemovedEntries(setOf("canon-1"), clearingActivePlayer = false)
        assertEquals(listOf("alb-1", "canon-1"), nav.current().catalogDetailStack)
        nav.clearRemovedEntries(
            setOf("canon-1"),
            clearingActivePlayer = false,
            pruneCatalogDetail = true,
        )
        assertEquals(listOf("alb-1"), nav.current().catalogDetailStack)

        // Pushing beyond MAX_CATALOG_DETAIL_STACK_DEPTH evicts the oldest CatalogDetail entries.
        for (idx in 2..MAX_CATALOG_DETAIL_STACK_DEPTH + 3) {
            nav.openCatalogDetail("alb-$idx")
        }
        assertEquals(MAX_CATALOG_DETAIL_STACK_DEPTH, nav.current().catalogDetailStack.size)
        assertEquals("alb-4", nav.current().catalogDetailStack.first())
        assertEquals(
            "alb-${MAX_CATALOG_DETAIL_STACK_DEPTH + 3}",
            nav.current().selectedCatalogDetailEntryId,
        )

        nav.popCatalogDetailIfMatches("alb-${MAX_CATALOG_DETAIL_STACK_DEPTH + 3}")
        assertEquals(MAX_CATALOG_DETAIL_STACK_DEPTH - 1, nav.current().catalogDetailStack.size)
    }

    @Test
    fun `buildCatalogDetailModel gates target flags by entryId and handles merged canonical ids`() {
        val canonicalAlbum =
            CatalogEntryItem(
                id = "canon-alb",
                kind = EntryKind.ALBUM,
                title = "In Rainbows",
                creators = listOf("Radiohead"),
                url = null,
                publishedAt = null,
                releaseYear = 2007,
                summary = null,
                thumbnailUrl = null,
                identifiers = emptyList(),
            )
        val resolvingKey = canonicalAlbum.toMusicLaunchSnapshot().musicResolveKey()
        val staleFlagsState =
            CatalogDetailUiState(
                entryStack = listOf("dup-alb"),
                catalogDetail = CatalogEntryDetailResult(entry = canonicalAlbum),
                catalogDetailRequestedEntryId = "dup-alb",
                targetFlagsEntryId = "other-article",
                isReadable = true,
                isSubscribedFeed = true,
                resolvingMusicEntryId = resolvingKey,
            )
        val model = buildCatalogDetailModel("dup-alb", staleFlagsState)
        assertNotNull(model)
        assertEquals("canon-alb", model!!.entry.id)
        assertFalse(model.isReadable)
        assertFalse(model.isSubscribedFeed)
        assertTrue(model.isResolvingMusic)

        val matchedFlagsState = staleFlagsState.copy(targetFlagsEntryId = "dup-alb")
        val matchedModel = buildCatalogDetailModel("dup-alb", matchedFlagsState)!!
        assertTrue(matchedModel.isReadable)
        assertTrue(matchedModel.isSubscribedFeed)
    }

    @Test
    fun `album hero metadata multi-disc collapse and distinct track artists work cleanly`() {
        val ep =
            CatalogEntryItem(
                id = "ep-1",
                kind = EntryKind.ALBUM,
                title = "Into the Flame",
                creators = listOf("Radiohead"),
                url = null,
                publishedAt = null,
                releaseYear = 2011,
                summary = null,
                thumbnailUrl = null,
                identifiers = emptyList(),
                metadataJson = """{"release_type":"ep"}""",
            )
        val tracks =
            listOf(
                AlbumTrackItem(disc = 1, number = 1, title = "Track 1", durationMs = 240_000L),
                AlbumTrackItem(disc = 1, number = 2, title = "Track 2", durationMs = 300_000L),
            )
        assertEquals(
            "EP · 2011 · 2 tracks · 9 min · 3 listens",
            buildAlbumHeroMetaLine(ep, tracks, 3),
        )
        assertEquals("EP · 2011", buildAlbumHeroMetaLine(ep, emptyList(), 0))

        // Multi-disc double album (10 + 10) snaps collapsed preview to end of Disc 1.
        val doubleAlbum =
            (1..10).map { AlbumTrackItem(disc = 1, number = it, title = "D1T$it") } +
                (1..10).map { AlbumTrackItem(disc = 2, number = it, title = "D2T$it") }
        assertEquals(10, computeCollapsedTrackCount(doubleAlbum))
        val singleDisc16 = (1..16).map { AlbumTrackItem(disc = 1, number = it, title = "T$it") }
        assertEquals(12, computeCollapsedTrackCount(singleDisc16))
        val shortAlbum = (1..14).map { AlbumTrackItem(disc = 1, number = it, title = "T$it") }
        assertEquals(14, computeCollapsedTrackCount(shortAlbum))

        assertEquals(
            "",
            resolveDistinctTrackArtists(listOf("Radiohead"), listOf("Radiohead")),
        )
        assertEquals(
            "Radiohead, Thom Yorke",
            resolveDistinctTrackArtists(listOf("Radiohead", "Thom Yorke"), listOf("Radiohead")),
        )
        assertEquals(
            "Guest Artist",
            resolveDistinctTrackArtists(listOf("Guest Artist"), listOf("Various Artists")),
        )
    }

    @Test
    fun `readerBackLabel formats CatalogDetail origin cleanly`() {
        assertEquals(
            "← OK Computer",
            readerBackLabel(
                ReaderUiState(
                    isAboveCatalogDetail = true,
                    previousCatalogDetailTitle = "OK Computer",
                    activeTab = AppTab.LISTS,
                )
            ),
        )
        assertEquals(
            "← Details",
            readerBackLabel(
                ReaderUiState(
                    isAboveCatalogDetail = true,
                    previousCatalogDetailTitle = null,
                    activeTab = AppTab.LISTS,
                )
            ),
        )
        assertEquals(
            "← A Very Long Catalog Ent…",
            readerBackLabel(
                ReaderUiState(
                    isAboveCatalogDetail = true,
                    previousCatalogDetailTitle = "A Very Long Catalog Entry Title Indeed",
                )
            ),
        )
    }

    @Test
    fun `standing formatting and kind-aware diary and reader copy match entry kind`() {
        val ranked =
            CatalogListAppearance(
                collectionId = "col-albums",
                title = "Albums",
                rank = 4,
                totalCount = 82,
                tier = 'S',
                isDynamic = true,
                scoreOutOfTen = 9.1,
            )
        assertEquals("#4 of 82", formatAppearanceStanding(ranked))
        assertEquals(
            "Unranked · 82 in list",
            formatAppearanceStanding(ranked.copy(rank = null)),
        )

        assertEquals("No listens logged yet.", diaryEmptyStateCopy(EntryKind.ALBUM))
        assertEquals("No reads logged yet.", diaryEmptyStateCopy(EntryKind.BOOK))
        assertEquals("No watches logged yet.", diaryEmptyStateCopy(EntryKind.MOVIE))
        assertEquals("No plays logged yet.", diaryEmptyStateCopy(EntryKind.GAME))
        assertEquals("1 listen", formatLoggedCountLabel(EntryKind.ALBUM, 1))
        assertEquals("2 reads", formatLoggedCountLabel(EntryKind.BOOK, 2))
        assertNull(formatLoggedCountLabel(EntryKind.ALBUM, 0))

        val podcastEpisode =
            InboxEntry(
                id = "ep-1",
                feedId = "pod-1",
                feedTitle = "Tech Talk",
                title = "Episode 42",
                url = "https://pod.example.com/ep42",
                author = "Host",
                summary = null,
                contentText = null,
                contentHtml = null,
                contentType = ContentType.AUDIO,
                status = ItemStatus.UNREAD,
                isFavorite = false,
                isCachedOffline = false,
                publishedAt = null,
                createdAt = "2026-12-01T00:00:00Z",
                readProgress = 0.0,
                thumbnailMediaId = null,
                duration = "45:00",
                tags = emptyList(),
                thumbnailUrl = null,
                audioUrl = "https://cdn.example.com/ep42.mp3",
                entryKind = EntryKind.PODCAST_EPISODE,
            )
        assertEquals(
            "Finished listening?",
            resolveReaderEndCardModel(podcastEpisode, isLocalPdf = false).headingText,
        )

        val origin = buildReaderLinkOrigin(podcastEpisode)
        val selfPres =
            resolveReaderLinkActionSheetPresentation(
                tappedLink = TappedReaderLink("https://pod.example.com/ep42"),
                origin = origin,
                lookupResult = null,
                isSmartTubeConnected = false,
            )
        assertEquals("Current episode", selfPres.statusBadge?.label)

        val queuedPres =
            resolveReaderLinkActionSheetPresentation(
                tappedLink = TappedReaderLink("https://example.com/ref"),
                origin = origin,
                lookupResult =
                    UrlLibraryMatch(
                        entryId = "ref-1",
                        title = "Referenced Post",
                        feedTitle = "Blog",
                        entryKind = EntryKind.ARTICLE,
                        contentType = ContentType.ARTICLE,
                        inQueue = true,
                        isFinished = false,
                        isDismissed = false,
                        inInbox = false,
                        isStarred = false,
                        foundIn = emptyList(),
                    ),
                isSmartTubeConnected = false,
            )
        assertTrue(queuedPres.primaryActions.any { it.label == "Note \"Found in this episode\"" })
    }
}
