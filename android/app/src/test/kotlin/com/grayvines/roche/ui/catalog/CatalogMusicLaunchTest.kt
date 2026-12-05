package com.grayvines.roche.ui.catalog

import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.data.catalog.toRankCandidate
import com.grayvines.roche.model.EntryIdentifierDto
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.shell.MainAction
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CatalogMusicLaunchTest {

    @Test
    fun `toRankCandidate attaches musicLaunchSnapshot only for songs and albums`() {
        val song =
            sampleEntry(
                id = "song-1",
                kind = EntryKind.SONG,
                title = "Paranoid Android",
                creator = "Radiohead",
                spotifyId = "spotify:track:abc123",
            )
        val album =
            sampleEntry(
                id = "album-1",
                kind = EntryKind.ALBUM,
                title = "OK Computer",
                creator = "Radiohead",
                spotifyId = "spotify:album:xyz789",
            )
        val book =
            sampleEntry(
                id = "book-1",
                kind = EntryKind.BOOK,
                title = "Dune",
                creator = "Frank Herbert",
            )

        val songCandidate = sampleRanked(song).toRankCandidate()
        val albumCandidate = sampleRanked(album).toRankCandidate()
        val bookCandidate = sampleRanked(book).toRankCandidate()

        assertNotNull(songCandidate.musicLaunchSnapshot)
        assertNotNull(albumCandidate.musicLaunchSnapshot)
        assertNull(bookCandidate.musicLaunchSnapshot)

        val songAction = resolveMusicLaunchAction(songCandidate.musicLaunchSnapshot!!)
        assertTrue(songAction is MainAction.PlayMusicTrack)
        val track = (songAction as MainAction.PlayMusicTrack).track
        assertEquals("Paranoid Android", track.trackTitle)
        assertEquals("Radiohead", track.artist)
        assertEquals("spotify:track:abc123", track.spotifyUri)

        val albumAction = resolveMusicLaunchAction(albumCandidate.musicLaunchSnapshot!!)
        assertTrue(albumAction is MainAction.LaunchCollectionDraw)
        assertEquals("OK Computer", (albumAction as MainAction.LaunchCollectionDraw).draw.title)
    }

    @Test
    fun `resolveEntryMusicLaunchAction handles songs albums and non-music entries`() {
        val song =
            sampleEntry(
                id = "song-2",
                kind = EntryKind.SONG,
                title = "Let Down",
                creator = "Radiohead",
            )
        val album =
            sampleEntry(
                id = "album-2",
                kind = EntryKind.ALBUM,
                title = "Kid A",
                creator = "Radiohead",
            )
        val movie =
            sampleEntry(
                id = "movie-1",
                kind = EntryKind.MOVIE,
                title = "Stalker",
                creator = "Andrei Tarkovsky",
            )

        assertTrue(resolveEntryMusicLaunchAction(song) is MainAction.PlayMusicTrack)
        assertTrue(resolveEntryMusicLaunchAction(album) is MainAction.LaunchCollectionDraw)
        assertNull(resolveEntryMusicLaunchAction(movie))
    }

    private fun sampleRanked(entry: CatalogEntryItem): RankedCatalogEntry =
        RankedCatalogEntry(
            entry = entry,
            rank = 1,
            mean = 0.0,
            variance = 1.0,
            scoreOutOfTen = 5.0,
            tier = 'B',
        )

    private fun sampleEntry(
        id: String,
        kind: EntryKind,
        title: String,
        creator: String,
        spotifyId: String? = null,
    ): CatalogEntryItem =
        CatalogEntryItem(
            id = id,
            kind = kind,
            title = title,
            creators = listOf(creator),
            url = null,
            publishedAt = null,
            releaseYear = 1997,
            summary = null,
            thumbnailUrl = null,
            identifiers =
                listOfNotNull(
                    spotifyId?.let { EntryIdentifierDto(scheme = "spotify", value = it) }
                ),
            metadataJson = "{}",
        )
}
