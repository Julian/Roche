package com.grayvines.roche.model

import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.data.catalog.extractArtistSubtitle
import com.grayvines.roche.data.catalog.extractReleaseType
import com.grayvines.roche.ui.catalog.CatalogCollectionUiState
import com.grayvines.roche.ui.catalog.buildQuickLogAction
import com.grayvines.roche.ui.catalog.catalogEnrichingStatusLabel
import com.grayvines.roche.ui.catalog.hasAlbumEnrichmentSource
import com.grayvines.roche.ui.catalog.hasMediaArtEnrichmentSource
import com.grayvines.roche.ui.catalog.resolveCatalogListViewPresentation
import com.grayvines.roche.ui.catalog.resolveNextBaselineArtworkCoverage
import com.grayvines.roche.ui.catalog.shouldAutoEnrichCatalogEntry
import com.grayvines.roche.ui.queue.resolveWantQueueViewPresentation
import com.grayvines.roche.ui.shell.ListsUiState
import com.grayvines.roche.ui.shell.MainScrollStateHolder
import com.grayvines.roche.ui.shell.ShellUiState
import com.grayvines.roche.ui.shell.buildQuickLogUpsertInput
import com.grayvines.roche.ui.shell.listsDetailScrollKey
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CrossPlatformParityTest {

    @Test
    fun `B1 kind-scoped catalog lists use kind scope keys, per-kind defaults, per-kind baselines, and grid scroll keys`() =
        runTest {
            assertEquals("list:col-mix", listViewModeScopeKey("col-mix"))
            assertEquals("list:col-mix:podcast", listViewModeScopeKey("col-mix", EntryKind.PODCAST))

            val mixedList =
                CatalogListSummary(
                    collectionId = "col-mix",
                    slug = "custom-mix",
                    title = "Favorites",
                    isDynamic = false,
                    role = CollectionRole.LIST,
                    entryCount = 4,
                    isPriorityScoped = false,
                )
            val podcastEntry =
                sampleRanked(
                    "p1",
                    EntryKind.PODCAST,
                    "Hardcore History",
                    "https://cdn.example.com/p.jpg",
                )
            val movieNoArt = sampleRanked("m1", EntryKind.MOVIE, "Stalker", thumbnailUrl = null)
            val movieArt =
                sampleRanked("m2", EntryKind.MOVIE, "Solaris", "https://cdn.example.com/m2.jpg")
            val baseCounts = listOf(EntryKind.PODCAST to 2, EntryKind.MOVIE to 2)

            val unfilteredState =
                CatalogCollectionUiState(
                    collectionId = "col-mix",
                    entries = listOf(podcastEntry, movieArt),
                    kindCounts = baseCounts,
                    selectedKind = null,
                    isLoaded = true,
                    baselineArtworkCoverage = 1.0f,
                )
            val unfilteredPres =
                resolveCatalogListViewPresentation(
                    activeList = mixedList,
                    collectionState = unfilteredState,
                    overrides =
                        mapOf(
                            "list:col-mix:podcast" to ViewModeOverride(mode = DisplayViewMode.LIST)
                        ),
                )
            assertEquals("list:col-mix", unfilteredPres.scopeKey)
            assertEquals(DisplayViewMode.LIST, unfilteredPres.defaultConfig.mode)
            assertEquals(unfilteredPres.defaultConfig, unfilteredPres.config)

            // Filtering by PODCAST defaults to GRID (labels off) and uses its own override scope.
            val podcastFiltered =
                unfilteredState.copy(
                    selectedKind = EntryKind.PODCAST,
                    entries = listOf(podcastEntry),
                )
            val podDefault =
                resolveCatalogListViewPresentation(mixedList, podcastFiltered, emptyMap())
            assertEquals("list:col-mix:podcast", podDefault.scopeKey)
            assertEquals(EntryKind.PODCAST, podDefault.dominantKind)
            assertEquals(DisplayViewMode.GRID, podDefault.defaultConfig.mode)
            assertFalse(podDefault.defaultConfig.showLabels)
            assertEquals(CoverAspectBucket.SQUARE, podDefault.aspectBucket)

            val podOverridden =
                resolveCatalogListViewPresentation(
                    mixedList,
                    podcastFiltered,
                    mapOf("list:col-mix:podcast" to ViewModeOverride(showLabels = true)),
                )
            assertEquals(DisplayViewMode.GRID, podOverridden.viewMode)
            assertTrue(podOverridden.config.showLabels)
            assertFalse(podOverridden.defaultConfig.showLabels)

            // Filtering by ARTIST sets dominantKind = ARTIST for circular framing in GRID.
            val artistFiltered = unfilteredState.copy(selectedKind = EntryKind.ARTIST)
            val artistPres =
                resolveCatalogListViewPresentation(mixedList, artistFiltered, emptyMap())
            assertEquals(EntryKind.ARTIST, artistPres.dominantKind)
            assertEquals(DisplayViewMode.GRID, artistPres.defaultConfig.mode)
            assertTrue(artistPres.defaultConfig.showLabels)

            // Per-(collectionId, kindFilter) baseline does NOT leak unfiltered 1.0f into MOVIE.
            val cache = mutableMapOf<Pair<String, EntryKind?>, Float>()
            val unfilteredBase =
                resolveNextBaselineArtworkCoverage(
                    prev = CatalogCollectionUiState(),
                    loadedCollectionId = "col-mix",
                    loadedStatus = ListStatusFilter.ENGAGED,
                    defaultStatus = ListStatusFilter.ENGAGED,
                    mergedEntries = listOf(podcastEntry, movieArt),
                    tierFilter = null,
                    kindFilter = null,
                    cachedByScope = cache,
                )
            assertEquals(1.0f, unfilteredBase)

            val movieBase =
                resolveNextBaselineArtworkCoverage(
                    prev = unfilteredState.copy(baselineArtworkCoverage = unfilteredBase),
                    loadedCollectionId = "col-mix",
                    loadedStatus = ListStatusFilter.ENGAGED,
                    defaultStatus = ListStatusFilter.ENGAGED,
                    mergedEntries = listOf(movieNoArt),
                    tierFilter = null,
                    kindFilter = EntryKind.MOVIE,
                    cachedByScope = cache,
                )
            assertEquals(0.0f, movieBase)
            val movieLowPres =
                resolveCatalogListViewPresentation(
                    mixedList,
                    unfilteredState.copy(
                        selectedKind = EntryKind.MOVIE,
                        entries = listOf(movieNoArt),
                        baselineArtworkCoverage = movieBase,
                    ),
                    emptyMap(),
                )
            assertEquals(DisplayViewMode.LIST, movieLowPres.defaultConfig.mode)
            assertEquals(CoverAspectBucket.PORTRAIT, movieLowPres.aspectBucket)

            // Enriching MOVIE page-1 updates baseline live to 0.5f -> GRID; empty clears cache.
            val movieUpdated =
                resolveNextBaselineArtworkCoverage(
                    prev =
                        unfilteredState.copy(
                            selectedKind = EntryKind.MOVIE,
                            baselineArtworkCoverage = movieBase,
                        ),
                    loadedCollectionId = "col-mix",
                    loadedStatus = ListStatusFilter.ENGAGED,
                    defaultStatus = ListStatusFilter.ENGAGED,
                    mergedEntries = listOf(movieNoArt, movieArt),
                    tierFilter = null,
                    kindFilter = EntryKind.MOVIE,
                    cachedByScope = cache,
                )
            assertEquals(0.5f, movieUpdated)
            val movieCleared =
                resolveNextBaselineArtworkCoverage(
                    prev =
                        unfilteredState.copy(
                            selectedKind = EntryKind.MOVIE,
                            baselineArtworkCoverage = movieUpdated,
                        ),
                    loadedCollectionId = "col-mix",
                    loadedStatus = ListStatusFilter.ENGAGED,
                    defaultStatus = ListStatusFilter.ENGAGED,
                    mergedEntries = emptyList(),
                    tierFilter = null,
                    kindFilter = EntryKind.MOVIE,
                    cachedByScope = cache,
                )
            assertNull(movieCleared)
            val clearedMovieScope = "col-mix" to EntryKind.MOVIE
            assertFalse(clearedMovieScope in cache)

            // Per-kind grid scroll key & scrollToTop resets base + kind-scoped grids.
            val kindScrollKey =
                listsDetailScrollKey(
                    ListsUiState(
                        selectedCatalogCollectionId = "col-mix",
                        activeCollection = podcastFiltered,
                    )
                )
            assertEquals("lists:col-mix:podcast", kindScrollKey)
            val holder =
                MainScrollStateHolder(
                    initialLazyPositions = mapOf("lists:col-mix" to (5 to 0)),
                    initialGridPositions =
                        mapOf("lists:col-mix" to (4 to 0), kindScrollKey to (9 to 12)),
                )
            holder.scrollToTop(AppTab.LISTS, ShellUiState(selectedCatalogCollectionId = "col-mix"))
            assertEquals(0, holder.lazyListState("lists:col-mix").firstVisibleItemIndex)
            assertEquals(0, holder.lazyGridState("lists:col-mix").firstVisibleItemIndex)
            assertEquals(0, holder.lazyGridState(kindScrollKey).firstVisibleItemIndex)
        }

    @Test
    fun `B2, B3, and I6 enrichment predicates match Rust server rules 1-to-1`() {
        // B2: media_art_attempted_at gates academic Book doc auto-enrich too.
        val attemptedAcademicBook =
            sampleEntry(
                id = "bk-doi",
                kind = EntryKind.BOOK,
                title = "TAOCP",
                thumbnailUrl = "https://cdn.example.com/taocp.jpg",
                identifiers = listOf(EntryIdentifierDto("doi", "10.1000/taocp")),
                metadataJson = """{"media_art_attempted_at":"2026-10-18T00:00:00Z"}""",
            )
        assertFalse(shouldAutoEnrichCatalogEntry(attemptedAcademicBook, hasBearerToken = true))

        // B3a: edited_hlc does NOT block ARTIST or ALBUM auto-enrich, only
        // PAPER/BOOK/MOVIE/TV/GAME.
        val editedArtist =
            sampleEntry(
                id = "art-ed",
                kind = EntryKind.ARTIST,
                title = "Miles Davis",
                metadataJson = """{"edited_hlc":"2026-10-18T00:00:00Z-0001"}""",
            )
        assertTrue(shouldAutoEnrichCatalogEntry(editedArtist, hasBearerToken = true))
        val editedAlbum =
            sampleEntry(
                id = "alb-ed",
                kind = EntryKind.ALBUM,
                title = "Kind of Blue",
                creators = listOf("Miles Davis"),
                metadataJson = """{"edited_hlc":"2026-10-18T00:00:00Z-0001"}""",
            )
        assertTrue(shouldAutoEnrichCatalogEntry(editedAlbum, hasBearerToken = true))

        // B3b: Spotify / Apple Music URL matching requires /album/ path.
        val intlSpotifyAlbum =
            sampleEntry(
                id = "alb-sp",
                kind = EntryKind.ALBUM,
                title = "",
                creators = emptyList(),
                url = "https://open.spotify.com/intl-fr/album/4LH4d3cOWNNsVw41Gqt2kv",
            )
        assertTrue(hasAlbumEnrichmentSource(intlSpotifyAlbum))
        val appleAlbum =
            intlSpotifyAlbum.copy(url = "https://music.apple.com/us/album/kind-of-blue/268443092")
        assertTrue(hasAlbumEnrichmentSource(appleAlbum))
        val appleArtistUrl =
            intlSpotifyAlbum.copy(url = "https://music.apple.com/us/artist/miles-davis/44984")
        assertFalse(hasAlbumEnrichmentSource(appleArtistUrl))

        // B3c: Artist auto-enrich checks discography_version < 2 and missing wikipedia identifier.
        val completeArtistV1 =
            sampleEntry(
                id = "art-v1",
                kind = EntryKind.ARTIST,
                title = "Björk",
                thumbnailUrl = "https://cdn.example.com/bjork.jpg",
                summary = "Icelandic singer-songwriter",
                identifiers = listOf(EntryIdentifierDto("wikipedia", "Björk")),
                metadataJson =
                    """{"discography_version":1,"discography":[{"title":"Homogenic","release_year":1997}]}""",
            )
        assertTrue(shouldAutoEnrichCatalogEntry(completeArtistV1, hasBearerToken = true))
        val completeArtistV2 =
            completeArtistV1.copy(
                metadataJson =
                    """{"discography_version":2,"discography":[{"title":"Homogenic","release_year":1997}]}"""
            )
        assertFalse(shouldAutoEnrichCatalogEntry(completeArtistV2, hasBearerToken = true))
        val completeArtistNoWiki = completeArtistV2.copy(identifiers = emptyList())
        assertTrue(shouldAutoEnrichCatalogEntry(completeArtistNoWiki, hasBearerToken = true))

        // B3d: Paper auto-enrich matches document.rs placeholder title / missing
        // creators+date/summary.
        val placeholderPdfPaper =
            sampleEntry(
                id = "pap-ph",
                kind = EntryKind.PAPER,
                title = "attention.pdf",
                creators = listOf("Vaswani"),
                releaseYear = 2017,
                summary = "Transformers",
                url = "https://arxiv.org/pdf/1706.03762.pdf",
            )
        assertTrue(shouldAutoEnrichCatalogEntry(placeholderPdfPaper, hasBearerToken = true))
        val titledPaperWithAuthors =
            placeholderPdfPaper.copy(title = "Attention Is All You Need", summary = null)
        assertFalse(shouldAutoEnrichCatalogEntry(titledPaperWithAuthors, hasBearerToken = true))
        val paperMissingAuthorsAndDate =
            titledPaperWithAuthors.copy(creators = emptyList(), releaseYear = null)
        assertTrue(shouldAutoEnrichCatalogEntry(paperMissingAuthorsAndDate, hasBearerToken = true))

        // I6: ISBN and Wikipedia validation in hasMediaArtEnrichmentSource.
        val blankTitleBook = sampleEntry(id = "bk-id", kind = EntryKind.BOOK, title = " ")
        assertFalse(
            hasMediaArtEnrichmentSource(
                blankTitleBook.copy(identifiers = listOf(EntryIdentifierDto("isbn", "not-valid")))
            )
        )
        assertTrue(
            hasMediaArtEnrichmentSource(
                blankTitleBook.copy(
                    identifiers = listOf(EntryIdentifierDto("isbn", "978-0-306-40615-7"))
                )
            )
        )
        assertFalse(
            hasMediaArtEnrichmentSource(
                blankTitleBook.copy(identifiers = listOf(EntryIdentifierDto("wikipedia", "..")))
            )
        )
        assertFalse(
            hasMediaArtEnrichmentSource(
                blankTitleBook.copy(
                    identifiers =
                        listOf(EntryIdentifierDto("wikipedia", "https://example.com/wiki/Dune"))
                )
            )
        )
        assertTrue(
            hasMediaArtEnrichmentSource(
                blankTitleBook.copy(
                    identifiers =
                        listOf(
                            EntryIdentifierDto("wikipedia", "https://en.wikipedia.org/wiki/Dune")
                        )
                )
            )
        )
    }

    @Test
    fun `B5 hasValidArtworkUrl enforces HTTPS public non-credentialed non-icon URLs`() {
        assertTrue(hasValidArtworkUrl("https://cdn.example.com/poster.jpg"))
        assertTrue(hasValidArtworkUrl("https://images.example.org/cover.webp"))

        assertFalse(hasValidArtworkUrl("http://cdn.example.com/poster.jpg"))
        assertFalse(hasValidArtworkUrl("https://user:pass@cdn.example.com/poster.jpg"))
        assertFalse(hasValidArtworkUrl("https://roche.local/cover.jpg"))
        assertFalse(hasValidArtworkUrl("https://localhost/cover.jpg"))
        assertFalse(hasValidArtworkUrl("https://127.0.0.1/cover.jpg"))
        assertFalse(hasValidArtworkUrl("https://192.168.1.10/cover.jpg"))
        assertFalse(hasValidArtworkUrl("https://100.64.0.12/cover.jpg"))
        assertFalse(hasValidArtworkUrl("https://cdn.example.com/apple-touch-icon.png"))
        assertFalse(hasValidArtworkUrl("https://cdn.example.com/safari-pinned-tab.png"))
        assertFalse(hasValidArtworkUrl("https://cdn.example.com/mstile-150x150.png"))
        assertFalse(hasValidArtworkUrl("https://cdn.example.com/%66avicon.png"))
        assertFalse(hasValidArtworkUrl("https://icons.duckduckgo.com/ip3/example.com.ico"))
        assertFalse(hasValidArtworkUrl("https://www.google.com/s2/favicons?domain=example.com"))
        assertFalse(hasValidArtworkUrl("https://t0.gstatic.com/faviconv2?client=SOCIAL"))
    }

    @Test
    fun `B8, I2, I3, and I6 cover external album prefill, artist subtitle, refresh banner copy, and want_read aspect`() {
        // B8: External album QuickLog prefill preserves thumbnailUrl, apple_music ID, and
        // release_type.
        val albumAction =
            buildQuickLogAction(
                kind = EntryKind.ALBUM,
                title = "Selected Ambient Works",
                creators = "Aphex Twin",
                yearText = "1992",
                status = ConsumptionStatus.CONSUMED,
                notes = "",
                addToWant = false,
                addToListOnly = false,
                rankAfterLog = true,
                prefillThumbnailUrl = "https://cdn.example.com/saw.jpg",
                prefillAppleMusicId = "123456789",
                prefillReleaseType = "ep",
            )
        val albumInput = buildQuickLogUpsertInput(albumAction)
        assertEquals("https://cdn.example.com/saw.jpg", albumInput.thumbnailUrl)
        assertEquals(
            listOf(EntryIdentifierDto(scheme = "apple_music", value = "123456789")),
            albumInput.identifiers,
        )
        assertEquals("ep", extractReleaseType(albumInput.metadataJson))

        val switchedBookAction =
            buildQuickLogAction(
                kind = EntryKind.BOOK,
                title = "Other",
                creators = "Author",
                yearText = "2020",
                status = ConsumptionStatus.CONSUMED,
                notes = "",
                addToWant = false,
                addToListOnly = false,
                rankAfterLog = false,
                prefillThumbnailUrl = "https://cdn.example.com/saw.jpg",
                prefillAppleMusicId = "123456789",
                prefillReleaseType = "ep",
            )
        assertTrue(switchedBookAction.identifiers.isEmpty())
        assertNull(switchedBookAction.releaseType)

        // I2: artist_subtitle extraction.
        assertEquals(
            "Australian singer-songwriter",
            extractArtistSubtitle("""{"subtitle":"Australian singer-songwriter"}"""),
        )
        assertNull(extractArtistSubtitle("""{"subtitle":"   "}"""))
        assertNull(extractArtistSubtitle("{}"))

        // I3: Refreshing vs Fetching status banner copy.
        assertEquals(
            "Refreshing artist metadata & discography…",
            catalogEnrichingStatusLabel(EntryKind.ARTIST, isManualRefresh = true),
        )
        assertEquals(
            "Fetching artist bio & discography…",
            catalogEnrichingStatusLabel(EntryKind.ARTIST, isManualRefresh = false),
        )
        assertEquals(
            "Refreshing metadata…",
            catalogEnrichingStatusLabel(EntryKind.BOOK, isManualRefresh = true),
        )
        assertEquals(
            "Fetching book cover & metadata…",
            catalogEnrichingStatusLabel(EntryKind.BOOK, isManualRefresh = false),
        )

        // I6: want:read keeps defaultMode = LIST while computing dominantKind for aspect ratio.
        val wantToRead =
            CatalogListSummary(
                collectionId = WANT_TO_READ_COLLECTION_ID,
                slug = "want:read",
                title = "Want to Read",
                isDynamic = false,
                role = CollectionRole.WANT,
                entryCount = 100,
                isPriorityScoped = true,
            )
        val wantReadPres =
            requireNotNull(
                resolveWantQueueViewPresentation(
                    queue = wantToRead,
                    kindCounts = listOf(EntryKind.ARTICLE to 82, EntryKind.BOOK to 18),
                    unfilteredArtworkCoverage = 1.0f,
                    overrides = emptyMap(),
                )
            )
        assertEquals(DisplayViewMode.LIST, wantReadPres.defaultConfig.mode)
        assertEquals(EntryKind.ARTICLE, wantReadPres.dominantKind)
        assertEquals(CoverAspectBucket.LANDSCAPE, wantReadPres.aspectBucket)
    }

    private fun sampleEntry(
        id: String,
        kind: EntryKind,
        title: String,
        creators: List<String> = listOf("Creator"),
        url: String? = "https://example.com/$id",
        releaseYear: Int? = 2020,
        summary: String? = null,
        thumbnailUrl: String? = null,
        identifiers: List<EntryIdentifierDto> = emptyList(),
        metadataJson: String = "{}",
    ): CatalogEntryItem =
        CatalogEntryItem(
            id = id,
            kind = kind,
            title = title,
            creators = creators,
            url = url,
            publishedAt = null,
            releaseYear = releaseYear,
            summary = summary,
            thumbnailUrl = thumbnailUrl,
            identifiers = identifiers,
            metadataJson = metadataJson,
        )

    private fun sampleRanked(
        id: String,
        kind: EntryKind,
        title: String,
        thumbnailUrl: String?,
    ): RankedCatalogEntry =
        RankedCatalogEntry(
            entry = sampleEntry(id = id, kind = kind, title = title, thumbnailUrl = thumbnailUrl),
            rank = 1,
            mean = 1.0,
            variance = 0.2,
            scoreOutOfTen = 8.0,
            tier = 'S',
        )
}
