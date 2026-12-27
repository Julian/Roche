package com.grayvines.roche.model

import androidx.compose.ui.graphics.Color
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogListSummary
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.data.catalog.DiaryKindFilter
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.ui.catalog.CatalogCollectionUiState
import com.grayvines.roche.ui.catalog.CatalogEntryContextTarget
import com.grayvines.roche.ui.catalog.buildEntryContextState
import com.grayvines.roche.ui.catalog.buildLibraryContextActions
import com.grayvines.roche.ui.catalog.buildListContextActions
import com.grayvines.roche.ui.catalog.buildPrimaryContextActions
import com.grayvines.roche.ui.catalog.buildRemoveContextActions
import com.grayvines.roche.ui.catalog.canRefreshCatalogMetadata
import com.grayvines.roche.ui.catalog.catalogEnrichingStatusLabel
import com.grayvines.roche.ui.catalog.resolveNextStarredBaselineCoverageCore
import com.grayvines.roche.ui.catalog.shouldAutoEnrichCatalogEntry
import com.grayvines.roche.ui.diary.buildDiarySleeveKicker
import com.grayvines.roche.ui.diary.buildDiaryTileContentDescription
import com.grayvines.roche.ui.diary.diaryViewScopeKey as diaryFilterScopeKey
import com.grayvines.roche.ui.diary.groupDiaryEntriesByMonth
import com.grayvines.roche.ui.diary.resolveDiaryViewPresentation
import com.grayvines.roche.ui.queue.StarredDisplayRow
import com.grayvines.roche.ui.queue.StarredFilterChipSpec
import com.grayvines.roche.ui.queue.StarredFilterTab
import com.grayvines.roche.ui.queue.buildStarredCatalogTileContentDescription
import com.grayvines.roche.ui.queue.buildStarredReaderTileContentDescription
import com.grayvines.roche.ui.queue.buildWantQueueTileContentDescription
import com.grayvines.roche.ui.queue.computeStarredPageOneBaseline
import com.grayvines.roche.ui.queue.computeStarredRowsArtworkCoverage
import com.grayvines.roche.ui.queue.defaultWantQueueViewConfig as wantQueueConfigForSummary
import com.grayvines.roche.ui.queue.hasStarredRowValidArtwork
import com.grayvines.roche.ui.queue.resolveStarredViewPresentation
import com.grayvines.roche.ui.queue.resolveWantQueueTileDuration
import com.grayvines.roche.ui.queue.resolveWantQueueViewPresentation
import com.grayvines.roche.ui.shell.MainScrollStateHolder
import com.grayvines.roche.ui.shell.ModalUiState
import com.grayvines.roche.ui.shell.ShellUiState
import com.grayvines.roche.ui.shell.diaryGridScrollKey
import com.grayvines.roche.ui.shell.starredGridScrollKey
import com.grayvines.roche.ui.shell.wantQueueGridScrollKey
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class Phase3ViewModeTest {

    @Test
    fun `starred scope keys, dominant kind, and default view modes match Android rules`() {
        assertEquals("starred:all", starredViewScopeKey("all"))
        assertEquals("starred:kind_album", starredViewScopeKey("kind_album"))
        assertEquals("starred:all", starredViewScopeKey("   "))

        assertEquals(
            EntryKind.ALBUM,
            resolveStarredDominantKind(sqlKinds = listOf(EntryKind.ALBUM), entries = emptyList()),
        )
        assertEquals(
            EntryKind.PODCAST,
            resolveStarredDominantKind(sqlKinds = listOf(EntryKind.PODCAST), entries = emptyList()),
        )
        assertNull(
            resolveStarredDominantKind(
                sqlKinds = emptyList(),
                entries = listOf(EntryKind.ARTICLE, EntryKind.BOOK, EntryKind.ALBUM),
            )
        )
        assertEquals(
            EntryKind.ALBUM,
            resolveStarredDominantKind(
                sqlKinds = emptyList(),
                entries =
                    listOf(
                        EntryKind.ALBUM,
                        EntryKind.ALBUM,
                        EntryKind.ALBUM,
                        EntryKind.ALBUM,
                        EntryKind.BOOK,
                    ),
            ),
        )
        assertNull(
            resolveStarredDominantKind(
                sqlKinds = emptyList(),
                entries =
                    listOf(
                        EntryKind.ALBUM,
                        EntryKind.ALBUM,
                        EntryKind.ALBUM,
                        EntryKind.BOOK,
                        EntryKind.BOOK,
                    ),
            )
        )

        assertEquals(
            ViewModeConfig(DisplayViewMode.LIST, showLabels = true),
            defaultStarredViewConfig(null, 1.0f),
        )
        assertEquals(
            ViewModeConfig(DisplayViewMode.GRID, showLabels = true),
            defaultStarredViewConfig(EntryKind.ALBUM, 0.0f),
        )
        assertEquals(
            ViewModeConfig(DisplayViewMode.GRID, showLabels = false),
            defaultStarredViewConfig(EntryKind.PODCAST, 0.0f),
        )
        assertEquals(
            ViewModeConfig(DisplayViewMode.GRID, showLabels = true),
            defaultStarredViewConfig(EntryKind.ARTIST, 0.0f),
        )
        assertEquals(
            ViewModeConfig(DisplayViewMode.GRID, showLabels = true),
            defaultStarredViewConfig(EntryKind.VIDEO, 0.0f),
        )
        assertEquals(
            ViewModeConfig(DisplayViewMode.GRID, showLabels = true),
            defaultStarredViewConfig(EntryKind.MOVIE, 0.50f),
        )
        assertEquals(
            ViewModeConfig(DisplayViewMode.LIST, showLabels = true),
            defaultStarredViewConfig(EntryKind.MOVIE, 0.49f),
        )
        assertEquals(
            ViewModeConfig(DisplayViewMode.LIST, showLabels = true),
            defaultStarredViewConfig(EntryKind.PODCAST_EPISODE, 1.0f),
        )
    }

    @Test
    fun `resolveStarredViewPresentation handles chips, podcast shows vs episodes, movies guard, and overrides`() {
        val allChip =
            StarredFilterChipSpec(
                key = StarredFilterTab.ALL.key,
                label = "All",
                emptyPluralLabel = "items",
                testTag = StarredFilterTab.ALL.testTag,
                sqlKinds = emptySet(),
                fixedTab = StarredFilterTab.ALL,
            )
        val albumsChip =
            StarredFilterChipSpec(
                key = "kind_album",
                label = "Albums",
                emptyPluralLabel = "albums",
                testTag = "starred_filter_album",
                sqlKinds = setOf(EntryKind.ALBUM),
                catalogKind = EntryKind.ALBUM,
            )
        val podcastsChip =
            StarredFilterChipSpec(
                key = StarredFilterTab.PODCASTS.key,
                label = "Podcasts",
                emptyPluralLabel = "podcasts",
                testTag = StarredFilterTab.PODCASTS.testTag,
                sqlKinds = StarredFilterTab.PODCASTS.sqlKinds,
                fixedTab = StarredFilterTab.PODCASTS,
            )
        val moviesChip =
            StarredFilterChipSpec(
                key = "kind_movie",
                label = "Movies",
                emptyPluralLabel = "movies",
                testTag = "starred_filter_movie",
                sqlKinds = setOf(EntryKind.MOVIE),
                catalogKind = EntryKind.MOVIE,
            )

        val mixedRows =
            listOf(
                StarredDisplayRow.ReaderRow(sampleInboxEntry(id = "art-1")),
                StarredDisplayRow.CatalogRow(sampleRankedEntry("alb-1", EntryKind.ALBUM, "Blue")),
            )
        val allPres = resolveStarredViewPresentation(allChip, mixedRows, emptyMap())
        assertEquals("starred:all", allPres.scopeKey)
        assertEquals(DisplayViewMode.LIST, allPres.defaultConfig.mode)
        assertEquals(DisplayViewMode.LIST, allPres.viewMode)

        val albumsPres = resolveStarredViewPresentation(albumsChip, emptyList(), emptyMap())
        assertEquals(DisplayViewMode.GRID, albumsPres.defaultConfig.mode)
        assertTrue(albumsPres.defaultConfig.showLabels)
        assertEquals(CoverAspectBucket.SQUARE, albumsPres.aspectBucket)

        val podcastShowRows =
            listOf(
                StarredDisplayRow.CatalogRow(
                    sampleRankedEntry("pod-1", EntryKind.PODCAST, "Hardcore History")
                )
            )
        val podcastsShowPres =
            resolveStarredViewPresentation(podcastsChip, podcastShowRows, emptyMap())
        assertEquals(DisplayViewMode.GRID, podcastsShowPres.defaultConfig.mode)
        assertFalse(podcastsShowPres.defaultConfig.showLabels)

        val podcastEpisodeRows =
            listOf(
                StarredDisplayRow.ReaderRow(
                    sampleInboxEntry(
                        id = "ep-1",
                        contentType = ContentType.AUDIO,
                        entryKind = EntryKind.PODCAST_EPISODE,
                        feedThumbnailUrl = "https://cdn.example.com/show.jpg",
                    )
                )
            )
        val podcastsEpPres =
            resolveStarredViewPresentation(podcastsChip, podcastEpisodeRows, emptyMap())
        assertEquals(DisplayViewMode.LIST, podcastsEpPres.defaultConfig.mode)

        val movieHalfArtwork =
            listOf(
                StarredDisplayRow.CatalogRow(
                    sampleRankedEntry(
                        "m1",
                        EntryKind.MOVIE,
                        "Stalker",
                        thumbnailUrl = "https://cdn.example.com/stalker.jpg",
                    )
                ),
                StarredDisplayRow.CatalogRow(
                    sampleRankedEntry("m2", EntryKind.MOVIE, "Solaris", thumbnailUrl = null)
                ),
            )
        assertEquals(
            DisplayViewMode.GRID,
            resolveStarredViewPresentation(moviesChip, movieHalfArtwork, emptyMap())
                .defaultConfig
                .mode,
        )
        val movieLowArtwork =
            movieHalfArtwork +
                StarredDisplayRow.CatalogRow(
                    sampleRankedEntry("m3", EntryKind.MOVIE, "Mirror", thumbnailUrl = null)
                )
        val movieLowPres = resolveStarredViewPresentation(moviesChip, movieLowArtwork, emptyMap())
        assertEquals(DisplayViewMode.LIST, movieLowPres.defaultConfig.mode)
        assertEquals(CoverAspectBucket.PORTRAIT, movieLowPres.aspectBucket)

        val overridden =
            resolveStarredViewPresentation(
                allChip,
                mixedRows,
                mapOf(
                    "starred:all" to
                        ViewModeOverride(
                            mode = DisplayViewMode.GRID,
                            showLabels = false,
                            columns = 5,
                        )
                ),
            )
        assertEquals(DisplayViewMode.GRID, overridden.viewMode)
        assertFalse(overridden.config.showLabels)
        assertEquals(5, overridden.config.columns)
        assertEquals(DisplayViewMode.LIST, overridden.defaultConfig.mode)
    }

    @Test
    fun `want queue scope keys and defaults keep want_read in list and follow kind rules`() {
        assertEquals("queue:col-albums", wantQueueViewScopeKey("col-albums"))

        val wantToRead =
            sampleWantQueue(
                collectionId = WANT_TO_READ_COLLECTION_ID,
                slug = "want:read",
                title = "Want to Read",
            )
        assertEquals(
            ViewModeConfig(DisplayViewMode.LIST, showLabels = true),
            wantQueueConfigForSummary(wantToRead, listOf(EntryKind.BOOK to 10), 1.0f),
        )
        val wantReadSlug =
            sampleWantQueue(
                collectionId = "custom-id",
                slug = "want:read",
                title = "Want to Read",
            )
        assertEquals(
            ViewModeConfig(DisplayViewMode.LIST, showLabels = true),
            wantQueueConfigForSummary(wantReadSlug, listOf(EntryKind.ALBUM to 5), 1.0f),
        )

        val wantAlbums =
            sampleWantQueue(
                collectionId = "col-want-albums",
                slug = "want:albums",
                title = "Want Albums",
            )
        assertEquals(
            ViewModeConfig(DisplayViewMode.GRID, showLabels = true),
            wantQueueConfigForSummary(wantAlbums, emptyList(), 0.0f),
        )

        val wantPodcasts =
            sampleWantQueue(
                collectionId = "col-want-podcasts",
                slug = "want:podcasts",
                title = "Want Podcasts",
            )
        assertEquals(
            ViewModeConfig(DisplayViewMode.GRID, showLabels = false),
            wantQueueConfigForSummary(wantPodcasts, emptyList(), 0.0f),
        )
        assertEquals(
            ViewModeConfig(DisplayViewMode.GRID, showLabels = false),
            wantQueueConfigForSummary(wantPodcasts, listOf(EntryKind.PODCAST to 3), 0.0f),
        )

        val wantMovies =
            sampleWantQueue(
                collectionId = "col-want-movies",
                slug = "want:movies",
                title = "Want to Watch",
            )
        assertEquals(
            ViewModeConfig(DisplayViewMode.GRID, showLabels = true),
            wantQueueConfigForSummary(wantMovies, listOf(EntryKind.MOVIE to 4), 0.50f),
        )
        assertEquals(
            ViewModeConfig(DisplayViewMode.LIST, showLabels = true),
            wantQueueConfigForSummary(wantMovies, listOf(EntryKind.MOVIE to 4), 0.49f),
        )

        val mixedQueue =
            sampleWantQueue(
                collectionId = "col-want-mixed",
                slug = "want:weekend",
                title = "Weekend Queue",
            )
        assertEquals(
            ViewModeConfig(DisplayViewMode.LIST, showLabels = true),
            wantQueueConfigForSummary(
                mixedQueue,
                listOf(EntryKind.MOVIE to 2, EntryKind.ALBUM to 2),
                1.0f,
            ),
        )
    }

    @Test
    fun `resolveWantQueueViewPresentation respects overrides and tile duration extracts inbox or metadata`() {
        val wantPodcasts =
            sampleWantQueue(
                collectionId = "col-want-podcasts",
                slug = "want:podcasts",
                title = "Want Podcasts",
            )
        val defaultPres =
            requireNotNull(
                resolveWantQueueViewPresentation(
                    queue = wantPodcasts,
                    kindCounts = listOf(EntryKind.PODCAST to 2),
                    unfilteredArtworkCoverage = 1.0f,
                    overrides = emptyMap(),
                )
            )
        assertEquals("queue:col-want-podcasts", defaultPres.scopeKey)
        assertEquals(DisplayViewMode.GRID, defaultPres.defaultConfig.mode)
        assertFalse(defaultPres.defaultConfig.showLabels)
        assertEquals(DisplayViewMode.GRID, defaultPres.viewMode)

        val overriddenPres =
            requireNotNull(
                resolveWantQueueViewPresentation(
                    queue = wantPodcasts,
                    kindCounts = listOf(EntryKind.PODCAST to 2),
                    unfilteredArtworkCoverage = 1.0f,
                    overrides =
                        mapOf(
                            "queue:col-want-podcasts" to
                                ViewModeOverride(mode = DisplayViewMode.LIST)
                        ),
                )
            )
        assertEquals(DisplayViewMode.LIST, overriddenPres.viewMode)

        val videoEntry =
            sampleCatalogEntry(
                id = "vid-1",
                kind = EntryKind.VIDEO,
                title = "Compiler Talk",
                metadataJson = """{"duration_secs":125}""",
            )
        assertEquals("2:05", resolveWantQueueTileDuration(videoEntry, matchedEntry = null))
        val inboxVideo =
            sampleInboxEntry(
                id = "vid-1",
                contentType = ContentType.VIDEO,
                entryKind = EntryKind.VIDEO,
                duration = "14:32",
            )
        assertEquals("14:32", resolveWantQueueTileDuration(videoEntry, matchedEntry = inboxVideo))
        val rawMetaVideo = videoEntry.copy(metadataJson = """{"duration":"08:45"}""")
        assertEquals("08:45", resolveWantQueueTileDuration(rawMetaVideo, matchedEntry = null))
        val bookEntry =
            sampleCatalogEntry(
                id = "bk-1",
                kind = EntryKind.BOOK,
                title = "Dune",
                metadataJson = """{"duration_secs":125}""",
            )
        assertNull(resolveWantQueueTileDuration(bookEntry, matchedEntry = null))
    }

    @Test
    fun `diary scope keys, default LIST mode, month grouping, and aspect buckets stay accurate`() {
        assertEquals("diary:default", diaryFilterScopeKey(DiaryKindFilter.DefaultNonSong))
        assertEquals("diary:all", diaryFilterScopeKey(DiaryKindFilter.All))
        assertEquals("diary:movie", diaryFilterScopeKey(DiaryKindFilter.Only(EntryKind.MOVIE)))
        assertEquals("diary:default", diaryViewScopeKey("   "))
        assertEquals(
            ViewModeConfig(DisplayViewMode.LIST, showLabels = true),
            defaultDiaryViewConfig(),
        )

        val entries =
            listOf(
                sampleDiaryEntry(
                    "d1",
                    EntryKind.MOVIE,
                    "Stalker",
                    "2026-10-18T12:00:00Z",
                    "Oct 18",
                ),
                sampleDiaryEntry("d2", EntryKind.MOVIE, "Solaris", "2026-10-02T09:00:00Z", "Oct 2"),
                sampleDiaryEntry("d3", EntryKind.BOOK, "Dune", "2026-09-25T18:00:00Z", "Sep 25"),
                sampleDiaryEntry(
                    "d4",
                    EntryKind.ALBUM,
                    "Blue",
                    "unparseable",
                    "",
                    monthKey = "2026-08",
                ),
                sampleDiaryEntry("d5", EntryKind.ALBUM, "Kind", "bad-ts", "", monthKey = "   "),
            )

        val monthGroups = groupDiaryEntriesByMonth(entries, zoneId = ZoneOffset.UTC)
        assertEquals(
            listOf("2026-10", "2026-09", "2026-08", "Unknown"),
            monthGroups.map { it.monthKey },
        )
        assertEquals(
            listOf("October 2026", "September 2026", "August 2026", "Unknown"),
            monthGroups.map { it.headerLabel },
        )
        assertEquals(listOf("d1", "d2"), monthGroups[0].entries.map { it.id })
        assertEquals(listOf("d3"), monthGroups[1].entries.map { it.id })

        // Timezone boundary: 2026-10-01T01:30:00Z is September 30 in America/New_York.
        val tzGroups =
            groupDiaryEntriesByMonth(
                entries =
                    listOf(
                        sampleDiaryEntry("tz1", EntryKind.MOVIE, "Late Sep", "2026-10-01T01:30:00Z")
                    ),
                zoneId = ZoneId.of("America/New_York"),
            )
        assertEquals(listOf("2026-09"), tzGroups.map { it.monthKey })
        assertEquals(listOf("September 2026"), tzGroups.map { it.headerLabel })

        // Aspect buckets for Diary
        assertEquals(
            CoverAspectBucket.PORTRAIT,
            resolveDiaryViewPresentation(
                    entries.take(3),
                    DiaryKindFilter.DefaultNonSong,
                    emptyMap(),
                )
                .aspectBucket,
        )
        assertEquals(
            CoverAspectBucket.SQUARE,
            resolveDiaryViewPresentation(entries, DiaryKindFilter.DefaultNonSong, emptyMap())
                .aspectBucket,
        )
        assertEquals(
            CoverAspectBucket.LANDSCAPE,
            resolveDiaryViewPresentation(
                    emptyList(),
                    DiaryKindFilter.Only(EntryKind.VIDEO),
                    emptyMap(),
                )
                .aspectBucket,
        )
        assertEquals(
            CoverAspectBucket.PORTRAIT,
            resolveDiaryViewPresentation(
                    emptyList(),
                    DiaryKindFilter.Only(EntryKind.BOOK),
                    emptyMap(),
                )
                .aspectBucket,
        )

        val defaultPres =
            resolveDiaryViewPresentation(entries, DiaryKindFilter.DefaultNonSong, emptyMap())
        assertEquals(DisplayViewMode.LIST, defaultPres.defaultConfig.mode)
        assertEquals(DisplayViewMode.LIST, defaultPres.viewMode)

        val wallPres =
            resolveDiaryViewPresentation(
                entries,
                DiaryKindFilter.Only(EntryKind.MOVIE),
                mapOf(
                    "diary:movie" to
                        ViewModeOverride(
                            mode = DisplayViewMode.GRID,
                            showLabels = false,
                            columns = 4,
                        )
                ),
            )
        assertEquals(DisplayViewMode.GRID, wallPres.viewMode)
        assertFalse(wallPres.config.showLabels)
        assertEquals(4, wallPres.config.columns)
        assertEquals(CoverAspectBucket.PORTRAIT, wallPres.aspectBucket)
        assertEquals("Oct 18 · Movie", buildDiarySleeveKicker("Oct 18", EntryKind.MOVIE))
    }

    @Test
    fun `TalkBack tile descriptions cover Starred, Want Queue, and Diary accurately`() {
        val rankedAlbum =
            sampleRankedEntry(
                id = "alb-1",
                kind = EntryKind.ALBUM,
                title = "Kind of Blue",
                creator = "Miles Davis",
                year = 1959,
                rank = 2,
                tier = 'S',
            )
        assertEquals(
            "S tier, Kind of Blue, Miles Davis, 1959, Starred",
            buildStarredCatalogTileContentDescription(rankedAlbum),
        )
        val unrankedStaleTier = rankedAlbum.copy(isUnranked = true)
        assertEquals(
            "Kind of Blue, Miles Davis, 1959, Starred",
            buildStarredCatalogTileContentDescription(unrankedStaleTier),
        )

        val readerEp =
            sampleInboxEntry(
                id = "ep-star",
                contentType = ContentType.AUDIO,
                entryKind = EntryKind.PODCAST_EPISODE,
                duration = "38:15",
                isFavorite = false,
            )
        val readerDesc = buildStarredReaderTileContentDescription(readerEp, isPlayingAudio = true)
        assertTrue(readerDesc.startsWith("Now playing, Async Rust"))
        assertTrue("38:15" in readerDesc)
        assertTrue("Starred" in readerDesc)

        assertEquals(
            "#2, Kind of Blue, Miles Davis, 1959, In progress 45%, 45:00",
            buildWantQueueTileContentDescription(
                item = rankedAlbum,
                showRankNumber = true,
                inProgressBadge = "45%",
                duration = "45:00",
            ),
        )
        assertEquals(
            "Kind of Blue, Miles Davis, 1959, In progress Started",
            buildWantQueueTileContentDescription(
                item = rankedAlbum,
                showRankNumber = false,
                inProgressBadge = "Started",
            ),
        )

        val consumedDiary =
            sampleDiaryEntry(
                id = "d-consumed",
                kind = EntryKind.MOVIE,
                title = "Stalker",
                ts = "2026-10-18T12:00:00Z",
                dateLabel = "Oct 18",
                creators = listOf("Andrei Tarkovsky"),
                status = ConsumptionStatus.CONSUMED,
                tier = 'S',
            )
        assertEquals(
            "Stalker, Andrei Tarkovsky, Oct 18, S tier",
            buildDiaryTileContentDescription(consumedDiary),
        )
        val startedDiary = consumedDiary.copy(status = ConsumptionStatus.STARTED, tier = null)
        assertEquals(
            "Stalker, Andrei Tarkovsky, Oct 18, Started",
            buildDiaryTileContentDescription(startedDiary),
        )
        val skippedDiary =
            consumedDiary.copy(
                creators = emptyList(),
                status = ConsumptionStatus.ABANDONED,
                tier = null,
            )
        assertEquals(
            "Stalker, Movie, Oct 18, Skipped",
            buildDiaryTileContentDescription(skippedDiary),
        )
    }

    @Test
    fun `starred videos multi-kind tab, reader thumbnailMediaId artwork, and baseline retention stay stable`() {
        val videosChip =
            StarredFilterChipSpec(
                key = StarredFilterTab.VIDEOS.key,
                label = "Videos",
                emptyPluralLabel = "videos",
                testTag = StarredFilterTab.VIDEOS.testTag,
                sqlKinds = StarredFilterTab.VIDEOS.sqlKinds,
                fixedTab = StarredFilterTab.VIDEOS,
            )
        val moviesChip =
            StarredFilterChipSpec(
                key = "kind_movie",
                label = "Movies",
                emptyPluralLabel = "movies",
                testTag = "starred_filter_movie",
                sqlKinds = setOf(EntryKind.MOVIE),
                catalogKind = EntryKind.MOVIE,
            )

        // Loading VIDEOS tab before entries arrive still defaults to GRID + LANDSCAPE.
        val emptyVideosPres = resolveStarredViewPresentation(videosChip, emptyList(), emptyMap())
        assertEquals(DisplayViewMode.GRID, emptyVideosPres.defaultConfig.mode)
        assertEquals(CoverAspectBucket.LANDSCAPE, emptyVideosPres.aspectBucket)

        // Mixed VIDEO + CHANNEL (50/50 -> no single 80% dominant kind) still defaults to GRID.
        val mixedVideosRows =
            listOf(
                StarredDisplayRow.CatalogRow(sampleRankedEntry("vid-1", EntryKind.VIDEO, "Talk")),
                StarredDisplayRow.CatalogRow(
                    sampleRankedEntry("ch-1", EntryKind.CHANNEL, "Veritasium")
                ),
            )
        val mixedVideosPres =
            resolveStarredViewPresentation(
                activeChip = videosChip,
                visibleRows = mixedVideosRows,
                overrides = emptyMap(),
                collectionKindCounts = listOf(EntryKind.VIDEO to 1, EntryKind.CHANNEL to 1),
            )
        assertNull(mixedVideosPres.dominantKind)
        assertEquals(DisplayViewMode.GRID, mixedVideosPres.defaultConfig.mode)

        // ReaderRow with cached thumbnailMediaId counts as valid artwork even without thumbnailUrl.
        val cachedReaderRow =
            StarredDisplayRow.ReaderRow(
                sampleInboxEntry(
                    id = "cached-art",
                    contentType = ContentType.ARTICLE,
                    entryKind = EntryKind.ARTICLE,
                    thumbnailMediaId = "media-thumb-1",
                )
            )
        assertTrue(hasStarredRowValidArtwork(cachedReaderRow))
        assertEquals(1.0f, computeStarredRowsArtworkCoverage(listOf(cachedReaderRow)))

        // Page-1 baseline coverage stays frozen across pagination appends even if page-2 lacks art.
        val lowArtworkPage2Rows =
            listOf(
                StarredDisplayRow.CatalogRow(sampleRankedEntry("m1", EntryKind.MOVIE, "A")),
                StarredDisplayRow.CatalogRow(sampleRankedEntry("m2", EntryKind.MOVIE, "B")),
                StarredDisplayRow.CatalogRow(sampleRankedEntry("m3", EntryKind.MOVIE, "C")),
            )
        val paginatedPres =
            resolveStarredViewPresentation(
                activeChip = moviesChip,
                visibleRows = lowArtworkPage2Rows,
                overrides = emptyMap(),
                baselineArtworkCoverage = 0.75f,
            )
        assertEquals(DisplayViewMode.GRID, paginatedPres.defaultConfig.mode)
        assertEquals(DisplayViewMode.GRID, paginatedPres.viewMode)
    }

    @Test
    fun `want queue selectedKind adapts aspect bucket while keeping defaultMode anchored to baseline`() {
        val mixedQueue =
            sampleWantQueue(
                collectionId = "col-want-mixed",
                slug = "want:weekend",
                title = "Weekend Queue",
            )
        val mixedCounts = listOf(EntryKind.MOVIE to 2, EntryKind.VIDEO to 2, EntryKind.ALBUM to 2)
        val unfilteredPres =
            requireNotNull(
                resolveWantQueueViewPresentation(
                    queue = mixedQueue,
                    kindCounts = mixedCounts,
                    unfilteredArtworkCoverage = 1.0f,
                    overrides = emptyMap(),
                    selectedKind = null,
                )
            )
        assertEquals(DisplayViewMode.LIST, unfilteredPres.defaultConfig.mode)
        assertEquals(CoverAspectBucket.SQUARE, unfilteredPres.aspectBucket)

        val movieFilteredPres =
            requireNotNull(
                resolveWantQueueViewPresentation(
                    queue = mixedQueue,
                    kindCounts = mixedCounts,
                    unfilteredArtworkCoverage = 1.0f,
                    overrides =
                        mapOf(
                            "queue:col-want-mixed" to ViewModeOverride(mode = DisplayViewMode.GRID)
                        ),
                    selectedKind = EntryKind.MOVIE,
                )
            )
        assertEquals(DisplayViewMode.LIST, movieFilteredPres.defaultConfig.mode)
        assertEquals(CoverAspectBucket.PORTRAIT, movieFilteredPres.aspectBucket)

        val videoFilteredPres =
            requireNotNull(
                resolveWantQueueViewPresentation(
                    queue = mixedQueue,
                    kindCounts = mixedCounts,
                    unfilteredArtworkCoverage = 1.0f,
                    overrides =
                        mapOf(
                            "queue:col-want-mixed" to ViewModeOverride(mode = DisplayViewMode.GRID)
                        ),
                    selectedKind = EntryKind.VIDEO,
                )
            )
        assertEquals(DisplayViewMode.LIST, videoFilteredPres.defaultConfig.mode)
        assertEquals(CoverAspectBucket.LANDSCAPE, videoFilteredPres.aspectBucket)
    }

    @Test
    fun `diary month grouping merges interleaved timezone offsets and uses nonSongKindCounts 80 percent dominant kind`() {
        // Interleaved entries across timezone offsets should never duplicate month headers.
        val interleaved =
            listOf(
                sampleDiaryEntry("tz-a", EntryKind.MOVIE, "Oct A", "2026-10-02T01:00:00Z"),
                sampleDiaryEntry("tz-b", EntryKind.MOVIE, "Sep B", "2026-10-01T01:00:00+02:00"),
                sampleDiaryEntry("tz-c", EntryKind.MOVIE, "Oct C", "2026-10-01T20:00:00-05:00"),
                sampleDiaryEntry("tz-d", EntryKind.MOVIE, "Sep D", "2026-09-20T12:00:00Z"),
            )
        val grouped = groupDiaryEntriesByMonth(interleaved, zoneId = ZoneOffset.UTC)
        assertEquals(listOf("2026-10", "2026-09"), grouped.map { it.monthKey })
        assertEquals(listOf("tz-a", "tz-c"), grouped[0].entries.map { it.id })
        assertEquals(listOf("tz-b", "tz-d"), grouped[1].entries.map { it.id })

        // 82% MOVIE + 18% ALBUM hits 80% dominant kind -> PORTRAIT (before 85% mixed check),
        // even when visible page-1 entries happen to be albums.
        val page1Albums =
            listOf(
                sampleDiaryEntry("a1", EntryKind.ALBUM, "Blue", "2026-10-10T12:00:00Z"),
                sampleDiaryEntry("a2", EntryKind.ALBUM, "Kind", "2026-10-09T12:00:00Z"),
            )
        val nonSongCounts = listOf(EntryKind.MOVIE to 82, EntryKind.ALBUM to 18)
        assertEquals(
            CoverAspectBucket.PORTRAIT,
            resolveDiaryViewPresentation(
                    entries = page1Albums,
                    kindFilter = DiaryKindFilter.DefaultNonSong,
                    overrides = emptyMap(),
                    nonSongKindCounts = nonSongCounts,
                )
                .aspectBucket,
        )

        // Artist-filtered diary sets dominantKind = ARTIST for circular bookplate framing.
        val artistPres =
            resolveDiaryViewPresentation(
                entries = emptyList(),
                kindFilter = DiaryKindFilter.Only(EntryKind.ARTIST),
                overrides = emptyMap(),
            )
        assertEquals(EntryKind.ARTIST, artistPres.dominantKind)
        assertEquals(CoverAspectBucket.SQUARE, artistPres.aspectBucket)
    }

    @Test
    fun `want queue context sheet exposes finish and rank actions without duplicate queue toggle or move`() {
        val album =
            sampleCatalogEntry(
                id = "alb-want-1",
                kind = EntryKind.ALBUM,
                title = "Bitches Brew",
                creator = "Miles Davis",
            )
        val manualList =
            CatalogListSummary(
                collectionId = "col-custom-1",
                slug = "custom-jazz",
                title = "Jazz Essentials",
                isDynamic = false,
                role = CollectionRole.LIST,
                entryCount = 5,
                isPriorityScoped = false,
            )
        val target =
            CatalogEntryContextTarget(
                entry = album,
                sourceCollectionId = "col-want-albums",
                sourceCollectionTitle = "Want Albums",
                canModifySourceList = true,
                canRankInSourceList = true,
                isWantQueueSource = true,
                rank = 2,
            )
        val modalState =
            ModalUiState(
                hasBearerToken = true,
                catalog =
                    CatalogSnapshot(
                        lists = listOf(manualList),
                        wantEntryIds = setOf(album.id),
                    ),
            )
        val contextState = buildEntryContextState(target, modalState)
        assertTrue(contextState.isWantQueueSource)
        assertTrue(contextState.canRankInSourceList)
        assertTrue(contextState.canRefreshMetadata)

        val primaryLabels = buildPrimaryContextActions(contextState, Color.Blue) {}.map { it.label }
        assertTrue("✓ Mark Finished" in primaryLabels)
        assertTrue("Finish & Rank" in primaryLabels)
        assertTrue("Rank in Want Albums" in primaryLabels)

        val libraryLabels = buildLibraryContextActions(contextState, Color.Blue) {}.map { it.label }
        assertFalse("Remove from Queue" in libraryLabels)
        assertFalse("Add to Queue" in libraryLabels)
        assertTrue("↻ Refresh Metadata" in libraryLabels)

        val listLabels = buildListContextActions(contextState) {}.map { it.label }
        assertFalse("Move to List…" in listLabels)
        assertTrue("Add to List…" in listLabels)

        val removeLabels = buildRemoveContextActions(contextState, Color.Red) {}.map { it.label }
        assertEquals(listOf("Remove from Want Albums"), removeLabels)
    }

    @Test
    fun `starred page-1 baseline updates on enrichment, freezes across pagination, and clears when empty`() {
        val cached = mutableMapOf<String, Float>()
        val unenriched =
            listOf(
                sampleRankedEntry("m1", EntryKind.MOVIE, "Stalker", thumbnailUrl = null),
                sampleRankedEntry("m2", EntryKind.MOVIE, "Solaris", thumbnailUrl = null),
            )
        val initialPrev = CatalogCollectionUiState(selectedFilterKey = "kind_movie")
        val initialBaseline =
            resolveNextStarredBaselineCoverageCore(
                filterKey = "kind_movie",
                prev = initialPrev,
                canAppend = false,
                mergedEntries = unenriched,
                cachedByFilterKey = cached,
            )
        assertEquals(0.0f, initialBaseline)
        assertEquals(0.0f, cached["kind_movie"])

        // Enriching one movie cover on page 1 updates baseline live from 0.0f to 0.5f.
        val enrichedPage1 =
            listOf(
                sampleRankedEntry(
                    "m1",
                    EntryKind.MOVIE,
                    "Stalker",
                    thumbnailUrl = "https://cdn.example.com/stalker.jpg",
                ),
                sampleRankedEntry("m2", EntryKind.MOVIE, "Solaris", thumbnailUrl = null),
            )
        val updatedBaseline =
            resolveNextStarredBaselineCoverageCore(
                filterKey = "kind_movie",
                prev = initialPrev.copy(baselineArtworkCoverage = initialBaseline),
                canAppend = false,
                mergedEntries = enrichedPage1,
                cachedByFilterKey = cached,
            )
        assertEquals(0.5f, updatedBaseline)
        assertEquals(0.5f, cached["kind_movie"])

        // Appending page 2 without covers keeps page-1 baseline frozen at 0.5f.
        val page2Merged =
            enrichedPage1 +
                listOf(
                    sampleRankedEntry("m3", EntryKind.MOVIE, "Mirror", thumbnailUrl = null),
                    sampleRankedEntry("m4", EntryKind.MOVIE, "Nostalghia", thumbnailUrl = null),
                )
        val appendedBaseline =
            resolveNextStarredBaselineCoverageCore(
                filterKey = "kind_movie",
                prev = initialPrev.copy(baselineArtworkCoverage = updatedBaseline),
                canAppend = true,
                mergedEntries = page2Merged,
                cachedByFilterKey = cached,
            )
        assertEquals(0.5f, appendedBaseline)

        // Unstarring all entries clears the cached baseline and returns null instead of stale 0.5f.
        val emptyBaseline =
            resolveNextStarredBaselineCoverageCore(
                filterKey = "kind_movie",
                prev = initialPrev.copy(baselineArtworkCoverage = appendedBaseline),
                canAppend = false,
                mergedEntries = emptyList(),
                cachedByFilterKey = cached,
            )
        assertNull(emptyBaseline)
        assertFalse("kind_movie" in cached)

        assertNull(computeStarredPageOneBaseline(emptyList(), collectionBaseline = null))
        assertEquals(
            0.5f,
            computeStarredPageOneBaseline(
                enrichedPage1.map(StarredDisplayRow::CatalogRow),
                collectionBaseline = 0.0f,
            ),
        )
    }

    @Test
    fun `catalog metadata refresh gating and auto-enrich rules match server-supported kinds`() {
        val expectedOnline =
            setOf(
                EntryKind.ARTIST,
                EntryKind.ALBUM,
                EntryKind.BOOK,
                EntryKind.MOVIE,
                EntryKind.TV,
                EntryKind.GAME,
                EntryKind.PAPER,
                EntryKind.ARTICLE,
            )
        val expectedOffline = setOf(EntryKind.PAPER, EntryKind.ARTICLE, EntryKind.BOOK)
        EntryKind.entries.forEach { kind ->
            val entryWithSource = sampleCatalogEntry(id = "e-$kind", kind = kind, title = "Sample")
            assertEquals(
                kind in expectedOnline,
                canRefreshCatalogMetadata(entryWithSource, hasBearerToken = true),
                "Online refresh gating mismatch for $kind",
            )
            assertEquals(
                kind in expectedOffline,
                canRefreshCatalogMetadata(entryWithSource, hasBearerToken = false),
                "Offline refresh gating mismatch for $kind",
            )
        }

        // Source-specific manual refresh gating parity with server.
        val variousArtists =
            sampleCatalogEntry(id = "art-va", kind = EntryKind.ARTIST, title = "Various Artists")
        assertFalse(canRefreshCatalogMetadata(variousArtists, hasBearerToken = true))
        assertFalse(shouldAutoEnrichCatalogEntry(variousArtists, hasBearerToken = true))

        val blankTitleMovie =
            sampleCatalogEntry(id = "mov-blank", kind = EntryKind.MOVIE, title = " ")
        assertFalse(canRefreshCatalogMetadata(blankTitleMovie, hasBearerToken = true))
        assertFalse(shouldAutoEnrichCatalogEntry(blankTitleMovie, hasBearerToken = true))

        val sourcelessPaper =
            sampleCatalogEntry(id = "pap-none", kind = EntryKind.PAPER, title = "Paper")
                .copy(url = null, identifiers = emptyList())
        assertFalse(canRefreshCatalogMetadata(sourcelessPaper, hasBearerToken = true))
        assertFalse(canRefreshCatalogMetadata(sourcelessPaper, hasBearerToken = false))
        assertFalse(shouldAutoEnrichCatalogEntry(sourcelessPaper, hasBearerToken = true))

        val sourcelessArticle =
            sampleCatalogEntry(id = "art-none", kind = EntryKind.ARTICLE, title = "Essay")
                .copy(url = null, identifiers = emptyList())
        assertFalse(canRefreshCatalogMetadata(sourcelessArticle, hasBearerToken = true))

        val offlineBookWithoutDocSource =
            sampleCatalogEntry(id = "bk-offline", kind = EntryKind.BOOK, title = "Dune")
                .copy(url = null, identifiers = emptyList())
        assertTrue(canRefreshCatalogMetadata(offlineBookWithoutDocSource, hasBearerToken = true))
        assertFalse(canRefreshCatalogMetadata(offlineBookWithoutDocSource, hasBearerToken = false))

        val offlineBookWithDoi =
            offlineBookWithoutDocSource.copy(
                identifiers = listOf(EntryIdentifierDto(scheme = "doi", value = "10.1000/test"))
            )
        assertTrue(canRefreshCatalogMetadata(offlineBookWithDoi, hasBearerToken = false))

        // Auto-enrich rules: MOVIE/TV/GAME/BOOK with valid artwork + blank summary do NOT trigger
        // no-op media-art enrichment unless BOOK has a DOI/arXiv identifier.
        val incompleteBook =
            sampleCatalogEntry(id = "bk-1", kind = EntryKind.BOOK, title = "Dune").copy(url = null)
        assertTrue(shouldAutoEnrichCatalogEntry(incompleteBook, hasBearerToken = true))
        assertFalse(shouldAutoEnrichCatalogEntry(incompleteBook, hasBearerToken = false))

        val bookWithArtworkBlankSummary =
            incompleteBook.copy(
                thumbnailUrl = "https://cdn.example.com/dune.jpg",
                summary = null,
            )
        assertFalse(
            shouldAutoEnrichCatalogEntry(bookWithArtworkBlankSummary, hasBearerToken = true)
        )

        val academicBookWithArtworkBlankSummary =
            bookWithArtworkBlankSummary.copy(
                identifiers = listOf(EntryIdentifierDto(scheme = "arxiv", value = "2401.00001"))
            )
        assertTrue(
            shouldAutoEnrichCatalogEntry(academicBookWithArtworkBlankSummary, hasBearerToken = true)
        )

        val movieWithArtworkBlankSummary =
            sampleCatalogEntry(
                id = "mov-1",
                kind = EntryKind.MOVIE,
                title = "Stalker",
                thumbnailUrl = "https://cdn.example.com/stalker.jpg",
            )
        assertFalse(
            shouldAutoEnrichCatalogEntry(movieWithArtworkBlankSummary, hasBearerToken = true)
        )

        val editedBook =
            incompleteBook.copy(metadataJson = """{"edited_hlc":"2026-10-18T00:00:00Z-0001"}""")
        assertFalse(shouldAutoEnrichCatalogEntry(editedBook, hasBearerToken = true))

        val attemptedBook =
            incompleteBook.copy(
                metadataJson = """{"media_art_attempted_at":"2026-10-18T00:00:00Z"}"""
            )
        assertFalse(shouldAutoEnrichCatalogEntry(attemptedBook, hasBearerToken = true))

        val article = sampleCatalogEntry(id = "art-1", kind = EntryKind.ARTICLE, title = "Essay")
        assertFalse(shouldAutoEnrichCatalogEntry(article, hasBearerToken = true))

        assertEquals("Fetching book cover & metadata…", catalogEnrichingStatusLabel(EntryKind.BOOK))
        assertEquals("Fetching poster & metadata…", catalogEnrichingStatusLabel(EntryKind.MOVIE))
        assertEquals(
            "Fetching cover art & metadata…",
            catalogEnrichingStatusLabel(EntryKind.GAME),
        )
        assertEquals(
            "Fetching artist bio & discography…",
            catalogEnrichingStatusLabel(EntryKind.ARTIST),
        )
        assertEquals(
            "Fetching album artwork & tracklist…",
            catalogEnrichingStatusLabel(EntryKind.ALBUM),
        )
        assertEquals("Discovering paper metadata…", catalogEnrichingStatusLabel(EntryKind.PAPER))
        assertEquals("Refreshing metadata…", catalogEnrichingStatusLabel(EntryKind.ARTICLE))
    }

    @Test
    fun `MainScrollStateHolder scrolls Starred, Want Queue grids, and Diary without hanging`() =
        runTest {
            val starredAllKey = starredGridScrollKey("all")
            val starredAlbumsKey = starredGridScrollKey("kind_album")
            val albumsQueueKey = wantQueueGridScrollKey("col-want-albums")
            val podcastsQueueKey = wantQueueGridScrollKey("col-want-podcasts")
            val diaryDefaultKey = diaryGridScrollKey("diary:default")
            val diaryMovieKey = diaryGridScrollKey("diary:movie")
            val holder =
                MainScrollStateHolder(
                    initialLazyPositions =
                        mapOf(
                            "starred" to (6 to 20),
                            "queue" to (4 to 15),
                            "diary" to (9 to 30),
                        ),
                    initialGridPositions =
                        mapOf(
                            starredAllKey to (10 to 12),
                            starredAlbumsKey to (7 to 8),
                            albumsQueueKey to (8 to 24),
                            podcastsQueueKey to (5 to 0),
                            diaryDefaultKey to (14 to 16),
                            diaryMovieKey to (6 to 10),
                        ),
                )

            holder.scrollToTop(AppTab.STARRED, ShellUiState())
            assertEquals(0, holder.lazyListState("starred").firstVisibleItemIndex)
            assertEquals(0, holder.lazyGridState(starredAllKey).firstVisibleItemIndex)
            assertEquals(0, holder.lazyGridState(starredAlbumsKey).firstVisibleItemIndex)

            holder.scrollToTop(AppTab.QUEUE, ShellUiState())
            assertEquals(0, holder.lazyListState("queue").firstVisibleItemIndex)
            assertEquals(0, holder.lazyGridState(albumsQueueKey).firstVisibleItemIndex)
            assertEquals(0, holder.lazyGridState(podcastsQueueKey).firstVisibleItemIndex)

            holder.scrollToTop(AppTab.DIARY, ShellUiState())
            assertEquals(0, holder.lazyListState("diary").firstVisibleItemIndex)
            assertEquals(0, holder.lazyGridState(diaryDefaultKey).firstVisibleItemIndex)
            assertEquals(0, holder.lazyGridState(diaryMovieKey).firstVisibleItemIndex)
        }

    private fun sampleWantQueue(
        collectionId: String,
        slug: String,
        title: String,
    ): CatalogListSummary =
        CatalogListSummary(
            collectionId = collectionId,
            slug = slug,
            title = title,
            isDynamic = false,
            role = CollectionRole.WANT,
            entryCount = 2,
            isPriorityScoped = true,
        )

    private fun sampleCatalogEntry(
        id: String,
        kind: EntryKind,
        title: String,
        creator: String = "Creator",
        year: Int? = 2024,
        thumbnailUrl: String? = null,
        metadataJson: String = "{}",
    ): CatalogEntryItem =
        CatalogEntryItem(
            id = id,
            kind = kind,
            title = title,
            creators = listOf(creator),
            url = "https://example.com/$id",
            publishedAt = null,
            releaseYear = year,
            summary = null,
            thumbnailUrl = thumbnailUrl,
            identifiers = emptyList(),
            metadataJson = metadataJson,
        )

    private fun sampleRankedEntry(
        id: String,
        kind: EntryKind,
        title: String,
        creator: String = "Creator",
        year: Int? = 2024,
        rank: Int = 1,
        tier: Char? = null,
        thumbnailUrl: String? = null,
    ): RankedCatalogEntry =
        RankedCatalogEntry(
            entry = sampleCatalogEntry(id, kind, title, creator, year, thumbnailUrl),
            rank = rank,
            mean = 1.0,
            variance = 0.2,
            scoreOutOfTen = 8.0,
            tier = tier,
        )

    private fun sampleInboxEntry(
        id: String,
        contentType: ContentType = ContentType.ARTICLE,
        entryKind: EntryKind = EntryKind.ARTICLE,
        duration: String? = null,
        isFavorite: Boolean = true,
        feedThumbnailUrl: String? = null,
        thumbnailMediaId: String? = null,
    ): InboxEntry =
        InboxEntry(
            id = id,
            feedId = "feed-1",
            feedTitle = "Systems Weekly",
            title = "Async Rust",
            url = "https://example.com/$id",
            author = "Ada",
            summary = null,
            contentText = null,
            contentHtml = null,
            contentType = contentType,
            status = ItemStatus.UNREAD,
            isFavorite = isFavorite,
            isCachedOffline = false,
            publishedAt = "2026-10-18T12:00:00Z",
            createdAt = "2026-10-18T12:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = thumbnailMediaId,
            duration = duration,
            tags = emptyList(),
            audioUrl =
                if (contentType == ContentType.AUDIO) "https://cdn.example.com/$id.mp3" else null,
            entryKind = entryKind,
            feedThumbnailUrl = feedThumbnailUrl,
        )

    private fun sampleDiaryEntry(
        id: String,
        kind: EntryKind,
        title: String,
        ts: String,
        dateLabel: String = "Oct 18",
        monthKey: String = "2026-10",
        creators: List<String> = listOf("Author"),
        status: ConsumptionStatus = ConsumptionStatus.CONSUMED,
        tier: Char? = null,
    ): DiaryEntryItem =
        DiaryEntryItem(
            id = id,
            entryId = "entry-$id",
            kind = kind,
            title = title,
            creators = creators,
            releaseYear = 2020,
            ts = ts,
            monthKey = monthKey,
            dateLabel = dateLabel,
            status = status,
            notes = null,
            tier = tier,
        )
}
