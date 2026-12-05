package com.grayvines.roche.data.catalog

import com.grayvines.roche.core.SCHEME_SPOTIFY
import com.grayvines.roche.model.EntryIdentifierDto
import com.grayvines.roche.model.EntryKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class PreferredSpotifyUriTest {
    @Test
    fun `music launch prefers metadata preferred_spotify_uri when attached`() {
        val song =
            CatalogEntryItem(
                id = "song-1",
                kind = EntryKind.SONG,
                title = "Come Together",
                creators = listOf("The Beatles"),
                url = null,
                publishedAt = null,
                releaseYear = 1969,
                summary = null,
                thumbnailUrl = null,
                identifiers =
                    listOf(
                        EntryIdentifierDto(SCHEME_SPOTIFY, "spotify:track:0000original"),
                        EntryIdentifierDto(SCHEME_SPOTIFY, "spotify:track:zzzzremaster"),
                    ),
                metadataJson = """{"preferred_spotify_uri":"spotify:track:zzzzremaster"}""",
            )

        assertEquals(
            "spotify:track:zzzzremaster",
            song.toMusicLaunchSnapshot().spotifyId,
        )
        assertEquals(
            "spotify:track:zzzzremaster",
            song.toMusicTrackLaunchRequest()?.spotifyUri,
        )
    }

    @Test
    fun `music launch falls back to first spotify uri when preferred is missing or stale`() {
        val song =
            CatalogEntryItem(
                id = "song-2",
                kind = EntryKind.SONG,
                title = "Dreams",
                creators = listOf("Fleetwood Mac"),
                url = null,
                publishedAt = null,
                releaseYear = 1977,
                summary = null,
                thumbnailUrl = null,
                identifiers =
                    listOf(
                        EntryIdentifierDto(SCHEME_SPOTIFY, "spotify:track:0000first"),
                        EntryIdentifierDto(SCHEME_SPOTIFY, "spotify:track:zzzzsecond"),
                    ),
                metadataJson = """{"preferred_spotify_uri":"spotify:track:deleted_uri"}""",
            )

        assertEquals(
            "spotify:track:0000first",
            song.toMusicLaunchSnapshot().spotifyId,
        )
    }
}
