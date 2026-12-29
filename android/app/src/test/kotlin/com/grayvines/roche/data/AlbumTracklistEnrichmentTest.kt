package com.grayvines.roche.data

import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.UpsertCatalogEntryInput
import com.grayvines.roche.data.catalog.resolveAlbumTracks
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.model.EntryIdentifierDto
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.catalog.albumTracklistEmptyStatusText
import com.grayvines.roche.ui.catalog.canRefreshCatalogMetadata
import com.grayvines.roche.ui.catalog.matches
import com.grayvines.roche.ui.catalog.parseCatalogDetailMetadata
import com.grayvines.roche.ui.catalog.shouldAutoEnrichCatalogEntry
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

private const val TEST_TS = "2026-12-29T14:21:31Z"
private const val TEST_HLC = "001798554091496-0000-android"

class AlbumTracklistEnrichmentTest {
    @TempDir lateinit var tempDir: File

    private lateinit var env: TestRocheEnv

    @BeforeEach
    fun setUp() {
        env = TestRocheEnv(tempDir, "album_tracklist_enrich.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        env.close()
    }

    @Test
    fun `loadEntryDetail loads child Song fallback tracks before metadata tracks are enriched`() =
        runTest {
            seedBrothersAlbumWithChildSongs(env)
            val detail = env.repository.catalog.loadEntryDetail("alb-brothers")!!
            assertEquals(3, detail.albumChildSongs.size)

            val parsed =
                parseCatalogDetailMetadata(
                    entry = detail.entry,
                    artistLibraryAlbums = detail.artistLibraryAlbums,
                    albumChildSongs = detail.albumChildSongs,
                )
            assertEquals(
                listOf("Black Mud", "Everlasting Light", "Next Girl"),
                parsed.tracks.map { it.title },
            )
            assertEquals("spotify:track:2y42MmBCfEhqIkFAJs0V8Z", parsed.tracks[0].spotifyUri)
            assertEquals(129_440L, parsed.tracks[0].durationMs)

            // Even with child songs visible as fallback, auto-enrich stays eligible until
            // metadata_json["tracks"] is populated with the ordered album tracklist.
            assertTrue(shouldAutoEnrichCatalogEntry(detail.entry, hasBearerToken = true))
            assertTrue(
                parsed.matches(detail.entry, detail.artistLibraryAlbums, detail.albumChildSongs)
            )
            assertFalse(parsed.matches(detail.entry, detail.artistLibraryAlbums, emptyList()))
        }

    @Test
    fun `resolveAlbumTracks prefers enriched metadata order and backfills child song URIs and explicit child numbering`() {
        val childSongs =
            listOf(
                songItem(
                    id = "s-2",
                    title = "Freddie Freeloader",
                    metadataJson = """{"disc_number":1,"track_number":2,"duration_ms":586000}""",
                ),
                songItem(
                    id = "s-1",
                    title = "So What - Remaster",
                    metadataJson =
                        """{"disc_number":1,"track_number":1,"duration_ms":562000,"preferred_spotify_uri":"spotify:track:4vLYewWIvqHfKtJDk8c8tq"}""",
                ),
            )

        // Fallback sorts by explicit (disc_number, track_number) when metadata.tracks is absent.
        val fallback = resolveAlbumTracks("{}", childSongs)
        assertEquals(listOf("So What - Remaster", "Freddie Freeloader"), fallback.map { it.title })
        assertEquals(listOf(1, 2), fallback.map { it.number })
        assertEquals("spotify:track:4vLYewWIvqHfKtJDk8c8tq", fallback[0].spotifyUri)

        // Enriched metadata.tracks takes precedence and backfills missing duration / Spotify URI.
        val enrichedJson =
            """{"tracks":[{"disc":1,"number":1,"title":"So What"},{"disc":1,"number":2,"title":"Freddie Freeloader","duration_ms":586000},{"disc":1,"number":3,"title":"Blue in Green","duration_ms":337000}]}"""
        val resolved = resolveAlbumTracks(enrichedJson, childSongs)
        assertEquals(
            listOf("So What", "Freddie Freeloader", "Blue in Green"),
            resolved.map { it.title },
        )
        assertEquals(562_000L, resolved[0].durationMs)
        assertEquals("spotify:track:4vLYewWIvqHfKtJDk8c8tq", resolved[0].spotifyUri)
        assertEquals(null, resolved[2].spotifyUri)
    }

    @Test
    fun `refresh metadata syncs server-enriched album tracklist and reports enriched true`() =
        runTest {
            seedBrothersAlbumWithChildSongs(env)
            env.settings.update {
                it.copy(serverUrl = "https://100.64.0.12:8080", bearerToken = "tok-album")
            }
            val transport = HttpTransport { request ->
                when {
                    request.url.endsWith("/api/v1/catalog/entries/alb-brothers/refresh-metadata") ->
                        HttpResponse(statusCode = 200, body = "{}")
                    request.url.endsWith("/api/v1/sync/peer") ->
                        HttpResponse(
                            statusCode = 200,
                            body =
                                """{"server_peer_id":"server","sync_seq":42,"server_hlc":"001798554999999-0000-server",""" +
                                    """"sync_timestamp":"2026-12-29T14:25:00Z","active_peers":[],""" +
                                    """"entries":[{"id":"alb-brothers","kind":"album","title":"Brothers","creators":["The Black Keys"],""" +
                                    """"release_year":2010,"thumbnail_url":"https://image-cdn-ak.spotifycdn.com/image/ab67616d0000b2738f5567f5c20e8d5882c37afa",""" +
                                    """"metadata":{"genres":["rock","blues"],"tracks":[""" +
                                    """{"disc":1,"number":1,"title":"Everlasting Light","duration_ms":203773,"artists":["The Black Keys"],"spotify_uri":"spotify:track:6dU5RxthbuaN31bRbEDlNw"},""" +
                                    """{"disc":1,"number":2,"title":"Next Girl","duration_ms":198213,"artists":["The Black Keys"]},""" +
                                    """{"disc":1,"number":3,"title":"Black Mud","artists":["The Black Keys"],"spotify_uri":"spotify:track:2y42MmBCfEhqIkFAJs0V8Z"}""" +
                                    """]},"hlc":"001798554999999-0000-server"}],""" +
                                    """"collection_entries":[],"collection_generators":[],"consumption_log":[],""" +
                                    """"comparisons":[],"tombstones":[]}""",
                        )
                    else -> HttpResponse(statusCode = 404, body = "{}")
                }
            }
            val repo =
                mockRepository(
                    database = env.database,
                    settings = env.settings,
                    transport = transport,
                    networkTierProvider = tailnetNetworkTierProvider { NetworkTier.OFFLINE },
                )

            val outcome =
                repo.feeds
                    .enrichCatalogEntryDetailed("alb-brothers", forceRefresh = true)
                    .getOrThrow()
            assertTrue(outcome.enriched)

            val updatedDetail = repo.catalog.loadEntryDetail("alb-brothers")!!
            val parsed =
                parseCatalogDetailMetadata(
                    entry = updatedDetail.entry,
                    artistLibraryAlbums = updatedDetail.artistLibraryAlbums,
                    albumChildSongs = updatedDetail.albumChildSongs,
                )
            assertEquals(
                listOf("Everlasting Light", "Next Girl", "Black Mud"),
                parsed.tracks.map { it.title },
            )
            assertEquals(129_440L, parsed.tracks[2].durationMs)
            assertFalse(shouldAutoEnrichCatalogEntry(updatedDetail.entry, hasBearerToken = true))
        }

    @Test
    fun `canRefreshCatalogMetadata accepts geo music apple com album URLs`() {
        val geoAlbum =
            CatalogEntryItem(
                id = "alb-geo",
                kind = EntryKind.ALBUM,
                title = "Compilation",
                creators = listOf("Various Artists"),
                url = "https://geo.music.apple.com/us/album/_/268443092?mt=1&app=music",
                publishedAt = null,
                releaseYear = null,
                summary = null,
                thumbnailUrl = null,
                identifiers = emptyList(),
            )
        assertTrue(canRefreshCatalogMetadata(geoAlbum, hasBearerToken = true))

        val bareAlbumUrl = geoAlbum.copy(url = "https://music.apple.com/us/album/")
        assertFalse(canRefreshCatalogMetadata(bareAlbumUrl, hasBearerToken = true))

        val nonHttpUrl = geoAlbum.copy(url = "ftp://music.apple.com/us/album/_/268443092")
        assertFalse(canRefreshCatalogMetadata(nonHttpUrl, hasBearerToken = true))

        assertEquals(
            "Fetching tracklist from server…",
            albumTracklistEmptyStatusText(
                isEnriching = true,
                canRefresh = true,
                canRefreshOnline = true,
            ),
        )
        assertEquals(
            "No tracklist cached yet.",
            albumTracklistEmptyStatusText(
                isEnriching = false,
                canRefresh = true,
                canRefreshOnline = true,
            ),
        )
        assertEquals(
            "No tracklist available for this album.",
            albumTracklistEmptyStatusText(
                isEnriching = false,
                canRefresh = false,
                canRefreshOnline = true,
            ),
        )
        assertEquals(
            "No tracklist cached locally. Connect to a Roche server to enrich album tracklists.",
            albumTracklistEmptyStatusText(
                isEnriching = false,
                canRefresh = false,
                canRefreshOnline = false,
            ),
        )
    }

    @Test
    fun `resolveAlbumTracks prevents URI remaster and multi-disc stealing and respects attached Spotify URIs`() {
        val childSongs =
            listOf(
                songItem(
                    id = "s-d2-intro",
                    title = "Intro",
                    metadataJson =
                        """{"disc_number":2,"track_number":1,"duration_ms":95000,"preferred_spotify_uri":"spotify:track:9999999999999999999999"}""",
                    identifiers =
                        listOf(
                            EntryIdentifierDto(
                                "spotify",
                                "spotify:track:2222222222222222222222",
                            )
                        ),
                ),
                songItem(
                    id = "s-dreams",
                    title = "Dreams",
                    metadataJson = """{"duration_ms":257000}""",
                ),
            )
        val metaJson =
            """{"tracks":[""" +
                """{"disc":1,"number":1,"title":"Intro"},""" +
                """{"disc":1,"number":2,"title":"Dreams - 2019 Remaster"},""" +
                """{"disc":1,"number":3,"title":"Dreams"},""" +
                """{"disc":2,"number":1,"title":"Intro","spotify_uri":"spotify:track:2222222222222222222222"}""" +
                """]}"""
        val resolved = resolveAlbumTracks(metaJson, childSongs)
        assertEquals(4, resolved.size)
        // Disc 1 Intro must NOT steal Disc 2 Intro whose Spotify URI matches Track 4.
        assertEquals(null, resolved[0].durationMs)
        assertEquals(95_000L, resolved[3].durationMs)
        // Track 2 ("Dreams - 2019 Remaster") must NOT steal exact title child "Dreams" from Track
        // 3.
        assertEquals(null, resolved[1].durationMs)
        assertEquals(257_000L, resolved[2].durationMs)

        // Fallback numbering: partially numbered Disc 1 ([3, null, null]) -> 3, 4, 5;
        // unnumbered Disc 2 restarts at 1, 2; attached Spotify URI beats stale preferred URI.
        val partialChildren =
            listOf(
                songItem(
                    id = "p-3",
                    title = "Track Three",
                    metadataJson =
                        """{"disc_number":1,"track_number":3,"preferred_spotify_uri":"spotify:track:9999999999999999999999"}""",
                    identifiers =
                        listOf(
                            EntryIdentifierDto("spotify", "spotify:track:1111111111111111111111")
                        ),
                ),
                songItem(id = "p-a", title = "Alpha", metadataJson = """{"disc_number":1}"""),
                songItem(id = "p-b", title = "Beta", metadataJson = """{"disc_number":1}"""),
                songItem(
                    id = "p-d2a",
                    title = "Disc 2 One",
                    metadataJson = """{"disc_number":2}""",
                ),
                songItem(
                    id = "p-d2b",
                    title = "Disc 2 Two",
                    metadataJson = """{"disc_number":2}""",
                ),
            )
        val fallback = resolveAlbumTracks("{}", partialChildren)
        assertEquals(
            listOf(1 to 3, 1 to 4, 1 to 5, 2 to 1, 2 to 2),
            fallback.map { it.disc to it.number },
        )
        assertEquals("spotify:track:1111111111111111111111", fallback[0].spotifyUri)
    }

    private suspend fun seedBrothersAlbumWithChildSongs(env: TestRocheEnv) {
        env.repository.catalog.upsertEntry(
            UpsertCatalogEntryInput(
                id = "alb-brothers",
                kind = EntryKind.ALBUM,
                title = "Brothers",
                creators = listOf("The Black Keys"),
                releaseYear = 2010,
                thumbnailUrl =
                    "https://image-cdn-ak.spotifycdn.com/image/ab67616d0000b2738f5567f5c20e8d5882c37afa",
                metadataJson = """{"genres":["rock","blues"]}""",
                identifiers =
                    listOf(
                        EntryIdentifierDto("spotify", "spotify:album:0gVxPZ2tcMgyzLxyw8k1z7"),
                        EntryIdentifierDto("youtube_music", "MPREb_kXwcGJnNLv0"),
                    ),
            )
        )
        val dao = env.database.dao()
        env.database.inWriteTx {
            dao.upsertEntries(
                listOf(
                    EntryEntity(
                        id = "song-bm",
                        kind = EntryKind.SONG.wireValue,
                        title = "Black Mud",
                        creatorsJson = """["The Black Keys"]""",
                        metadataJson =
                            """{"duration_ms":129440,"preferred_spotify_uri":"spotify:track:2y42MmBCfEhqIkFAJs0V8Z"}""",
                        createdAt = TEST_TS,
                        updatedAt = TEST_TS,
                        hlc = TEST_HLC,
                    ),
                    EntryEntity(
                        id = "song-el",
                        kind = EntryKind.SONG.wireValue,
                        title = "Everlasting Light",
                        creatorsJson = """["The Black Keys"]""",
                        metadataJson = """{}""",
                        createdAt = TEST_TS,
                        updatedAt = TEST_TS,
                        hlc = TEST_HLC,
                    ),
                    EntryEntity(
                        id = "song-ng",
                        kind = EntryKind.SONG.wireValue,
                        title = "Next Girl",
                        creatorsJson = """["The Black Keys"]""",
                        metadataJson = """{"duration_ms":198213}""",
                        createdAt = TEST_TS,
                        updatedAt = TEST_TS,
                        hlc = TEST_HLC,
                    ),
                )
            )
            listOf("song-bm", "song-el", "song-ng").forEach { songId ->
                dao.upsertCollectionEntry(
                    CollectionEntryEntity(
                        collectionId = "alb-brothers",
                        entryId = songId,
                        position = null,
                        addedAt = TEST_TS,
                        hlc = TEST_HLC,
                    )
                )
            }
        }
    }

    private fun songItem(
        id: String,
        title: String,
        metadataJson: String = "{}",
        identifiers: List<EntryIdentifierDto> = emptyList(),
    ): CatalogEntryItem =
        CatalogEntryItem(
            id = id,
            kind = EntryKind.SONG,
            title = title,
            creators = listOf("Miles Davis"),
            url = null,
            publishedAt = null,
            releaseYear = null,
            summary = null,
            thumbnailUrl = null,
            identifiers = identifiers,
            metadataJson = metadataJson,
        )
}
