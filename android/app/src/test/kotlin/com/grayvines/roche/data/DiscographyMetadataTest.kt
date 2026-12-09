package com.grayvines.roche.data

import com.grayvines.roche.data.catalog.ArtistLibraryAlbum
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.extractReleaseType
import com.grayvines.roche.data.catalog.normalizeDiscographyTitleKey
import com.grayvines.roche.model.EntryIdentifierDto
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.catalog.parseCatalogDetailMetadata
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DiscographyMetadataTest {
    @Test
    fun `extractReleaseType uses explicit metadata and falls back to title classification`() {
        assertEquals("ep", extractReleaseType("""{"release_type":"ep"}""", "Telluric"))
        assertEquals("ep", extractReleaseType("{}", "Into the Flame - EP"))
        assertEquals("ep", extractReleaseType("{}", "Into the Flame - EP (Deluxe Edition)"))
        assertEquals("single", extractReleaseType("{}", "Brother - Single"))
        assertEquals("live", extractReleaseType("{}", "Telluric (Live)"))
        assertEquals("compilation", extractReleaseType("{}", "Greatest Hits"))
        assertEquals("album", extractReleaseType("{}", "Groove (Lively Mix)"))
        assertEquals("album", extractReleaseType("{}", "Kind of Blue"))
    }

    @Test
    fun `normalizeDiscographyTitleKey folds editions, diacritics, ampersands, and leading the`() {
        assertEquals(
            "kind of blue",
            normalizeDiscographyTitleKey("Kind of Blue (Legacy Edition) - 2019 Remaster"),
        )
        assertEquals("elan", normalizeDiscographyTitleKey("Élan (Deluxe Edition)"))
        assertEquals("bends", normalizeDiscographyTitleKey("The Bends"))
        assertEquals("simon and garfunkel", normalizeDiscographyTitleKey("Simon & Garfunkel - EP"))
    }

    @Test
    fun `parseCatalogDetailMetadata dedups by apple music id and typed normalized key`() {
        val meta =
            """{"discography":[""" +
                """{"title":"Telluric","release_year":2016,"release_type":"album","apple_music_id":"501"},""" +
                """{"title":"Telluric","release_year":2016,"release_type":"single","apple_music_id":"502"},""" +
                """{"title":"Into the Flame","release_year":2011,"release_type":"ep","apple_music_id":"503"},""" +
                """{"title":"Everything's Fine","release_year":2023,"release_type":"album","apple_music_id":"504"}""" +
                """]}"""
        val artist = sampleEntry("art-1", EntryKind.ARTIST, "Matt Corby", metadataJson = meta)
        val ownedAlbum =
            ArtistLibraryAlbum(
                entry =
                    sampleEntry(
                        id = "alb-1",
                        kind = EntryKind.ALBUM,
                        title = "Telluric (Deluxe Edition)",
                        year = 2016,
                        identifiers = listOf(EntryIdentifierDto("apple_music", "501")),
                    ),
                tier = 'A',
            )
        val ownedEp =
            ArtistLibraryAlbum(
                entry = sampleEntry("ep-1", EntryKind.ALBUM, "Into the Flame - EP", year = 2011),
                tier = null,
            )

        val parsed = parseCatalogDetailMetadata(artist, listOf(ownedAlbum, ownedEp))
        assertEquals(2, parsed.externalDiscography.size)
        assertEquals("Telluric", parsed.externalDiscography[0].title)
        assertEquals("single", parsed.externalDiscography[0].releaseType)
        assertEquals("Everything's Fine", parsed.externalDiscography[1].title)
        assertEquals("album", parsed.externalDiscography[1].releaseType)
    }

    private fun sampleEntry(
        id: String,
        kind: EntryKind,
        title: String,
        year: Int? = null,
        identifiers: List<EntryIdentifierDto> = emptyList(),
        metadataJson: String = "{}",
    ): CatalogEntryItem =
        CatalogEntryItem(
            id = id,
            kind = kind,
            title = title,
            creators = if (kind == EntryKind.ALBUM) listOf("Matt Corby") else emptyList(),
            url = null,
            releaseYear = year,
            publishedAt = null,
            summary = null,
            thumbnailUrl = null,
            identifiers = identifiers,
            metadataJson = metadataJson,
        )
}
