package com.grayvines.roche.core

import uniffi.roche_core.EntryIdentifier
import uniffi.roche_core_ffi.catalogChooseDeterministicEntryId
import uniffi.roche_core_ffi.catalogDeriveCollectionIdentity
import uniffi.roche_core_ffi.catalogFeedGuidIdentifierValue
import uniffi.roche_core_ffi.catalogNormalizeIdentifierScheme
import uniffi.roche_core_ffi.catalogNormalizeIdentifierValue
import uniffi.roche_core_ffi.catalogStripAlbumEditionSuffix
import uniffi.roche_core_ffi.externalCanonicalArxivAbstractUrl
import uniffi.roche_core_ffi.externalClassifyCatalogUrl
import uniffi.roche_core_ffi.externalExtractArxivId
import uniffi.roche_core_ffi.externalExtractHnItemId
import uniffi.roche_core_ffi.externalIdentifierDisplayLabel
import uniffi.roche_core_ffi.externalIdentifierUrl as ffiExternalIdentifierUrl
import uniffi.roche_core_ffi.externalIsValidArxivId
import uniffi.roche_core_ffi.externalSanitizeYoutubeMusicToken
import uniffi.roche_core_ffi.externalStripYoutubePlaylistPrefix
import uniffi.roche_core_ffi.externalValidateBrandedHttpsUrl

internal const val SCHEME_SPOTIFY = "spotify"
internal const val SCHEME_WIKIPEDIA = "wikipedia"
internal const val SCHEME_YOUTUBE_MUSIC = "youtube_music"
internal const val SCHEME_APPLE_MUSIC = "apple_music"
internal const val SCHEME_TIDAL = "tidal"
internal const val SCHEME_DEEZER = "deezer"
internal const val SCHEME_QOBUZ = "qobuz"
internal const val SCHEME_AMAZON_MUSIC = "amazon_music"
internal const val SCHEME_YOUTUBE = "youtube"
internal const val SCHEME_HACKER_NEWS = "hacker_news"
internal const val SCHEME_FEED_GUID = "feed_guid"
internal const val HACKER_NEWS_ITEM_URL_PREFIX = "https://news.ycombinator.com/item?id="

internal const val YT_MUSIC_ORIGIN = "https://music.youtube.com"
internal const val YT_MUSIC_BROWSE_PREFIX = "MPREb"
internal const val YT_MUSIC_OLAK_PREFIX = "OLAK5uy_"
internal const val YT_MUSIC_BROWSE_URL_PREFIX = "$YT_MUSIC_ORIGIN/browse/$YT_MUSIC_BROWSE_PREFIX"
internal const val YT_MUSIC_PLAYLIST_URL_PREFIX = "$YT_MUSIC_ORIGIN/playlist?list="
internal const val YT_MUSIC_OLAK_PLAYLIST_URL_PREFIX =
    "$YT_MUSIC_PLAYLIST_URL_PREFIX$YT_MUSIC_OLAK_PREFIX"
internal const val TIDAL_BROWSE_ALBUM_PREFIX = "https://tidal.com/browse/album/"
internal const val TIDAL_LISTEN_ALBUM_PREFIX = "https://listen.tidal.com/album/"

internal val WANT_TO_READ_BASE_SLUGS: Set<String> =
    setOf("read", "article", "articles", "paper", "papers")

internal const val SCHEME_DOI = "doi"
internal const val SCHEME_ARXIV = "arxiv"
internal const val SCHEME_ISBN = "isbn"
internal const val SCHEME_GOODREADS = "goodreads"
internal const val SCHEME_OPENLIBRARY = "openlibrary"
internal const val SCHEME_LETTERBOXD = "letterboxd"
internal const val SCHEME_IMDB = "imdb"
internal const val SCHEME_TMDB = "tmdb"
internal const val SCHEME_TMDB_MOVIE = "tmdb_movie"
internal const val SCHEME_TMDB_TV = "tmdb_tv"
internal const val SCHEME_STEAM = "steam"
internal const val SCHEME_IGDB = "igdb"
internal const val SCHEME_BANDCAMP = "bandcamp"
internal const val SCHEME_DISCOGS = "discogs"
internal const val SCHEME_RYM = "rym"
internal const val SCHEME_MUSICBRAINZ = "musicbrainz"
internal const val SCHEME_MUSICBRAINZ_RELEASE = "musicbrainz_release"
internal const val SCHEME_MUSICBRAINZ_RECORDING = "musicbrainz_recording"

internal const val CATALOG_YEAR_MIN = 1000
internal const val CATALOG_YEAR_MAX = 2100

internal data class ClassifiedCatalogUrl(
    val schemeKey: String,
    val sourceLabel: String,
    val isEnglishWikipedia: Boolean,
    val inferredKindWire: String?,
    val identifierScheme: String?,
    val identifierValue: String?,
    val wikipediaSlugTitle: String?,
)

internal fun classifyCatalogUrl(rawUrl: String): ClassifiedCatalogUrl? =
    externalClassifyCatalogUrl(rawUrl)?.let { c ->
        ClassifiedCatalogUrl(
            schemeKey = c.schemeKey,
            sourceLabel = c.sourceLabel,
            isEnglishWikipedia = c.isEnglishWikipedia,
            inferredKindWire = c.inferredKind,
            identifierScheme = c.identifierScheme,
            identifierValue = c.identifierValue,
            wikipediaSlugTitle = c.wikipediaSlugTitle,
        )
    }

internal fun parseCreatorsCsv(raw: String): List<String> =
    raw.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct()

internal fun validateCatalogReleaseYear(year: Int): Int {
    require(year in CATALOG_YEAR_MIN..CATALOG_YEAR_MAX) {
        "Year must be between $CATALOG_YEAR_MIN and $CATALOG_YEAR_MAX"
    }
    return year
}

internal data class DerivedCollectionId(
    val slug: String,
    val collectionId: String,
)

internal fun feedGuidIdentifierValue(feedId: String, rawGuid: String?): String? =
    catalogFeedGuidIdentifierValue(feedId, rawGuid)

internal fun normalizeIdentifierScheme(rawScheme: String): String =
    catalogNormalizeIdentifierScheme(rawScheme)

internal fun normalizeIdentifierValueRaw(
    kindWireValue: String,
    scheme: String,
    rawValue: String,
): String = catalogNormalizeIdentifierValue(kindWireValue, scheme, rawValue)

internal fun isValidArxivId(candidate: String): Boolean = externalIsValidArxivId(candidate)

internal fun validateBrandedHttpsUrlForScheme(scheme: String, raw: String): String? =
    externalValidateBrandedHttpsUrl(scheme, raw)

internal fun extractArxivIdentifier(urlOrId: String): String? = externalExtractArxivId(urlOrId)

internal fun canonicalArxivAbstractUrl(url: String): String? =
    externalCanonicalArxivAbstractUrl(url)

internal fun buildYoutubeMusicAlbumUrl(rawIdOrUrl: String): String =
    resolveYoutubeMusicAlbumUrl(rawIdOrUrl).orEmpty()

internal fun resolveYoutubeMusicAlbumUrl(rawIdOrUrl: String): String? =
    ffiExternalIdentifierUrl(SCHEME_YOUTUBE_MUSIC, rawIdOrUrl, null)

internal fun sanitizeYoutubeMusicToken(raw: String): String = externalSanitizeYoutubeMusicToken(raw)

internal fun stripYoutubePlaylistPrefix(id: String): String = externalStripYoutubePlaylistPrefix(id)

internal fun deriveCollectionIdentity(
    title: String,
    roleWireValue: String,
): DerivedCollectionId? =
    catalogDeriveCollectionIdentity(title, roleWireValue)?.let { derived ->
        DerivedCollectionId(slug = derived.slug, collectionId = derived.collectionId)
    }

internal fun externalIdentifierUrl(
    scheme: String,
    value: String,
    entryKind: String? = null,
): String? = ffiExternalIdentifierUrl(scheme, value, entryKind)

internal fun extractHackerNewsItemId(raw: String): String? = externalExtractHnItemId(raw)

internal fun externalIdentifierLabel(scheme: String): String =
    externalIdentifierDisplayLabel(scheme)

internal fun stripAlbumEditionSuffix(rawTitle: String): String =
    catalogStripAlbumEditionSuffix(rawTitle)

internal fun chooseDeterministicEntryIdRaw(
    explicitId: String?,
    kindWireValue: String,
    title: String,
    creators: List<String>,
    identifiers: List<Pair<String, String>>,
): String =
    catalogChooseDeterministicEntryId(
        explicitId = explicitId,
        kind = kindWireValue,
        title = title,
        creators = creators,
        identifiers = identifiers.map { (scheme, value) -> EntryIdentifier(scheme, value) },
    )
