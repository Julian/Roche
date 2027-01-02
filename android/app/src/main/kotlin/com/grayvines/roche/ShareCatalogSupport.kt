package com.grayvines.roche

import android.content.Intent
import com.grayvines.roche.core.CATALOG_YEAR_MAX
import com.grayvines.roche.core.CATALOG_YEAR_MIN
import com.grayvines.roche.core.SCHEME_AMAZON_MUSIC
import com.grayvines.roche.core.SCHEME_APPLE_MUSIC
import com.grayvines.roche.core.SCHEME_ARXIV
import com.grayvines.roche.core.SCHEME_BANDCAMP
import com.grayvines.roche.core.SCHEME_DEEZER
import com.grayvines.roche.core.SCHEME_DISCOGS
import com.grayvines.roche.core.SCHEME_DOI
import com.grayvines.roche.core.SCHEME_GOODREADS
import com.grayvines.roche.core.SCHEME_IGDB
import com.grayvines.roche.core.SCHEME_IMDB
import com.grayvines.roche.core.SCHEME_ISBN
import com.grayvines.roche.core.SCHEME_LETTERBOXD
import com.grayvines.roche.core.SCHEME_MUSICBRAINZ
import com.grayvines.roche.core.SCHEME_MUSICBRAINZ_RECORDING
import com.grayvines.roche.core.SCHEME_MUSICBRAINZ_RELEASE
import com.grayvines.roche.core.SCHEME_OPENLIBRARY
import com.grayvines.roche.core.SCHEME_QOBUZ
import com.grayvines.roche.core.SCHEME_RYM
import com.grayvines.roche.core.SCHEME_SPOTIFY
import com.grayvines.roche.core.SCHEME_STEAM
import com.grayvines.roche.core.SCHEME_TIDAL
import com.grayvines.roche.core.SCHEME_TMDB
import com.grayvines.roche.core.SCHEME_TMDB_MOVIE
import com.grayvines.roche.core.SCHEME_TMDB_TV
import com.grayvines.roche.core.SCHEME_WIKIPEDIA
import com.grayvines.roche.core.SCHEME_YOUTUBE_MUSIC
import com.grayvines.roche.core.WANT_TO_READ_TITLE
import com.grayvines.roche.core.canonicalYoutubeWatchUrl
import com.grayvines.roche.core.classifyCatalogUrl
import com.grayvines.roche.core.extractCleanDomain
import com.grayvines.roche.core.extractHostTitle
import com.grayvines.roche.core.extractYoutubeVideoId
import com.grayvines.roche.core.isHttpOrHttpsUrl
import com.grayvines.roche.core.isSyncableItemUrl
import com.grayvines.roche.core.normalizeWhitespace
import com.grayvines.roche.core.parseCreatorsCsv
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.core.truncatePlainTextByCodePoints
import com.grayvines.roche.core.validateCatalogReleaseYear
import com.grayvines.roche.data.CatalogShareSaveRequest
import com.grayvines.roche.data.catalog.UpsertCatalogEntryInput
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryIdentifierDto
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.inferContentType
import com.grayvines.roche.model.toEntryKind
import java.util.Locale
import uniffi.roche_core.ClassifiedCatalogUrl

internal data class ShareCatalogUrlAnalysis(
    val normalizedUrl: String,
    val sourceLabel: String,
    val isCatalogOrWikiUrl: Boolean,
    val isEnglishWikipedia: Boolean = false,
    val inferredKind: EntryKind? = null,
    val inferredYear: Int? = null,
    val cleanedTitle: String? = null,
    val identifier: EntryIdentifierDto? = null,
)

internal data class ShareCatalogDraft(
    val initialKind: EntryKind,
    val initialTitle: String,
    val initialYear: Int? = null,
    val sharedUrl: String? = null,
    val urlAnalysis: ShareCatalogUrlAnalysis? = null,
    val defaultAttachUrl: Boolean = false,
)

internal data class ShareCatalogSubmission(
    val kind: EntryKind,
    val title: String,
    val creatorsCsv: String = "",
    val releaseYear: Int? = null,
    val addToWant: Boolean = true,
    val status: ConsumptionStatus = ConsumptionStatus.CONSUMED,
    val notes: String = "",
    val attachUrl: Boolean = false,
    val urlInput: String = "",
)

internal fun extractCatalogShareDraftFromIntent(intent: Intent?): ShareCatalogDraft? {
    val raw = readRawShareIntentData(intent) ?: return null
    return extractCatalogShareDraft(
        action = raw.action,
        mimeType = raw.mimeType,
        extraText = raw.extraText,
        extraHtmlText = raw.extraHtmlText,
        extraSubject = raw.extraSubject,
        extraTitle = raw.extraTitle,
        clipText = raw.clipText,
        clipUri = raw.clipUri,
        originatingUri = raw.originatingUri,
        dataUri = raw.dataUri,
    )
}

internal fun extractCatalogShareDraft(
    action: String?,
    mimeType: String?,
    extraText: String? = null,
    extraHtmlText: String? = null,
    extraSubject: String? = null,
    extraTitle: String? = null,
    clipText: String? = null,
    clipUri: String? = null,
    originatingUri: String? = null,
    dataUri: String? = null,
): ShareCatalogDraft? {
    if (!isSupportedTextShareMime(action, mimeType)) return null
    val urlPayload =
        extractSharedContent(
            action = action,
            mimeType = mimeType,
            extraText = extraText,
            extraHtmlText = extraHtmlText,
            extraSubject = extraSubject,
            extraTitle = extraTitle,
            clipText = clipText,
            clipUri = clipUri,
            originatingUri = originatingUri,
            dataUri = dataUri,
        )
    if (urlPayload != null) {
        val safeRawTitle = urlPayload.title?.let(::sanitizeExtractedTitle)
        val analysis = analyzeCatalogShareUrl(urlPayload.url, safeRawTitle)
        val initialKind =
            analysis.inferredKind?.takeIf { it in EntryKind.shareCatalogKinds } ?: EntryKind.BOOK
        val title = analysis.cleanedTitle ?: safeRawTitle.orEmpty()
        return ShareCatalogDraft(
            initialKind = initialKind,
            initialTitle = title,
            initialYear = analysis.inferredYear,
            sharedUrl = analysis.normalizedUrl,
            urlAnalysis = analysis,
            defaultAttachUrl = shouldAttachCatalogShareUrlByDefault(initialKind, analysis),
        )
    }
    val plainTitle =
        extractPlainTextShareTitle(
            extraText = extraText,
            clipText = clipText,
            extraSubject = extraSubject,
            extraTitle = extraTitle,
        ) ?: return null
    return ShareCatalogDraft(
        initialKind = EntryKind.BOOK,
        initialTitle = plainTitle,
        sharedUrl = null,
        urlAnalysis = null,
        defaultAttachUrl = false,
    )
}

internal fun shouldAttachCatalogShareUrlByDefault(
    kind: EntryKind,
    analysis: ShareCatalogUrlAnalysis?,
): Boolean = analysis != null && (kind.isReaderOpenable || analysis.isCatalogOrWikiUrl)

internal fun normalizeCatalogShareUrlInput(rawInput: String): String {
    val trimmed = rawInput.trim()
    return when {
        trimmed.isEmpty() -> trimmed
        isHttpOrHttpsUrl(trimmed) || "://" in trimmed -> trimmed
        else -> "https://$trimmed"
    }
}

internal fun analyzeCatalogShareUrl(
    rawUrl: String,
    rawTitle: String? = null,
): ShareCatalogUrlAnalysis {
    val cleanUrl = normalizeCatalogShareUrlInput(rawUrl)
    val cleanTitle = rawTitle?.let(::sanitizeExtractedTitle)
    val classified = classifyCatalogUrl(cleanUrl)
    return if (classified != null) {
        buildClassifiedAnalysis(cleanUrl, classified, cleanTitle)
    } else {
        analyzeWebContentUrl(cleanUrl, cleanTitle)
    }
}

internal fun buildCatalogShareUpsertInput(
    submission: ShareCatalogSubmission
): Result<UpsertCatalogEntryInput> = runCatching {
    val cleanTitle = submission.title.trim()
    require(cleanTitle.isNotEmpty()) { "Enter a title" }
    val creators = parseCreatorsCsv(submission.creatorsCsv)
    val releaseYear = submission.releaseYear?.let(::validateCatalogReleaseYear)
    val (attachedUrl, attachedIdentifiers) =
        resolveSubmittedShareUrlAndIdentifiers(
            kind = submission.kind,
            attachUrl = submission.attachUrl,
            rawUrlInput = submission.urlInput,
        )
    UpsertCatalogEntryInput(
        kind = submission.kind,
        title = cleanTitle,
        creators = creators,
        url = attachedUrl,
        releaseYear = releaseYear,
        identifiers = attachedIdentifiers,
    )
}

internal fun buildCatalogShareSaveRequest(
    submission: ShareCatalogSubmission
): Result<CatalogShareSaveRequest> =
    buildCatalogShareUpsertInput(submission).map { input ->
        CatalogShareSaveRequest(
            input = input,
            addToWant = submission.addToWant,
            status = submission.status,
            notes = submission.notes.trim().takeIf { it.isNotEmpty() },
        )
    }

internal fun clipShareToastTitle(rawTitle: String): String =
    truncatePlainTextByCodePoints(stripInlineMathDelimiters(rawTitle).trim(), SHARE_TOAST_TITLE_MAX)

internal fun formatCatalogShareSuccessToast(
    savedTitle: String,
    addToWant: Boolean,
    status: ConsumptionStatus,
    queueTitle: String? = null,
): String {
    val clipped = clipShareToastTitle(savedTitle)
    return if (addToWant) {
        formatCatalogQueueToast(clipped, queueTitle)
    } else {
        formatCatalogDiaryToast(clipped, status)
    }
}

internal fun isIdentifierCompatibleWithKind(
    identifier: EntryIdentifierDto,
    kind: EntryKind,
): Boolean =
    when (val scheme = identifier.scheme.lowercase(Locale.ROOT)) {
        SCHEME_WIKIPEDIA -> !kind.isReaderOpenable
        SCHEME_SPOTIFY -> isSpotifyIdentifierCompatibleWithKind(identifier.value, kind)
        else -> IDENTIFIER_SCHEME_KINDS[scheme]?.contains(kind) == true
    }

private fun isSpotifyIdentifierCompatibleWithKind(value: String, kind: EntryKind): Boolean {
    val lower = value.lowercase(Locale.ROOT)
    return when {
        ":album:" in lower -> kind == EntryKind.ALBUM
        ":track:" in lower -> kind == EntryKind.SONG
        ":episode:" in lower -> kind == EntryKind.PODCAST_EPISODE
        ":show:" in lower -> kind == EntryKind.PODCAST
        ":artist:" in lower -> kind == EntryKind.ARTIST
        else -> false
    }
}

private fun buildClassifiedAnalysis(
    cleanUrl: String,
    classified: ClassifiedCatalogUrl,
    cleanTitle: String?,
): ShareCatalogUrlAnalysis {
    val ident =
        classified.identifierScheme?.let { scheme ->
            classified.identifierValue?.let { value ->
                EntryIdentifierDto(scheme = scheme, value = value)
            }
        }
    if (classified.schemeKey == SCHEME_WIKIPEDIA) {
        val strippedTitle =
            cleanTitle?.let { stripSiteTitleSuffixes(it, WIKIPEDIA_TITLE_SUFFIXES) }
                ?: classified.wikipediaSlugTitle
        val disambig =
            parseWikipediaDisambiguator(strippedTitle)
                ?: parseWikipediaDisambiguator(classified.wikipediaSlugTitle)
        return ShareCatalogUrlAnalysis(
            normalizedUrl = cleanUrl,
            sourceLabel = classified.sourceLabel,
            isCatalogOrWikiUrl = true,
            isEnglishWikipedia = classified.isEnglishWikipedia,
            inferredKind = disambig?.kind,
            inferredYear = disambig?.year,
            cleanedTitle = disambig?.baseTitle ?: strippedTitle,
            identifier = ident,
        )
    }
    val suffixes = SITE_TITLE_SUFFIXES[classified.schemeKey].orEmpty()
    val cleanedTitle = cleanTitle?.let { stripSiteTitleSuffixes(it, suffixes) }
    val inferredKind = classified.inferredKind?.toEntryKind()
    return ShareCatalogUrlAnalysis(
        normalizedUrl = cleanUrl,
        sourceLabel = classified.sourceLabel,
        isCatalogOrWikiUrl = true,
        isEnglishWikipedia = false,
        inferredKind = inferredKind,
        cleanedTitle = cleanedTitle,
        identifier = ident,
    )
}

private fun analyzeWebContentUrl(
    cleanUrl: String,
    cleanTitle: String?,
): ShareCatalogUrlAnalysis {
    val isYoutubeVideo = extractYoutubeVideoId(cleanUrl) != null
    val contentType = inferContentType(cleanUrl)
    val inferredKind =
        when {
            isYoutubeVideo || contentType == ContentType.VIDEO -> EntryKind.VIDEO
            contentType == ContentType.PDF -> EntryKind.PAPER
            contentType == ContentType.EPUB -> EntryKind.BOOK
            else -> null
        }
    val cleanedTitle =
        if (isYoutubeVideo && cleanTitle != null) {
            stripSiteTitleSuffixes(cleanTitle, YOUTUBE_TITLE_SUFFIXES)
        } else {
            cleanTitle
        }
    val sourceLabel =
        if (isYoutubeVideo) {
            "YouTube"
        } else {
            extractCleanDomain(cleanUrl).ifBlank { extractHostTitle(cleanUrl) }
        }
    return ShareCatalogUrlAnalysis(
        normalizedUrl = cleanUrl,
        sourceLabel = sourceLabel,
        isCatalogOrWikiUrl = false,
        inferredKind = inferredKind,
        cleanedTitle = cleanedTitle,
    )
}

private fun resolveSubmittedShareUrlAndIdentifiers(
    kind: EntryKind,
    attachUrl: Boolean,
    rawUrlInput: String,
): Pair<String?, List<EntryIdentifierDto>> {
    if (!attachUrl) return null to emptyList()
    val trimmedUrl = rawUrlInput.trim()
    require(trimmedUrl.isNotEmpty()) {
        "Enter a valid http(s) URL, or turn off Attach source URL"
    }
    val normalized = normalizeCatalogShareUrlInput(trimmedUrl)
    require(normalized.none(Char::isWhitespace) && isSyncableItemUrl(normalized)) {
        "Enter a valid http(s) URL"
    }
    val analysis = analyzeCatalogShareUrl(normalized)
    val storedUrl =
        if (!analysis.isCatalogOrWikiUrl) {
            extractYoutubeVideoId(normalized)?.let(::canonicalYoutubeWatchUrl) ?: normalized
        } else {
            normalized
        }
    val compatibleIdent = analysis.identifier?.takeIf { isIdentifierCompatibleWithKind(it, kind) }
    return if (analysis.isEnglishWikipedia && !kind.isReaderOpenable && compatibleIdent != null) {
        null to listOf(compatibleIdent)
    } else {
        storedUrl to listOfNotNull(compatibleIdent)
    }
}

private fun formatCatalogQueueToast(
    clippedTitle: String,
    queueTitle: String?,
): String {
    val label =
        queueTitle?.let(::stripInlineMathDelimiters)?.trim()?.takeIf { it.isNotEmpty() }
            ?: WANT_TO_READ_TITLE
    return if (clippedTitle.isEmpty()) "Added to $label" else "Added \"$clippedTitle\" to $label"
}

private fun formatCatalogDiaryToast(clippedTitle: String, status: ConsumptionStatus): String =
    when (status) {
        ConsumptionStatus.STARTED ->
            if (clippedTitle.isEmpty()) "Started" else "Started \"$clippedTitle\""
        ConsumptionStatus.ABANDONED ->
            if (clippedTitle.isEmpty()) {
                "Logged as skipped"
            } else {
                "Logged \"$clippedTitle\" (Skipped)"
            }
        ConsumptionStatus.CONSUMED ->
            if (clippedTitle.isEmpty()) "Logged to Diary" else "Logged \"$clippedTitle\" to Diary"
    }

private fun extractPlainTextShareTitle(
    extraText: String?,
    clipText: String?,
    extraSubject: String?,
    extraTitle: String?,
): String? =
    listOf(extraText, clipText, extraSubject, extraTitle)
        .mapNotNull(::sanitizePlainTextCandidate)
        .firstOrNull()

private fun sanitizeExtractedTitle(raw: String): String? {
    val bounded = raw.trim().take(MAX_RAW_SHARE_TEXT_SCAN)
    val cleaned = normalizeWhitespace(bounded.filterNot { it.isISOControl() && !it.isWhitespace() })
    return cleaned.take(MAX_PLAIN_TEXT_TITLE_LEN).takeIf { it.isNotEmpty() }
}

private fun sanitizePlainTextCandidate(raw: String?): String? {
    val cleaned = raw?.let(::sanitizeExtractedTitle) ?: return null
    val unwrapped = unwrapSurroundingTitleDelimiters(cleaned)
    val looksUnsafeUri =
        unwrapped.isEmpty() ||
            DISALLOWED_SHARE_URI_SCHEMES.any { unwrapped.startsWith(it, ignoreCase = true) } ||
            !unwrapped.any { it.isLetterOrDigit() }
    return if (looksUnsafeUri) null else unwrapped.take(MAX_PLAIN_TEXT_TITLE_LEN)
}

private data class WikipediaDisambiguation(
    val baseTitle: String,
    val kind: EntryKind,
    val year: Int?,
)

private fun parseWikipediaDisambiguator(rawTitle: String?): WikipediaDisambiguation? {
    val trimmed = rawTitle?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val match = TRAILING_PAREN_REGEX.find(trimmed) ?: return null
    val base = match.groupValues[1].trim()
    val inside = match.groupValues[2].trim().lowercase(Locale.ROOT)
    if (base.isEmpty() || inside.isEmpty()) return null
    val kind = inferKindFromDisambiguator(inside) ?: return null
    val year =
        FOUR_DIGIT_YEAR_REGEX.find(inside)?.value?.toIntOrNull()?.takeIf {
            it in CATALOG_YEAR_MIN..CATALOG_YEAR_MAX
        }
    return WikipediaDisambiguation(baseTitle = base, kind = kind, year = year)
}

private fun inferKindFromDisambiguator(lowerInside: String): EntryKind? =
    when {
        matchesDisambiguatorKeyword(lowerInside, WIKI_BOOK_KEYWORDS) -> EntryKind.BOOK
        matchesDisambiguatorKeyword(lowerInside, WIKI_MOVIE_KEYWORDS) -> EntryKind.MOVIE
        matchesDisambiguatorKeyword(lowerInside, WIKI_TV_KEYWORDS) -> EntryKind.TV
        matchesDisambiguatorKeyword(lowerInside, WIKI_GAME_KEYWORDS) -> EntryKind.GAME
        matchesDisambiguatorKeyword(lowerInside, WIKI_ALBUM_KEYWORDS) -> EntryKind.ALBUM
        matchesDisambiguatorKeyword(lowerInside, WIKI_SONG_KEYWORDS) -> EntryKind.SONG
        else -> null
    }

private fun matchesDisambiguatorKeyword(lowerInside: String, keywords: List<String>): Boolean =
    keywords.any { kw ->
        lowerInside == kw || lowerInside.endsWith(" $kw")
    }

private fun stripSiteTitleSuffixes(raw: String, suffixes: List<String>): String {
    var current = raw.trim()
    for (suffix in suffixes) {
        if (current.endsWith(suffix, ignoreCase = true) && current.length > suffix.length) {
            current = current.dropLast(suffix.length).trim()
            break
        }
    }
    return current
}

private const val SHARE_TOAST_TITLE_MAX = 48
private const val MAX_PLAIN_TEXT_TITLE_LEN = 200
private const val MAX_RAW_SHARE_TEXT_SCAN = 1024

private val WIKIPEDIA_TITLE_SUFFIXES =
    listOf(" - Wikipedia", " — Wikipedia", " – Wikipedia", " | Wikipedia")
private val YOUTUBE_TITLE_SUFFIXES = listOf(" - YouTube")
private val SITE_TITLE_SUFFIXES: Map<String, List<String>> =
    mapOf(
        SCHEME_GOODREADS to listOf(" | Goodreads"),
        SCHEME_OPENLIBRARY to listOf(" | Open Library"),
        SCHEME_LETTERBOXD to listOf(" • Letterboxd", " — Letterboxd", " - Letterboxd"),
        SCHEME_IMDB to listOf(" - IMDb"),
        SCHEME_TMDB to listOf(" — The Movie Database (TMDB)", " - TMDB"),
        SCHEME_STEAM to listOf(" on Steam"),
        SCHEME_IGDB to listOf(" | IGDB"),
        SCHEME_SPOTIFY to listOf(" | Spotify", " - Spotify"),
        SCHEME_APPLE_MUSIC to listOf(" - Apple Music", " on Apple Music"),
        SCHEME_BANDCAMP to listOf(" | Bandcamp"),
        SCHEME_DISCOGS to listOf(" | Discogs"),
        SCHEME_RYM to listOf(" - Rate Your Music", " | Rate Your Music"),
        SCHEME_MUSICBRAINZ to listOf(" - MusicBrainz"),
    )

private val WIKI_BOOK_KEYWORDS =
    listOf("novel", "novella", "book", "memoir", "biography", "autobiography", "manga", "comic")
private val WIKI_MOVIE_KEYWORDS = listOf("film", "movie", "documentary")
private val WIKI_TV_KEYWORDS = listOf("tv series", "television series", "miniseries", "tv program")
private val WIKI_GAME_KEYWORDS = listOf("video game", "board game", "role-playing game")
private val WIKI_ALBUM_KEYWORDS = listOf("album", "ep", "mixtape", "soundtrack")
private val WIKI_SONG_KEYWORDS = listOf("song", "single")

private val MUSIC_RELEASE_KINDS: Set<EntryKind> = setOf(EntryKind.ALBUM, EntryKind.SONG)
private val DOCUMENT_IDENT_KINDS: Set<EntryKind> =
    setOf(EntryKind.PAPER, EntryKind.ARTICLE, EntryKind.BOOK)
private val IDENTIFIER_SCHEME_KINDS: Map<String, Set<EntryKind>> =
    mapOf(
        SCHEME_GOODREADS to setOf(EntryKind.BOOK),
        SCHEME_OPENLIBRARY to setOf(EntryKind.BOOK),
        SCHEME_ISBN to setOf(EntryKind.BOOK),
        SCHEME_LETTERBOXD to setOf(EntryKind.MOVIE),
        SCHEME_TMDB_MOVIE to setOf(EntryKind.MOVIE),
        SCHEME_TMDB_TV to setOf(EntryKind.TV),
        SCHEME_IMDB to setOf(EntryKind.MOVIE, EntryKind.TV),
        SCHEME_STEAM to setOf(EntryKind.GAME),
        SCHEME_IGDB to setOf(EntryKind.GAME),
        SCHEME_MUSICBRAINZ_RELEASE to setOf(EntryKind.ALBUM),
        SCHEME_MUSICBRAINZ_RECORDING to setOf(EntryKind.SONG),
        SCHEME_APPLE_MUSIC to setOf(EntryKind.ALBUM),
        SCHEME_BANDCAMP to MUSIC_RELEASE_KINDS,
        SCHEME_DISCOGS to setOf(EntryKind.ALBUM),
        SCHEME_RYM to setOf(EntryKind.ALBUM),
        SCHEME_TIDAL to MUSIC_RELEASE_KINDS,
        SCHEME_DEEZER to MUSIC_RELEASE_KINDS,
        SCHEME_QOBUZ to MUSIC_RELEASE_KINDS,
        SCHEME_AMAZON_MUSIC to MUSIC_RELEASE_KINDS,
        SCHEME_YOUTUBE_MUSIC to setOf(EntryKind.ALBUM),
        SCHEME_ARXIV to DOCUMENT_IDENT_KINDS,
        SCHEME_DOI to DOCUMENT_IDENT_KINDS,
    )

private val TRAILING_PAREN_REGEX = Regex("""^(.+?)\s+\(([^()]+)\)$""")
private val FOUR_DIGIT_YEAR_REGEX = Regex("""\b(\d{4})\b""")
