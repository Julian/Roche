package com.grayvines.roche.core

import java.net.URI
import java.util.Locale
import uniffi.roche_core_ffi.externalCanonicalArxivAbstractUrl
import uniffi.roche_core_ffi.externalExtractArxivId
import uniffi.roche_core_ffi.externalExtractHnItemId
import uniffi.roche_core_ffi.externalIdentifierDisplayLabel
import uniffi.roche_core_ffi.externalIdentifierUrl as ffiExternalIdentifierUrl
import uniffi.roche_core_ffi.externalIsValidArxivId
import uniffi.roche_core_ffi.externalSanitizeYoutubeMusicToken
import uniffi.roche_core_ffi.externalStripYoutubePlaylistPrefix
import uniffi.roche_core_ffi.externalValidateBrandedHttpsUrl

internal val EDITION_KEYWORDS: List<String> =
    listOf(
        "deluxe",
        "standard",
        "remaster",
        "remastered",
        "expanded",
        "special",
        "limited",
        "anniversary",
        "bonus",
        "edition",
        "version",
        "reissue",
        "explicit",
        "clean",
        "remasters",
    )

internal const val SCHEME_SPOTIFY = "spotify"
internal const val SCHEME_WIKIPEDIA = "wikipedia"
internal const val SCHEME_YOUTUBE_MUSIC = "youtube_music"
internal const val SCHEME_APPLE_MUSIC = "apple_music"
internal const val SCHEME_TIDAL = "tidal"
internal const val SCHEME_DEEZER = "deezer"
internal const val SCHEME_QOBUZ = "qobuz"
internal const val SCHEME_AMAZON_MUSIC = "amazon_music"
internal const val SCHEME_BANDCAMP = "bandcamp"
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
internal const val SCHEME_ISRC = "isrc"
private const val ROLE_LIST = "list"
private const val ROLE_WANT = "want"
private const val WANT_SLUG_PREFIX = "want:"
private const val SCHEME_FEED_URL = "feed_url"
private const val SCHEME_TMDB_MOVIE = "tmdb_movie"
private const val SCHEME_TMDB_TV = "tmdb_tv"
private const val SCHEME_OPENLIBRARY = "openlibrary"
private const val SCHEME_MUSICBRAINZ_RELEASE = "musicbrainz_release"
private const val SCHEME_MUSICBRAINZ_ARTIST = "musicbrainz_artist"
private const val SCHEME_MUSICBRAINZ_RECORDING = "musicbrainz_recording"
private const val SCHEME_IGDB = "igdb"
private const val ENTITY_ALBUM = "album"
private const val ENTITY_ARTIST = "artist"
private const val ENTITY_TRACK = "track"
private const val ENTITY_EPISODE = "episode"
private const val SPOTIFY_URI_PREFIX = "spotify:"
private const val SPOTIFY_PLAYLIST = "playlist"

internal data class DerivedCollectionId(
    val slug: String,
    val collectionId: String,
)

internal val PREFERRED_IDENTIFIER_SCHEMES: List<String> =
    listOf(
        SCHEME_SPOTIFY,
        SCHEME_MUSICBRAINZ_RELEASE,
        SCHEME_MUSICBRAINZ_RECORDING,
        SCHEME_MUSICBRAINZ_ARTIST,
        "imdb",
        SCHEME_TMDB_MOVIE,
        SCHEME_TMDB_TV,
        SCHEME_ISBN,
        SCHEME_OPENLIBRARY,
        SCHEME_IGDB,
        SCHEME_ARXIV,
        SCHEME_DOI,
        SCHEME_WIKIPEDIA,
        SCHEME_FEED_URL,
        "url",
    )

private val SPOTIFY_ENTITY_TYPES: Set<String> =
    setOf(ENTITY_ALBUM, ENTITY_TRACK, ENTITY_ARTIST, ENTITY_EPISODE, "show", SPOTIFY_PLAYLIST)

private val NON_SLUG_REGEX = Regex("[^a-z0-9]+")

private const val MIN_SPOTIFY_URI_PARTS = 2
private const val SPOTIFY_USER_PLAYLIST_PARTS = 4
private const val SPOTIFY_PLAYLIST_ID_INDEX = 3
private const val MIN_IMDB_TOKEN_LENGTH = 4
private const val IMDB_PREFIX_LENGTH = 2
private const val MAX_FEED_GUID_LENGTH = 512

internal fun feedGuidIdentifierValue(feedId: String, rawGuid: String?): String? {
    val cleanFeedId = feedId.trim()
    val trimmedGuid = rawGuid?.trim().orEmpty()
    if (
        cleanFeedId.isEmpty() || trimmedGuid.isEmpty() || trimmedGuid.length > MAX_FEED_GUID_LENGTH
    ) {
        return null
    }
    return "$cleanFeedId:$trimmedGuid"
}

internal fun normalizeIdentifierScheme(rawScheme: String): String =
    rawScheme.trim().lowercase(Locale.ROOT).replace('-', '_')

internal fun normalizeIdentifierValueRaw(
    kindWireValue: String,
    scheme: String,
    rawValue: String,
): String {
    val trimmed = rawValue.trim()
    if (trimmed.isEmpty()) return ""
    val normalizedScheme = normalizeIdentifierScheme(scheme)
    return when (normalizedScheme) {
        "url",
        SCHEME_FEED_URL -> canonicalizeSyncUrl(trimmed)
        "slug",
        "tag" -> trimmed.lowercase(Locale.ROOT)
        else -> normalizeTypedIdentifier(kindWireValue, normalizedScheme, trimmed)
    }
}

private val MUSICBRAINZ_SCHEME_SEGMENTS: Map<String, String> =
    mapOf(
        SCHEME_MUSICBRAINZ_RECORDING to "recording",
        SCHEME_MUSICBRAINZ_RELEASE to "release",
        SCHEME_MUSICBRAINZ_ARTIST to "artist",
    )

private val OPTIONAL_STRING_NORMALIZERS: Map<String, (String) -> String?> =
    mapOf(
        SCHEME_ARXIV to ::extractArxivIdentifier,
        SCHEME_DOI to ::normalizeDoi,
        SCHEME_ISBN to ::normalizeIsbn,
        SCHEME_ISRC to ::normalizeIsrc,
        SCHEME_HACKER_NEWS to ::extractHackerNewsItemId,
    )

private fun normalizeTypedIdentifier(
    kindWireValue: String,
    normalizedScheme: String,
    trimmed: String,
): String =
    when {
        normalizedScheme in MUSICBRAINZ_SCHEME_SEGMENTS ->
            normalizeMusicBrainzId(trimmed, MUSICBRAINZ_SCHEME_SEGMENTS.getValue(normalizedScheme))
                ?: trimmed
        normalizedScheme in OPTIONAL_STRING_NORMALIZERS ->
            OPTIONAL_STRING_NORMALIZERS.getValue(normalizedScheme)(trimmed) ?: trimmed
        normalizedScheme == SCHEME_SPOTIFY -> normalizeSpotifyIdentifier(kindWireValue, trimmed)
        normalizedScheme == "imdb" -> normalizeImdbIdentifier(trimmed)
        normalizedScheme == SCHEME_WIKIPEDIA -> normalizeWikipediaIdentifier(trimmed)
        else -> trimmed
    }

internal fun extractSpotifyEntityAndId(raw: String): Pair<String, String>? {
    val trimmed = raw.trim()
    return extractSpotifyFromColonUri(trimmed) ?: extractSpotifyFromWebUrl(trimmed)
}

private fun extractSpotifyFromColonUri(raw: String): Pair<String, String>? {
    if (!raw.startsWith(SPOTIFY_URI_PREFIX)) return null
    val parts = raw.removePrefix(SPOTIFY_URI_PREFIX).split(':').filter { it.isNotEmpty() }
    return when {
        parts.size >= SPOTIFY_USER_PLAYLIST_PARTS &&
            parts[0].equals("user", ignoreCase = true) &&
            parts[2].equals(SPOTIFY_PLAYLIST, ignoreCase = true) ->
            SPOTIFY_PLAYLIST to parts[SPOTIFY_PLAYLIST_ID_INDEX]
        parts.size >= MIN_SPOTIFY_URI_PARTS -> parts[0].lowercase(Locale.ROOT) to parts[1]
        else -> null
    }
}

private fun extractSpotifyFromWebUrl(raw: String): Pair<String, String>? {
    val uri = parseLenientUri(raw) ?: return null
    val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
    if (host != "open.spotify.com" && host != "play.spotify.com") return null
    val segments = uri.rawPath.orEmpty().split('/').filter { it.isNotEmpty() }
    if (segments.size < MIN_ENTITY_PATH_SEGMENTS) return null
    val entity = segments[segments.size - 2].lowercase(Locale.ROOT)
    val ident = segments.last()
    return if (entity in SPOTIFY_ENTITY_TYPES && ident.isNotEmpty()) {
        entity to ident
    } else {
        null
    }
}

private fun normalizeSpotifyIdentifier(kindWireValue: String, raw: String): String {
    val parsed = extractSpotifyEntityAndId(raw)
    return when {
        parsed != null -> "$SPOTIFY_URI_PREFIX${parsed.first}:${parsed.second}"
        raw.startsWith(SPOTIFY_URI_PREFIX) -> raw
        else -> formatBareSpotifyIdentifier(kindWireValue, raw)
    }
}

private fun formatBareSpotifyIdentifier(kindWireValue: String, raw: String): String {
    val defaultEntity =
        when (kindWireValue.trim().lowercase(Locale.ROOT)) {
            ENTITY_ALBUM -> ENTITY_ALBUM
            "song" -> ENTITY_TRACK
            ENTITY_ARTIST -> ENTITY_ARTIST
            "podcast_episode" -> ENTITY_EPISODE
            "podcast" -> "show"
            else -> null
        }
    return if (defaultEntity != null && !raw.contains(':') && !raw.contains('/')) {
        "$SPOTIFY_URI_PREFIX$defaultEntity:$raw"
    } else {
        raw
    }
}

private const val ISRC_LENGTH = 12
private const val ISRC_COUNTRY_LEN = 2
private const val ISRC_REGISTRANT_END = 5
private const val MBID_UUID_LENGTH = 36
private const val MBID_DASH_1 = 8
private const val MBID_DASH_2 = 13
private const val MBID_DASH_3 = 18
private const val MBID_DASH_4 = 23
private const val MIN_ENTITY_PATH_SEGMENTS = 2

private fun normalizeIsrc(raw: String): String? {
    val trimmed = raw.trim()
    val body =
        when {
            trimmed.startsWith("urn:isrc:", ignoreCase = true) ->
                trimmed.substring("urn:isrc:".length)
            trimmed.startsWith("isrc:", ignoreCase = true) -> trimmed.substring("isrc:".length)
            else -> trimmed
        }
    val cleaned =
        buildString(ISRC_LENGTH) {
            for (ch in body) {
                if (ch == '-' || ch == ' ' || ch == '\t') continue
                if (!ch.isAsciiAlphanumeric()) return null
                append(ch.uppercaseChar())
            }
        }
    if (cleaned.length != ISRC_LENGTH) return null
    val valid =
        cleaned.substring(0, ISRC_COUNTRY_LEN).all { it in 'A'..'Z' } &&
            cleaned.substring(ISRC_COUNTRY_LEN, ISRC_REGISTRANT_END).all {
                it.isAsciiAlphanumeric()
            } &&
            cleaned.substring(ISRC_REGISTRANT_END).all { it in '0'..'9' }
    return if (valid) cleaned else null
}

private fun isValidMusicBrainzUuid(candidate: String): Boolean {
    if (candidate.length != MBID_UUID_LENGTH) return false
    for (idx in candidate.indices) {
        val ch = candidate[idx]
        val ok =
            when (idx) {
                MBID_DASH_1,
                MBID_DASH_2,
                MBID_DASH_3,
                MBID_DASH_4 -> ch == '-'
                else -> ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'
            }
        if (!ok) return false
    }
    return true
}

private fun normalizeMusicBrainzId(raw: String, entitySegment: String): String? {
    val trimmed = raw.trim()
    if (isValidMusicBrainzUuid(trimmed)) return trimmed.lowercase(Locale.ROOT)
    val uri = parseLenientUri(trimmed) ?: return null
    val scheme = uri.scheme?.lowercase(Locale.ROOT)
    if (scheme != "http" && scheme != "https") return null
    val host = uri.host?.trimEnd('.')?.lowercase(Locale.ROOT) ?: return null
    if (host != "musicbrainz.org" && host != "www.musicbrainz.org") return null
    val segments = uri.rawPath.orEmpty().split('/').filter { it.isNotEmpty() }
    if (segments.size < MIN_ENTITY_PATH_SEGMENTS) return null
    val seg = segments[0]
    val id = segments[1]
    return if (seg.equals(entitySegment, ignoreCase = true) && isValidMusicBrainzUuid(id)) {
        id.lowercase(Locale.ROOT)
    } else {
        null
    }
}

private fun Char.isAsciiAlphanumeric(): Boolean =
    this in '0'..'9' || this in 'a'..'z' || this in 'A'..'Z'

private fun normalizeImdbIdentifier(raw: String): String {
    val tokens = raw.split(Regex("[^A-Za-z0-9]+"))
    val match = tokens.firstOrNull { token ->
        token.length >= MIN_IMDB_TOKEN_LENGTH &&
            token.startsWith("tt", ignoreCase = true) &&
            token.substring(IMDB_PREFIX_LENGTH).all { it in '0'..'9' }
    }
    return if (match != null) "tt${match.substring(IMDB_PREFIX_LENGTH)}" else raw
}

internal fun isWikipediaHost(host: String): Boolean {
    val clean = host.trim().trimEnd('.').lowercase(Locale.ROOT)
    return clean == "wikipedia.org" || clean.endsWith(".wikipedia.org")
}

internal fun isValidArxivId(candidate: String): Boolean = externalIsValidArxivId(candidate)

internal fun validateBrandedHttpsUrlForScheme(scheme: String, raw: String): String? =
    externalValidateBrandedHttpsUrl(scheme, raw)

private fun normalizeWikipediaIdentifier(raw: String): String {
    val wikiSlug =
        parseLenientUri(raw)
            ?.takeIf { uri -> uri.host?.let(::isWikipediaHost) == true }
            ?.rawPath
            ?.takeIf { it.startsWith("/wiki/") }
            ?.removePrefix("/wiki/")
            ?.let(::decodePercentUtf8)
            ?.trim('/')
            ?.replace(' ', '_')
            ?.takeIf { it.isNotEmpty() }
    return wikiSlug ?: decodePercentUtf8(raw).replace(' ', '_')
}

internal fun extractArxivIdentifier(urlOrId: String): String? = externalExtractArxivId(urlOrId)

internal fun canonicalArxivAbstractUrl(url: String): String? =
    externalCanonicalArxivAbstractUrl(url)

private fun parseLenientUri(raw: String): URI? = runCatching {
    URI(raw.trim().replace(" ", "%20"))
}
    .getOrNull()

internal fun buildYoutubeMusicAlbumUrl(rawIdOrUrl: String): String =
    resolveYoutubeMusicAlbumUrl(rawIdOrUrl).orEmpty()

internal fun resolveYoutubeMusicAlbumUrl(rawIdOrUrl: String): String? =
    ffiExternalIdentifierUrl(SCHEME_YOUTUBE_MUSIC, rawIdOrUrl, null)

internal fun sanitizeYoutubeMusicToken(raw: String): String = externalSanitizeYoutubeMusicToken(raw)

internal fun stripYoutubePlaylistPrefix(id: String): String = externalStripYoutubePlaylistPrefix(id)

internal fun slugifyTitle(raw: String): String =
    raw.trim().lowercase(Locale.ROOT).replace(NON_SLUG_REGEX, "_").trim('_')

internal fun deriveCollectionIdentity(
    title: String,
    roleWireValue: String,
): DerivedCollectionId? {
    val cleanTitle = title.trim()
    val normRole = roleWireValue.trim().lowercase(Locale.ROOT)
    val validRole = normRole == ROLE_LIST || normRole == ROLE_WANT
    val baseSlug =
        if (cleanTitle.isEmpty() || !validRole) {
            ""
        } else {
            val hasWantPrefix =
                normRole == ROLE_WANT && cleanTitle.startsWith(WANT_SLUG_PREFIX, ignoreCase = true)
            val slugSource =
                if (hasWantPrefix) cleanTitle.substring(WANT_SLUG_PREFIX.length) else cleanTitle
            slugifyTitle(slugSource)
        }
    if (baseSlug.isEmpty()) return null
    return if (normRole == ROLE_WANT) {
        val fullSlug =
            if (baseSlug in WANT_TO_READ_BASE_SLUGS) {
                WANT_TO_READ_SLUG
            } else {
                "$WANT_SLUG_PREFIX$baseSlug"
            }
        DerivedCollectionId(slug = fullSlug, collectionId = systemCollectionUuid(fullSlug))
    } else {
        DerivedCollectionId(
            slug = baseSlug,
            collectionId = systemCollectionUuid("custom:$baseSlug"),
        )
    }
}

internal fun externalIdentifierUrl(
    scheme: String,
    value: String,
    entryKind: String? = null,
): String? = ffiExternalIdentifierUrl(scheme, value, entryKind)

internal fun extractHackerNewsItemId(raw: String): String? = externalExtractHnItemId(raw)

internal fun externalIdentifierLabel(scheme: String): String =
    externalIdentifierDisplayLabel(scheme)

/**
 * Strips trailing bracketed/parenthesized edition suffixes (`(Deluxe Edition)`, `[2019 Remaster]`)
 * using whole-word keyword matching while preserving `(Live)`, `(Cleaning)`, `(Subversion)`, and
 * `" - ..."` subtitles.
 */
internal fun stripAlbumEditionSuffix(rawTitle: String): String {
    var cur = rawTitle.trim()
    while (cur.isNotEmpty()) {
        val next = stripTrailingEditionGroupOnce(cur) ?: break
        cur = next
    }
    return cur
}

private fun stripTrailingEditionGroupOnce(cur: String): String? {
    val closeCh = cur.last()
    val openCh =
        when (closeCh) {
            ')' -> '('
            ']' -> '['
            else -> return null
        }
    val withoutClose = cur.substring(0, cur.length - 1)
    val openIdx = withoutClose.lastIndexOf(openCh)
    if (openIdx <= 0) return null
    val inner = withoutClose.substring(openIdx + 1)
    val hasNestedBracket = inner.any { it == '(' || it == ')' || it == '[' || it == ']' }
    val hasEditionWord =
        !hasNestedBracket &&
            inner.split(Regex("[^\\p{L}\\p{N}]+")).any { word ->
                word.isNotEmpty() && word.lowercase(Locale.ROOT) in EDITION_KEYWORDS
            }
    val prefix = withoutClose.substring(0, openIdx).trimEnd()
    return if (hasEditionWord && prefix.isNotEmpty()) prefix else null
}

/** Selects a canonical deterministic UUID for a catalog entry across Rust and Kotlin. */
internal fun chooseDeterministicEntryIdRaw(
    explicitId: String?,
    kindWireValue: String,
    title: String,
    creators: List<String>,
    identifiers: List<Pair<String, String>>,
): String {
    val cleanExplicit = explicitId?.trim()?.takeIf { it.isNotEmpty() }
    if (cleanExplicit != null) return cleanExplicit

    val preferredIdent = findPreferredIdentifierPair(identifiers)
    if (preferredIdent != null) {
        return deterministicCatalogEntryId(
            kindWireValue,
            preferredIdent.first,
            preferredIdent.second,
        )
    }

    val normalizedTitle =
        if (kindWireValue.equals(ENTITY_ALBUM, ignoreCase = true)) {
            stripAlbumEditionSuffix(title)
        } else {
            title.trim()
        }
    val primaryCreator = creators.map { it.trim() }.firstOrNull { it.isNotEmpty() }
    val titleKey =
        if (primaryCreator == null) {
            normalizedTitle.lowercase(Locale.ROOT)
        } else {
            "${primaryCreator.lowercase(Locale.ROOT)}\u0000${normalizedTitle.lowercase(Locale.ROOT)}"
        }
    return deterministicTitleEntryId(kindWireValue, titleKey)
}

private fun findPreferredIdentifierPair(
    identifiers: List<Pair<String, String>>
): Pair<String, String>? {
    for (preferred in PREFERRED_IDENTIFIER_SCHEMES) {
        val match =
            identifiers
                .filter { it.first == preferred && it.second.trim().isNotEmpty() }
                .minByOrNull { it.second }
        if (match != null) return match
    }
    return identifiers
        .filter { it.first.trim().isNotEmpty() && it.second.trim().isNotEmpty() }
        .minWithOrNull(compareBy<Pair<String, String>> { it.first }.thenBy { it.second })
}
