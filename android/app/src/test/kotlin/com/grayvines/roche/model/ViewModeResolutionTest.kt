package com.grayvines.roche.model

import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.data.catalog.parseSingleKindFromRuleJson
import com.grayvines.roche.ui.catalog.CatalogCollectionUiState
import com.grayvines.roche.ui.catalog.buildCatalogTileContentDescription
import com.grayvines.roche.ui.catalog.buildGalleryTierSections
import com.grayvines.roche.ui.catalog.resolveCatalogListViewPresentation
import com.grayvines.roche.ui.catalog.resolveNextBaselineArtworkCoverage
import com.grayvines.roche.ui.catalog.resolveTierSectionCount
import com.grayvines.roche.ui.components.shouldAutoLoadMoreGrid
import com.grayvines.roche.ui.feeds.FeedTypeFilter
import com.grayvines.roche.ui.feeds.buildFeedGridMetaText
import com.grayvines.roche.ui.inbox.buildInboxGridMetaText
import com.grayvines.roche.ui.inbox.resolveInboxCoverThumbnailUrls
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ViewModeResolutionTest {

    @Test
    fun `hasValidArtworkUrl requires HTTPS non-thumbnail artwork URLs`() {
        assertTrue(hasValidArtworkUrl("https://cdn.example.com/cover.jpg"))
        assertTrue(hasValidArtworkUrl("  https://images.example.org/poster.webp  "))
        assertFalse(hasValidArtworkUrl(null))
        assertFalse(hasValidArtworkUrl(""))
        assertFalse(hasValidArtworkUrl("   "))
        assertFalse(hasValidArtworkUrl("http://cdn.example.com/cover.jpg"))
        assertFalse(hasValidArtworkUrl("/relative/cover.jpg"))
        assertFalse(hasValidArtworkUrl("https://cdn.example.com/logo.svg"))
        assertFalse(hasValidArtworkUrl("https://cdn.example.com/favicon.ico"))
        assertFalse(hasValidArtworkUrl("https://cdn.example.com/favicon-32x32.png"))
        assertFalse(hasValidArtworkUrl("https://icons.duckduckgo.com/ip3/example.com.ico"))
    }

    @Test
    fun `catalog default view configs match Android product spec by dominant kind and artwork coverage`() {
        assertEquals(
            ViewModeConfig(DisplayViewMode.GRID, showLabels = true),
            resolveCatalogDefaultViewConfig(EntryKind.ALBUM, 0f),
        )
        assertEquals(
            ViewModeConfig(DisplayViewMode.GRID, showLabels = false),
            resolveCatalogDefaultViewConfig(EntryKind.PODCAST, 0f),
        )
        assertEquals(
            ViewModeConfig(DisplayViewMode.GRID, showLabels = true),
            resolveCatalogDefaultViewConfig(EntryKind.ARTIST, 0f),
        )
        assertEquals(
            ViewModeConfig(DisplayViewMode.GRID, showLabels = true),
            resolveCatalogDefaultViewConfig(EntryKind.CHANNEL, 0f),
        )
        assertEquals(
            ViewModeConfig(DisplayViewMode.GRID, showLabels = true),
            resolveCatalogDefaultViewConfig(EntryKind.VIDEO, 0f),
        )

        listOf(EntryKind.MOVIE, EntryKind.TV, EntryKind.BOOK, EntryKind.GAME).forEach { kind ->
            assertEquals(
                ViewModeConfig(DisplayViewMode.GRID, showLabels = true),
                resolveCatalogDefaultViewConfig(kind, 0.50f),
                "$kind @ 50%",
            )
            assertEquals(
                ViewModeConfig(DisplayViewMode.GRID, showLabels = true),
                resolveCatalogDefaultViewConfig(kind, 0.85f),
                "$kind @ 85%",
            )
            assertEquals(
                ViewModeConfig(DisplayViewMode.LIST, showLabels = true),
                resolveCatalogDefaultViewConfig(kind, 0.49f),
                "$kind @ 49%",
            )
            assertEquals(
                ViewModeConfig(DisplayViewMode.LIST, showLabels = true),
                resolveCatalogDefaultViewConfig(kind, 0.0f),
                "$kind @ 0%",
            )
        }

        listOf(
                EntryKind.SONG,
                EntryKind.PODCAST_EPISODE,
                EntryKind.ARTICLE,
                EntryKind.PAPER,
                EntryKind.PUBLICATION,
                EntryKind.COLLECTION,
                null,
            )
            .forEach { kind ->
                assertEquals(
                    ViewModeConfig(DisplayViewMode.LIST, showLabels = true),
                    resolveCatalogDefaultViewConfig(kind, 1.0f),
                    "$kind",
                )
            }
    }

    @Test
    fun `dominant kind uses singleRuleKind on dynamic lists and 80 percent rule before slug on manual lists`() {
        assertEquals(EntryKind.PODCAST, parseSingleKindFromRuleJson("""{"kind":"podcast"}"""))
        assertEquals(EntryKind.MOVIE, parseSingleKindFromRuleJson("""{"kinds":["movie"]}"""))
        assertNull(parseSingleKindFromRuleJson("""{"kinds":["movie","tv"]}"""))
        assertNull(parseSingleKindFromRuleJson(null))

        assertEquals(
            EntryKind.PODCAST,
            resolveCatalogDominantKind(
                slug = "custom_slug",
                title = "Shows",
                isDynamic = true,
                kindCounts = emptyList(),
                singleRuleKind = EntryKind.PODCAST,
            ),
        )
        assertNull(
            resolveCatalogDominantKind(
                slug = "movies",
                title = "Movies",
                isDynamic = false,
                kindCounts = listOf(EntryKind.MOVIE to 79, EntryKind.BOOK to 21),
            )
        )
        assertEquals(
            EntryKind.MOVIE,
            resolveCatalogDominantKind(
                slug = "movies",
                title = "Movies",
                isDynamic = false,
                kindCounts = listOf(EntryKind.MOVIE to 80, EntryKind.BOOK to 20),
            ),
        )
        assertEquals(
            EntryKind.ALBUM,
            resolveCatalogDominantKind(
                slug = "1001_albums",
                title = "1001 Albums",
                isDynamic = false,
                kindCounts = listOf(EntryKind.ALBUM to 4, EntryKind.SONG to 1),
            ),
        )
        assertEquals(
            EntryKind.BOOK,
            resolveCatalogDominantKind(
                slug = "want:read_books",
                title = "Books",
                isDynamic = false,
                kindCounts = emptyList(),
            ),
        )
    }

    @Test
    fun `baseline coverage ignores empty ENGAGED, upgrades on ALL with posters, and persists across filters`() {
        val list =
            CatalogListSummary(
                collectionId = "col-films",
                slug = "movies",
                title = "Movies",
                isDynamic = true,
                role = CollectionRole.LIST,
                entryCount = 2,
                isPriorityScoped = false,
                singleRuleKind = EntryKind.MOVIE,
            )
        val movieWithArt =
            sampleRankedEntry(
                id = "m1",
                kind = EntryKind.MOVIE,
                title = "Stalker",
                creator = "Andrei Tarkovsky",
                year = 1979,
                rank = 1,
                tier = 'S',
                thumbnailUrl = "https://cdn.example.com/stalker.jpg",
            )
        val movieNoArt =
            sampleRankedEntry(
                id = "m2",
                kind = EntryKind.MOVIE,
                title = "Solaris",
                creator = "Andrei Tarkovsky",
                year = 1972,
                rank = 2,
                tier = 'A',
                thumbnailUrl = null,
            )

        val emptyEngagedCoverage =
            resolveNextBaselineArtworkCoverage(
                prev = CatalogCollectionUiState(),
                loadedCollectionId = list.collectionId,
                loadedStatus = ListStatusFilter.ENGAGED,
                defaultStatus = ListStatusFilter.ENGAGED,
                mergedEntries = emptyList(),
                tierFilter = null,
                kindFilter = null,
            )
        assertNull(emptyEngagedCoverage)

        val emptyEngagedState =
            CatalogCollectionUiState(
                collectionId = list.collectionId,
                entries = emptyList(),
                selectedStatus = ListStatusFilter.ENGAGED,
                defaultStatus = ListStatusFilter.ENGAGED,
                isLoaded = true,
                baselineArtworkCoverage = emptyEngagedCoverage,
            )
        assertEquals(
            DisplayViewMode.LIST,
            resolveCatalogListViewPresentation(list, emptyEngagedState, emptyMap()).viewMode,
        )

        val allCoverage =
            resolveNextBaselineArtworkCoverage(
                prev = emptyEngagedState,
                loadedCollectionId = list.collectionId,
                loadedStatus = ListStatusFilter.ALL,
                defaultStatus = ListStatusFilter.ENGAGED,
                mergedEntries = listOf(movieWithArt, movieNoArt),
                tierFilter = null,
                kindFilter = null,
            )
        assertEquals(0.5f, allCoverage)

        val allState =
            emptyEngagedState.copy(
                entries = listOf(movieWithArt, movieNoArt),
                selectedStatus = ListStatusFilter.ALL,
                kindCounts = listOf(EntryKind.MOVIE to 2),
                baselineArtworkCoverage = allCoverage,
            )
        val allPresentation = resolveCatalogListViewPresentation(list, allState, emptyMap())
        assertEquals(DisplayViewMode.GRID, allPresentation.defaultConfig.mode)
        assertEquals(DisplayViewMode.GRID, allPresentation.viewMode)
        assertTrue(allPresentation.showLabels)
        assertFalse(allPresentation.hasOverride)

        val tierFilteredCoverage =
            resolveNextBaselineArtworkCoverage(
                prev = allState,
                loadedCollectionId = list.collectionId,
                loadedStatus = ListStatusFilter.ALL,
                defaultStatus = ListStatusFilter.ENGAGED,
                mergedEntries = listOf(movieNoArt),
                tierFilter = 'A',
                kindFilter = null,
            )
        assertEquals(0.5f, tierFilteredCoverage)

        val page2AppendedCoverage =
            resolveNextBaselineArtworkCoverage(
                prev = allState.copy(selectedStatus = ListStatusFilter.ENGAGED),
                loadedCollectionId = list.collectionId,
                loadedStatus = ListStatusFilter.ENGAGED,
                defaultStatus = ListStatusFilter.ENGAGED,
                mergedEntries =
                    listOf(
                        movieWithArt,
                        movieNoArt,
                        movieNoArt.copy(entry = movieNoArt.entry.copy(id = "m3")),
                    ),
                tierFilter = null,
                kindFilter = null,
                isAppend = true,
            )
        assertEquals(0.5f, page2AppendedCoverage)

        val startedNoArtCoverage =
            resolveNextBaselineArtworkCoverage(
                prev =
                    allState.copy(
                        selectedStatus = ListStatusFilter.ENGAGED,
                        baselineArtworkCoverage = 1.0f,
                    ),
                loadedCollectionId = list.collectionId,
                loadedStatus = ListStatusFilter.STARTED,
                defaultStatus = ListStatusFilter.ENGAGED,
                mergedEntries = listOf(movieNoArt),
                tierFilter = null,
                kindFilter = null,
            )
        assertEquals(1.0f, startedNoArtCoverage)
        val startedEmptyCoverage =
            resolveNextBaselineArtworkCoverage(
                prev =
                    allState.copy(
                        selectedStatus = ListStatusFilter.ENGAGED,
                        baselineArtworkCoverage = 1.0f,
                    ),
                loadedCollectionId = list.collectionId,
                loadedStatus = ListStatusFilter.STARTED,
                defaultStatus = ListStatusFilter.ENGAGED,
                mergedEntries = emptyList(),
                tierFilter = null,
                kindFilter = null,
            )
        assertEquals(1.0f, startedEmptyCoverage)

        val overridden =
            resolveCatalogListViewPresentation(
                activeList = list,
                collectionState = allState,
                overrides =
                    mapOf(
                        listViewModeScopeKey(list.collectionId) to
                            ViewModeOverride(showLabels = false, columns = 5)
                    ),
            )
        assertEquals(DisplayViewMode.GRID, overridden.viewMode)
        assertFalse(overridden.showLabels)
        assertEquals(5, overridden.config.columns)
        assertTrue(overridden.hasOverride)
    }

    @Test
    fun `aspect bucket, adaptive width defaults including 590dp, and explicit 1 to 8 column overrides work`() {
        assertEquals(CoverAspectBucket.PORTRAIT, aspectBucketForKind(EntryKind.MOVIE))
        assertEquals(CoverAspectBucket.PORTRAIT, aspectBucketForKind(EntryKind.BOOK))
        assertEquals(CoverAspectBucket.LANDSCAPE, aspectBucketForKind(EntryKind.VIDEO))
        assertEquals(CoverAspectBucket.LANDSCAPE, aspectBucketForKind(EntryKind.ARTICLE))
        assertEquals(CoverAspectBucket.SQUARE, aspectBucketForKind(EntryKind.ALBUM))
        assertEquals(CoverAspectBucket.SQUARE, aspectBucketForKind(EntryKind.PODCAST))
        assertEquals(CoverAspectBucket.SQUARE, aspectBucketForKind(EntryKind.PAPER))

        assertEquals(
            CoverAspectBucket.PORTRAIT,
            resolveCatalogAspectBucket(
                kindCounts = listOf(EntryKind.MOVIE to 82, EntryKind.ALBUM to 18),
                dominantKind = EntryKind.MOVIE,
            ),
        )
        assertEquals(
            CoverAspectBucket.PORTRAIT,
            resolveCatalogAspectBucket(
                kindCounts =
                    listOf(EntryKind.MOVIE to 10, EntryKind.BOOK to 7, EntryKind.ALBUM to 3),
                dominantKind = null,
            ),
        )
        assertEquals(
            CoverAspectBucket.SQUARE,
            resolveCatalogAspectBucket(
                kindCounts =
                    listOf(EntryKind.MOVIE to 10, EntryKind.BOOK to 6, EntryKind.ALBUM to 4),
                dominantKind = null,
            ),
        )

        assertEquals(
            CoverAspectBucket.LANDSCAPE,
            resolveInboxAspectBucket(FeedType.YOUTUBE, InboxFormatFilter.ALL),
        )
        assertEquals(
            CoverAspectBucket.LANDSCAPE,
            resolveInboxAspectBucket(null, InboxFormatFilter.VIDEOS),
        )
        assertEquals(
            CoverAspectBucket.SQUARE,
            resolveInboxAspectBucket(FeedType.PODCAST, InboxFormatFilter.ALL),
        )
        assertEquals(
            CoverAspectBucket.SQUARE,
            resolveInboxAspectBucket(FeedType.ARXIV, InboxFormatFilter.ALL),
        )
        assertEquals(
            CoverAspectBucket.LANDSCAPE,
            resolveInboxAspectBucket(FeedType.RSS, InboxFormatFilter.ALL),
        )

        // Responsive defaults across 360dp/390dp phones, 590dp wide phone, and 700dp tablet.
        val labeled = ViewModeConfig(DisplayViewMode.GRID, showLabels = true)
        val wall = ViewModeConfig(DisplayViewMode.GRID, showLabels = false)
        assertEquals(2, resolveGridColumnCount(360, labeled, CoverAspectBucket.LANDSCAPE))
        assertEquals(2, resolveGridColumnCount(390, labeled, CoverAspectBucket.LANDSCAPE))
        assertEquals(2, resolveGridColumnCount(390, labeled, CoverAspectBucket.SQUARE))
        assertEquals(3, resolveGridColumnCount(390, wall, CoverAspectBucket.SQUARE))
        assertEquals(2, resolveGridColumnCount(390, wall, CoverAspectBucket.LANDSCAPE))
        assertEquals(3, resolveGridColumnCount(590, labeled, CoverAspectBucket.SQUARE))
        assertEquals(3, resolveGridColumnCount(590, labeled, CoverAspectBucket.LANDSCAPE))
        assertEquals(4, resolveGridColumnCount(590, wall, CoverAspectBucket.SQUARE))
        assertEquals(3, resolveGridColumnCount(590, wall, CoverAspectBucket.LANDSCAPE))
        assertEquals(4, resolveGridColumnCount(700, labeled, CoverAspectBucket.PORTRAIT))

        // Explicit per-view columns override width defaults and clamp cleanly to 1..8.
        assertEquals(
            1,
            resolveGridColumnCount(590, labeled.copy(columns = 1), CoverAspectBucket.LANDSCAPE),
        )
        assertEquals(
            6,
            resolveGridColumnCount(590, wall.copy(columns = 6), CoverAspectBucket.SQUARE),
        )
        assertEquals(
            8,
            resolveGridColumnCount(590, wall.copy(columns = 8), CoverAspectBucket.SQUARE),
        )
        assertEquals(
            8,
            resolveGridColumnCount(590, wall.copy(columns = 20), CoverAspectBucket.SQUARE),
        )
        assertEquals(
            1,
            resolveGridColumnCount(590, labeled.copy(columns = 0), CoverAspectBucket.SQUARE),
        )
    }

    @Test
    fun `feeds defaults, scope keys, asset awareness, and meta text work cleanly`() {
        assertEquals(
            ViewModeConfig(DisplayViewMode.LIST, showLabels = true),
            resolveFeedsDefaultViewConfig(FeedTypeFilter.ALL.toFeedTypeOrNull()),
        )
        assertEquals(
            ViewModeConfig(DisplayViewMode.LIST, showLabels = true),
            resolveFeedsDefaultViewConfig(FeedTypeFilter.RSS.toFeedTypeOrNull()),
        )
        assertEquals(
            ViewModeConfig(DisplayViewMode.LIST, showLabels = true),
            resolveFeedsDefaultViewConfig(FeedTypeFilter.ARXIV.toFeedTypeOrNull()),
        )
        assertEquals(
            ViewModeConfig(DisplayViewMode.GRID, showLabels = false),
            resolveFeedsDefaultViewConfig(FeedTypeFilter.PODCAST.toFeedTypeOrNull()),
        )
        assertEquals(
            ViewModeConfig(DisplayViewMode.GRID, showLabels = true),
            resolveFeedsDefaultViewConfig(FeedTypeFilter.YOUTUBE.toFeedTypeOrNull()),
        )

        assertEquals("feeds:all", feedsViewModeScopeKey(null))
        assertEquals("feeds:podcast", feedsViewModeScopeKey(FeedType.PODCAST))
        assertEquals("feeds:youtube", feedsViewModeScopeKey(FeedType.YOUTUBE))

        val rssFeed = sampleFeed("f1", FeedType.RSS, "https://blog.example.com/cover.jpg")
        val arxivFeed = sampleFeed("f2", FeedType.ARXIV, "https://arxiv.org/logo.png")
        val podcastFavicon =
            sampleFeed("f3", FeedType.PODCAST, "https://pod.example.com/favicon.ico")
        val podcastSvg = sampleFeed("f4", FeedType.PODCAST, "https://pod.example.com/logo.svg")
        val podcastCover =
            sampleFeed("f5", FeedType.PODCAST, "https://cdn.example.com/art-1000.jpg")
        val ytAvatar =
            sampleFeed("f6", FeedType.YOUTUBE, "https://yt3.googleusercontent.com/avatar=s800")

        assertNull(resolveFeedFullCoverUrl(rssFeed))
        assertNull(resolveFeedFullCoverUrl(arxivFeed))
        assertNull(resolveFeedFullCoverUrl(podcastFavicon))
        assertNull(resolveFeedFullCoverUrl(podcastSvg))
        assertEquals("https://cdn.example.com/art-1000.jpg", resolveFeedFullCoverUrl(podcastCover))
        assertEquals(
            "https://yt3.googleusercontent.com/avatar=s800",
            resolveFeedFullCoverUrl(ytAvatar),
        )

        val activeFeed =
            podcastCover.copy(title = "Hardcore History", unreadCount = 2, entryCount = 15)
        assertEquals("2 new · 15 items", buildFeedGridMetaText(activeFeed, isArchived = false))
        assertEquals(
            "Paused · 2 new · 15 items",
            buildFeedGridMetaText(activeFeed, isArchived = true),
        )
        assertEquals(
            "Podcast: Hardcore History, 2 new, Refreshing",
            buildFeedTileContentDescription(activeFeed, isRefreshing = true),
        )
    }

    @Test
    fun `inbox view mode defaults, podcast cover fallback, captions, and TalkBack labels stay accurate`() {
        assertEquals("inbox:all", resolveInboxViewModeScopeKey(null, InboxFormatFilter.ALL))
        assertEquals(
            "inbox:kind:podcast",
            resolveInboxViewModeScopeKey(null, InboxFormatFilter.PODCASTS),
        )
        assertEquals(
            "inbox:kind:article",
            resolveInboxViewModeScopeKey(null, InboxFormatFilter.ARTICLES),
        )
        assertEquals(
            "inbox:kind:paper",
            resolveInboxViewModeScopeKey(null, InboxFormatFilter.PAPERS),
        )
        assertEquals(
            "inbox:kind:audio",
            resolveInboxViewModeScopeKey(null, InboxFormatFilter.AUDIO),
        )
        assertEquals(
            INBOX_VIDEO_VIEW_MODE_SCOPE_KEY,
            resolveInboxViewModeScopeKey(null, InboxFormatFilter.VIDEOS),
        )
        assertEquals(
            "inbox:tag:rust",
            resolveInboxViewModeScopeKey(null, InboxFormatFilter.ALL, selectedTag = "Rust"),
        )
        assertEquals(
            "inbox:feed:feed-yt",
            resolveInboxViewModeScopeKey("feed-yt", InboxFormatFilter.ALL),
        )
        assertEquals(
            ViewModeConfig(DisplayViewMode.LIST, showLabels = true),
            resolveInboxDefaultViewConfig(null, InboxFormatFilter.ALL),
        )
        assertEquals(
            ViewModeConfig(DisplayViewMode.GRID, showLabels = true),
            resolveInboxDefaultViewConfig(null, InboxFormatFilter.VIDEOS),
        )
        assertEquals(
            ViewModeConfig(DisplayViewMode.GRID, showLabels = true),
            resolveInboxDefaultViewConfig(FeedType.YOUTUBE, InboxFormatFilter.ALL),
        )
        assertEquals(
            ViewModeConfig(DisplayViewMode.LIST, showLabels = true),
            resolveInboxDefaultViewConfig(FeedType.PODCAST, InboxFormatFilter.ALL),
        )

        val episodeWithBoth =
            sampleInboxEntry(
                id = "ep-1",
                contentType = ContentType.AUDIO,
                entryKind = EntryKind.PODCAST_EPISODE,
                thumbnailUrl = "https://cdn.example.com/ep1.jpg",
                feedThumbnailUrl = "https://cdn.example.com/show.jpg",
                isFavorite = true,
                isCachedOffline = true,
                duration = "42:10",
            )
        assertEquals(
            "https://cdn.example.com/ep1.jpg" to "https://cdn.example.com/show.jpg",
            resolveInboxCoverThumbnailUrls(episodeWithBoth),
        )
        val episodeShowOnly = episodeWithBoth.copy(thumbnailUrl = null)
        assertEquals(
            "https://cdn.example.com/show.jpg" to null,
            resolveInboxCoverThumbnailUrls(episodeShowOnly),
        )
        assertEquals(
            null to null,
            resolveInboxCoverThumbnailUrls(
                episodeShowOnly.copy(feedThumbnailUrl = "https://cdn.example.com/favicon-32x32.png")
            ),
        )
        assertEquals(
            null to null,
            resolveInboxCoverThumbnailUrls(
                episodeShowOnly.copy(
                    feedThumbnailUrl = "https://icons.duckduckgo.com/ip3/example.com.ico"
                )
            ),
        )
        assertEquals(
            null to null,
            resolveInboxCoverThumbnailUrls(
                episodeShowOnly.copy(
                    feedThumbnailUrl = "https://www.google.com/s2/favicons?domain=example.com"
                )
            ),
        )

        val desc =
            buildInboxTileContentDescription(
                entry = episodeWithBoth,
                includeFeedTitle = true,
                isPlayingAudio = true,
            )
        assertTrue(desc.startsWith("Now playing, Async Rust"))
        assertTrue("Oxide and Friends" in desc)
        assertTrue("42:10" in desc)
        assertTrue("Starred" in desc)
        assertTrue("Offline" in desc)

        val finishedMeta =
            buildInboxGridMetaText(episodeWithBoth.copy(isFinished = true), showChannelName = true)
        assertTrue(finishedMeta.startsWith("Oxide and Friends · "))
        assertTrue(finishedMeta.endsWith("· ✓"))
        val scopedMeta = buildInboxGridMetaText(episodeWithBoth, showChannelName = false)
        assertFalse("Oxide and Friends" in scopedMeta)
    }

    @Test
    fun `tier section grouping respects isUnranked guard, paginated counts, and TalkBack formatting`() {
        val sItem =
            sampleRankedEntry(
                "a1",
                EntryKind.ALBUM,
                "Kind of Blue",
                "Miles Davis",
                1959,
                3,
                'S',
                null,
            )
        val bItem =
            sampleRankedEntry(
                "a2",
                EntryKind.ALBUM,
                "Bitches Brew",
                "Miles Davis",
                1970,
                9,
                'B',
                null,
            )
        val unrankedWithStaleTier =
            sampleRankedEntry(
                id = "a3",
                kind = EntryKind.ALBUM,
                title = "In a Silent Way",
                creator = "Miles Davis",
                year = 1969,
                rank = 0,
                tier = 'A',
                thumbnailUrl = null,
                isUnranked = true,
            )

        val sections = buildGalleryTierSections(listOf(bItem, unrankedWithStaleTier, sItem))
        assertEquals(listOf('S', 'B', null), sections.map { it.tier })
        assertEquals(listOf("a1"), sections[0].items.map { it.entry.id })
        assertEquals(listOf("a2"), sections[1].items.map { it.entry.id })
        assertEquals(listOf("a3"), sections[2].items.map { it.entry.id })

        val paginatedState =
            CatalogCollectionUiState(
                collectionId = "col-albums",
                tierCounts = mapOf('S' to 14, 'B' to 22),
                selectedKind = null,
            )
        assertEquals(14, resolveTierSectionCount(sections[0], paginatedState))
        assertEquals(1, resolveTierSectionCount(sections[2], paginatedState))
        assertEquals(
            1,
            resolveTierSectionCount(
                sections[0],
                paginatedState.copy(selectedKind = EntryKind.ALBUM),
            ),
        )

        assertEquals(
            "#3, S tier, Kind of Blue, Miles Davis, 1959",
            buildCatalogTileContentDescription(sItem, showQualityMeta = true),
        )
        assertEquals(
            "In a Silent Way, Miles Davis, 1969",
            buildCatalogTileContentDescription(unrankedWithStaleTier, showQualityMeta = true),
        )
    }

    @Test
    fun `override mutation helpers update mode, labels, and columns and clear back to null on defaults`() {
        val defaultAlbum = ViewModeConfig(DisplayViewMode.GRID, showLabels = true)

        assertNull(null.withUpdatedMode(DisplayViewMode.GRID, defaultAlbum))

        val hiddenLabels = null.withUpdatedShowLabels(false, defaultAlbum)
        assertEquals(ViewModeOverride(showLabels = false), hiddenLabels)

        val withCols =
            hiddenLabels.withUpdatedColumns(
                columns = 6,
                defaultConfig = defaultAlbum,
                defaultColumns = 4,
            )
        assertEquals(ViewModeOverride(showLabels = false, columns = 6), withCols)

        // Stepping back to default columns clears only columns, keeping showLabels.
        val backToAutoCols =
            withCols.withUpdatedColumns(
                columns = 4,
                defaultConfig = defaultAlbum,
                defaultColumns = 4,
            )
        assertEquals(ViewModeOverride(showLabels = false), backToAutoCols)

        // Returning labels to default clears the entire override.
        assertNull(backToAutoCols.withUpdatedShowLabels(true, defaultAlbum))

        // Switching to List keeps grid column/label prefs intact.
        val listMode = withCols.withUpdatedMode(DisplayViewMode.LIST, defaultAlbum)
        assertEquals(
            ViewModeOverride(mode = DisplayViewMode.LIST, showLabels = false, columns = 6),
            listMode,
        )
        assertEquals(withCols, listMode.withUpdatedMode(DisplayViewMode.GRID, defaultAlbum))
    }

    @Test
    fun `shouldAutoLoadMoreGrid triggers only near bottom when more items remain`() {
        assertFalse(
            shouldAutoLoadMoreGrid(
                lastVisibleIndex = -1,
                totalItemsCount = 20,
                hasMore = true,
                isLoadingMore = false,
            )
        )
        assertFalse(
            shouldAutoLoadMoreGrid(
                lastVisibleIndex = 15,
                totalItemsCount = 0,
                hasMore = true,
                isLoadingMore = false,
            )
        )
        assertFalse(
            shouldAutoLoadMoreGrid(
                lastVisibleIndex = 19,
                totalItemsCount = 20,
                hasMore = false,
                isLoadingMore = false,
            )
        )
        assertFalse(
            shouldAutoLoadMoreGrid(
                lastVisibleIndex = 19,
                totalItemsCount = 20,
                hasMore = true,
                isLoadingMore = true,
            )
        )
        assertFalse(
            shouldAutoLoadMoreGrid(
                lastVisibleIndex = 10,
                totalItemsCount = 20,
                hasMore = true,
                isLoadingMore = false,
                prefetchThreshold = 8,
            )
        )
        assertTrue(
            shouldAutoLoadMoreGrid(
                lastVisibleIndex = 11,
                totalItemsCount = 20,
                hasMore = true,
                isLoadingMore = false,
                prefetchThreshold = 8,
            )
        )
        assertTrue(
            shouldAutoLoadMoreGrid(
                lastVisibleIndex = 19,
                totalItemsCount = 20,
                hasMore = true,
                isLoadingMore = false,
                prefetchThreshold = 8,
            )
        )
    }

    private fun sampleRankedEntry(
        id: String,
        kind: EntryKind,
        title: String,
        creator: String,
        year: Int,
        rank: Int,
        tier: Char?,
        thumbnailUrl: String?,
        isUnranked: Boolean = false,
    ): RankedCatalogEntry =
        RankedCatalogEntry(
            entry =
                CatalogEntryItem(
                    id = id,
                    kind = kind,
                    title = title,
                    creators = listOf(creator),
                    url = null,
                    publishedAt = null,
                    releaseYear = year,
                    summary = null,
                    thumbnailUrl = thumbnailUrl,
                    identifiers = emptyList(),
                ),
            rank = rank,
            mean = 1.0,
            variance = 0.2,
            scoreOutOfTen = 8.5,
            tier = tier,
            isUnranked = isUnranked,
        )

    private fun sampleFeed(id: String, feedType: FeedType, thumbnailUrl: String?): FeedItem =
        FeedItem(
            id = id,
            title = "Sample $id",
            url = "https://example.com/$id.xml",
            siteUrl = "https://example.com",
            feedType = feedType,
            unreadCount = 0,
            thumbnailUrl = thumbnailUrl,
        )

    private fun sampleInboxEntry(
        id: String,
        contentType: ContentType,
        entryKind: EntryKind,
        thumbnailUrl: String?,
        feedThumbnailUrl: String?,
        isFavorite: Boolean = false,
        isCachedOffline: Boolean = false,
        duration: String? = null,
    ): InboxEntry =
        InboxEntry(
            id = id,
            feedId = "feed-pod",
            feedTitle = "Oxide and Friends",
            title = "Async Rust",
            url = "https://oxide.computer/podcasts/$id",
            author = "Bryan Cantrill",
            summary = null,
            contentText = null,
            contentHtml = null,
            contentType = contentType,
            status = ItemStatus.UNREAD,
            isFavorite = isFavorite,
            isCachedOffline = isCachedOffline,
            publishedAt = "2026-12-01T12:00:00Z",
            createdAt = "2026-12-01T12:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = duration,
            tags = emptyList(),
            thumbnailUrl = thumbnailUrl,
            audioUrl = "https://cdn.oxide.computer/$id.mp3",
            entryKind = entryKind,
            feedThumbnailUrl = feedThumbnailUrl,
        )
}
