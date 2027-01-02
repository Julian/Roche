package com.grayvines.roche

import android.content.Intent
import android.net.Uri
import com.grayvines.roche.core.LOCAL_EPUB_SCHEME
import com.grayvines.roche.core.LOCAL_PDF_SCHEME
import com.grayvines.roche.core.cleanNonPlaceholderTitle
import com.grayvines.roche.core.inferFeedTypeWireValue
import com.grayvines.roche.core.isSubscriptionWrapperUrl
import com.grayvines.roche.core.isSyncableItemUrl
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.unwrapFeedSubscriptionUrl
import com.grayvines.roche.data.feeds.isSubscribablePodcastDirectoryUrl
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.FeedType
import java.net.URI
import java.util.Locale
import java.util.UUID

data class SharedContentPayload(
    val url: String,
    val title: String? = null,
    val forcedContentType: ContentType? = null,
    val pdfStreamUri: String? = null,
    val hintedFeedType: FeedType? = null,
    val epubStreamUri: String? = null,
) {
    val documentStreamUri: String?
        get() = epubStreamUri ?: pdfStreamUri
}

internal data class MatchedShareUrl(
    val url: String,
    val rawUrl: String,
    val startIndex: Int,
    val hintedFeedType: FeedType? = null,
)

fun extractSharedContent(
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
    streamUri: String? = null,
    streamDisplayName: String? = null,
    requirePublicFeedUrl: Boolean = false,
): SharedContentPayload? {
    if (action == Intent.ACTION_VIEW) {
        return extractViewFeedContent(
            dataUri = dataUri,
            extraSubject = extraSubject,
            extraTitle = extraTitle,
        )
    }
    if (!isSupportedShareMime(action, mimeType)) return null
    val sharedDocumentType = resolveSharedDocumentType(mimeType)
    val shareUrlMatch =
        findShareUrlAcrossSources(
            extraText = extraText,
            extraHtmlText = extraHtmlText,
            clipText = clipText,
            clipUri = clipUri,
            originatingUri = originatingUri,
            dataUri = dataUri,
            requirePublicFeedUrl = requirePublicFeedUrl,
        )
    return when {
        shareUrlMatch != null ->
            buildShareUrlPayload(
                matched = shareUrlMatch.first,
                inlinePrefixTitle = shareUrlMatch.second,
                sharedDocumentType = sharedDocumentType,
                extraSubject = extraSubject,
                extraTitle = extraTitle,
                streamUri = streamUri,
                streamDisplayName = streamDisplayName,
            )
        sharedDocumentType == ContentType.PDF && !streamUri.isNullOrBlank() ->
            buildPdfStreamPayload(
                streamUri = streamUri,
                streamDisplayName = streamDisplayName,
                extraSubject = extraSubject,
                extraTitle = extraTitle,
            )
        sharedDocumentType == ContentType.EPUB && !streamUri.isNullOrBlank() ->
            buildEpubStreamPayload(
                streamUri = streamUri,
                streamDisplayName = streamDisplayName,
                extraSubject = extraSubject,
                extraTitle = extraTitle,
            )
        else -> null
    }
}

private fun buildShareUrlPayload(
    matched: MatchedShareUrl,
    inlinePrefixTitle: String?,
    sharedDocumentType: ContentType?,
    extraSubject: String?,
    extraTitle: String?,
    streamUri: String?,
    streamDisplayName: String?,
): SharedContentPayload {
    val cleanTitle =
        listOf(
                extraSubject,
                extraTitle,
                inlinePrefixTitle,
                stripDocumentExtension(streamDisplayName),
            )
            .firstNotNullOfOrNull { candidate ->
                sanitizeCandidateTitle(candidate, matched.url, matched.rawUrl)
            }
    return SharedContentPayload(
        url = matched.url,
        title = cleanTitle,
        forcedContentType = sharedDocumentType,
        pdfStreamUri =
            streamUri?.takeIf { sharedDocumentType == ContentType.PDF && it.isNotBlank() },
        hintedFeedType = matched.hintedFeedType,
        epubStreamUri =
            streamUri?.takeIf { sharedDocumentType == ContentType.EPUB && it.isNotBlank() },
    )
}

private fun extractViewFeedContent(
    dataUri: String?,
    extraSubject: String?,
    extraTitle: String?,
): SharedContentPayload? {
    val rawData = dataUri?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val resolvedUrl = resolveValidatedShareUrl(rawData, requirePublicFeedUrl = true) ?: return null
    val cleanTitle =
        listOf(extraSubject, extraTitle).firstNotNullOfOrNull { candidate ->
            sanitizeCandidateTitle(candidate, resolvedUrl, rawData)
        }
    return SharedContentPayload(
        url = resolvedUrl,
        title = cleanTitle,
        hintedFeedType = resolveHintedFeedType(rawData),
    )
}

internal data class RawShareIntentData(
    val action: String?,
    val mimeType: String?,
    val extraText: String? = null,
    val extraHtmlText: String? = null,
    val extraSubject: String? = null,
    val extraTitle: String? = null,
    val clipText: String? = null,
    val clipUri: String? = null,
    val originatingUri: String? = null,
    val dataUri: String? = null,
    val streamUri: String? = null,
    val streamDisplayName: String? = null,
)

internal fun readRawShareIntentData(
    intent: Intent?,
    displayNameResolver: (Uri) -> String? = { null },
    requirePublicFeedUrl: Boolean = false,
): RawShareIntentData? {
    val current = intent ?: return null
    val clipItems =
        current.clipData?.let { clip -> (0..<clip.itemCount).map(clip::getItemAt) }.orEmpty()
    val firstClipUri = clipItems.firstNotNullOfOrNull { it.uri }
    val bestClipText =
        clipItems
            .mapNotNull { it.text?.toString()?.takeIf(String::isNotBlank) }
            .firstOrNull { findFirstShareUrl(it, requirePublicFeedUrl) != null }
            ?: clipItems.firstNotNullOfOrNull { it.text?.toString()?.takeIf(String::isNotBlank) }
    val streamUriObj = readParcelableUriExtra(current, Intent.EXTRA_STREAM) ?: firstClipUri
    val originatingUriObj = readParcelableUriExtra(current, Intent.EXTRA_ORIGINATING_URI)
    return RawShareIntentData(
        action = current.action,
        mimeType = current.type,
        extraText = current.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString(),
        extraHtmlText = current.getStringExtra(Intent.EXTRA_HTML_TEXT),
        extraSubject = current.getStringExtra(Intent.EXTRA_SUBJECT),
        extraTitle = current.getCharSequenceExtra(Intent.EXTRA_TITLE)?.toString(),
        clipText = bestClipText,
        clipUri = firstClipUri?.toString(),
        originatingUri = originatingUriObj?.toString(),
        dataUri = current.dataString ?: current.data?.toString(),
        streamUri = streamUriObj?.toString(),
        streamDisplayName = streamUriObj?.let(displayNameResolver),
    )
}

fun extractSharedContentFromIntent(
    intent: Intent?,
    displayNameResolver: (Uri) -> String? = { null },
    requirePublicFeedUrl: Boolean = false,
): SharedContentPayload? {
    val raw =
        readRawShareIntentData(
            intent = intent,
            displayNameResolver = displayNameResolver,
            requirePublicFeedUrl = requirePublicFeedUrl,
        ) ?: return null
    return extractSharedContent(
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
        streamUri = raw.streamUri,
        streamDisplayName = raw.streamDisplayName,
        requirePublicFeedUrl = requirePublicFeedUrl,
    )
}

internal fun readParcelableUriExtra(intent: Intent, key: String): Uri? =
    intent.getParcelableExtra(key, Uri::class.java)

private fun findShareUrlAcrossSources(
    extraText: String?,
    extraHtmlText: String?,
    clipText: String?,
    clipUri: String?,
    originatingUri: String?,
    dataUri: String?,
    requirePublicFeedUrl: Boolean,
): Pair<MatchedShareUrl, String?>? {
    val textMatch =
        listOf(extraText to true, clipText to true, extraHtmlText to false).firstNotNullOfOrNull {
            (source, allowPrefix) ->
            source
                ?.takeIf { it.isNotBlank() }
                ?.let { findFirstShareUrl(it, requirePublicFeedUrl) }
                ?.let { match ->
                    val prefix =
                        if (allowPrefix) extractPrefixTitle(source, match.startIndex) else null
                    match to prefix
                }
        }
    return textMatch
        ?: listOf(originatingUri, clipUri, dataUri)
            .mapNotNull { candidate -> matchValidatedShareUri(candidate, requirePublicFeedUrl) }
            .firstOrNull()
}

private fun matchValidatedShareUri(
    candidate: String?,
    requirePublicFeedUrl: Boolean,
): Pair<MatchedShareUrl, String?>? {
    val raw = candidate?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val resolved = resolveValidatedShareUrl(raw, requirePublicFeedUrl) ?: return null
    return MatchedShareUrl(
        url = resolved,
        rawUrl = cleanUrlToken(raw),
        startIndex = 0,
        hintedFeedType = resolveHintedFeedType(raw),
    ) to null
}

private fun buildPdfStreamPayload(
    streamUri: String,
    streamDisplayName: String?,
    extraSubject: String?,
    extraTitle: String?,
): SharedContentPayload {
    val lastSeg = streamUri.substringBefore('?').substringAfterLast('/')
    val arxivId =
        listOfNotNull(streamDisplayName, extraTitle, extraSubject, lastSeg).firstNotNullOfOrNull {
            ARXIV_PDF_FILENAME_REGEX.find(it)?.groupValues?.getOrNull(1)
        }
    val rawLabel =
        listOf(
                stripDocumentExtension(extraSubject),
                stripDocumentExtension(extraTitle),
                stripDocumentExtension(streamDisplayName),
                stripDocumentExtension(lastSeg),
            )
            .firstOrNull { !it.isNullOrBlank() }
            ?.trim()
    if (arxivId != null) {
        val arxivUrl = "https://arxiv.org/pdf/$arxivId"
        val cleanLabel =
            rawLabel?.takeUnless { it.equals(arxivId, ignoreCase = true) } ?: "arXiv:$arxivId"
        return SharedContentPayload(
            url = arxivUrl,
            title = cleanLabel,
            forcedContentType = ContentType.PDF,
            pdfStreamUri = streamUri,
        )
    }
    val streamKey = UUID.nameUUIDFromBytes(streamUri.toByteArray(Charsets.UTF_8)).toString()
    val slug = buildDocumentSlug(rawLabel)
    return SharedContentPayload(
        url = "$LOCAL_PDF_SCHEME$streamKey/$slug.pdf",
        title = rawLabel ?: "Shared PDF",
        forcedContentType = ContentType.PDF,
        pdfStreamUri = streamUri,
    )
}

private fun buildEpubStreamPayload(
    streamUri: String,
    streamDisplayName: String?,
    extraSubject: String?,
    extraTitle: String?,
): SharedContentPayload {
    val lastSeg = streamUri.substringBefore('?').substringAfterLast('/')
    val rawLabel =
        listOf(
                stripDocumentExtension(extraSubject),
                stripDocumentExtension(extraTitle),
                stripDocumentExtension(streamDisplayName),
                stripDocumentExtension(lastSeg),
            )
            .firstOrNull { !it.isNullOrBlank() }
            ?.trim()
    val streamKey = UUID.nameUUIDFromBytes(streamUri.toByteArray(Charsets.UTF_8)).toString()
    val slug = buildDocumentSlug(rawLabel)
    return SharedContentPayload(
        url = "$LOCAL_EPUB_SCHEME$streamKey/$slug.epub",
        title = rawLabel ?: "Shared EPUB",
        forcedContentType = ContentType.EPUB,
        epubStreamUri = streamUri,
    )
}

private fun buildDocumentSlug(rawLabel: String?): String =
    (rawLabel ?: DEFAULT_DOCUMENT_SLUG)
        .lowercase(Locale.ROOT)
        .replace(NON_SLUG_CHARS_REGEX, "-")
        .trim('-')
        .take(MAX_PDF_SLUG_LEN)
        .ifEmpty { DEFAULT_DOCUMENT_SLUG }

private fun stripDocumentExtension(raw: String?): String? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return when {
        trimmed.endsWith(".pdf", ignoreCase = true) && trimmed.length > PDF_EXT_LEN ->
            trimmed.dropLast(PDF_EXT_LEN).trim()
        trimmed.endsWith(".epub", ignoreCase = true) && trimmed.length > EPUB_EXT_LEN ->
            trimmed.dropLast(EPUB_EXT_LEN).trim()
        else -> trimmed
    }
}

private fun findFirstShareUrl(
    extraText: String,
    requirePublicFeedUrl: Boolean = false,
): MatchedShareUrl? =
    SHARE_URL_CANDIDATE_REGEX.findAll(extraText)
        .mapNotNull { candidate ->
            val matchStart = candidate.range.first
            if (
                isInsidePrecedingSchemeChar(extraText, matchStart) ||
                    isInsideDisallowedSchemeToken(extraText, matchStart)
            ) {
                null
            } else {
                val cleaned = cleanUrlToken(candidate.value)
                resolveValidatedShareUrl(cleaned, requirePublicFeedUrl)?.let { resolved ->
                    MatchedShareUrl(
                        url = resolved,
                        rawUrl = cleaned,
                        startIndex = matchStart,
                        hintedFeedType = resolveHintedFeedType(cleaned),
                    )
                }
            }
        }
        .firstOrNull()

private fun isInsidePrecedingSchemeChar(extraText: String, matchStart: Int): Boolean =
    matchStart > 0 && isUriSchemeChar(extraText[matchStart - 1])

private fun isUriSchemeChar(ch: Char): Boolean =
    ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '+' || ch == '-' || ch == '.'

private fun resolveHintedFeedType(rawToken: String): FeedType? {
    val cleaned = cleanUrlToken(rawToken)
    val isPodcastHint =
        if (unwrapFeedSubscriptionUrl(cleaned) != null) {
            inferFeedTypeWireValue(cleaned) == FeedType.PODCAST.wireValue
        } else {
            isSubscribablePodcastDirectoryUrl(cleaned)
        }
    return FeedType.PODCAST.takeIf { isPodcastHint }
}

internal fun resolveValidatedShareUrl(
    rawToken: String,
    requirePublicFeedUrl: Boolean,
): String? {
    val cleaned = cleanUrlToken(rawToken)
    if (cleaned.isEmpty()) return null
    val unwrapped = unwrapFeedSubscriptionUrl(cleaned)
    return when {
        unwrapped != null -> unwrapped.takeIf(::isSyncablePublicUrl)
        requirePublicFeedUrl && isSubscriptionWrapperUrl(cleaned) -> null
        !isValidHttpUrl(cleaned) -> null
        requirePublicFeedUrl -> cleaned.takeIf(::isSyncablePublicUrl)
        else -> cleaned.takeIf(::isSyncableItemUrl)
    }
}

private fun isInsideDisallowedSchemeToken(extraText: String, matchStart: Int): Boolean {
    if (matchStart <= 0) return false
    var tokenStart = matchStart
    while (tokenStart > 0 && !extraText[tokenStart - 1].isWhitespace()) {
        tokenStart -= 1
    }
    if (tokenStart == matchStart) return false
    val tokenPrefix =
        extraText.substring(tokenStart, matchStart).trimStart { it in LEADING_URL_WRAPPERS }
    return DISALLOWED_SHARE_URI_SCHEMES.any { tokenPrefix.startsWith(it, ignoreCase = true) }
}

private fun normalizeShareMimeType(mimeType: String?): String =
    mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()

internal fun isSupportedTextShareMime(action: String?, mimeType: String?): Boolean =
    action == Intent.ACTION_SEND && normalizeShareMimeType(mimeType).startsWith(TEXT_MIME_PREFIX)

private fun resolveSharedDocumentType(mimeType: String?): ContentType? =
    when (normalizeShareMimeType(mimeType)) {
        PDF_MIME_TYPE -> ContentType.PDF
        EPUB_MIME_TYPE -> ContentType.EPUB
        else -> null
    }

private fun isSupportedShareMime(action: String?, mimeType: String?): Boolean =
    isSupportedTextShareMime(action, mimeType) ||
        action == Intent.ACTION_SEND && resolveSharedDocumentType(mimeType) != null

internal fun cleanUrlToken(rawToken: String): String {
    var current = rawToken.trim().trimStart { it in LEADING_URL_WRAPPERS }
    while (
        current.isNotEmpty() &&
            if (current.last() == ')') {
                current.count { it == ')' } > current.count { it == '(' }
            } else {
                current.last() in TRAILING_URL_PUNCTUATION
            }
    ) {
        current = current.dropLast(1)
    }
    return current
}

internal fun isValidHttpUrl(candidate: String): Boolean {
    val uri = runCatching { URI(candidate) }.getOrNull() ?: return false
    val scheme = uri.scheme?.lowercase()
    val host = uri.host
    return scheme in ALLOWED_HTTP_SCHEMES && !host.isNullOrBlank()
}

internal fun unwrapSurroundingTitleDelimiters(raw: String): String {
    val trimmed = raw.trim()
    val matchingPair = SURROUNDING_TITLE_DELIMITERS.firstOrNull { (open, close) ->
        trimmed.length >= MIN_DELIMITED_LENGTH &&
            trimmed.startsWith(open) &&
            trimmed.endsWith(close) &&
            close !in trimmed.substring(1, trimmed.length - 1)
    }
    return if (matchingPair != null) {
        trimmed.substring(1, trimmed.length - 1).trim()
    } else {
        trimmed
    }
}

private fun extractPrefixTitle(extraText: String, urlStartIndex: Int): String? {
    val trimmedPrefix =
        extraText
            .substring(0, urlStartIndex)
            .trimEnd { it in LEADING_URL_WRAPPERS }
            .trim()
            .trimEnd { it.isWhitespace() || it in TITLE_TRAILING_SEPARATORS }
            .trim()
    val unwrapped = unwrapSurroundingTitleDelimiters(trimmedPrefix)
    return unwrapped.takeIf { candidate -> candidate.any { it.isLetterOrDigit() } }
}

private fun sanitizeCandidateTitle(
    candidate: String?,
    extractedUrl: String,
    rawMatchedUrl: String = extractedUrl,
): String? {
    val normalized = candidate?.trim()?.takeIf { it.isNotBlank() } ?: return null
    val cleanedToken = cleanUrlToken(normalized)
    val isDuplicateOrRawUrl =
        normalized.equals(extractedUrl, ignoreCase = true) ||
            normalized.equals(rawMatchedUrl, ignoreCase = true) ||
            isValidHttpUrl(cleanedToken) ||
            unwrapFeedSubscriptionUrl(cleanedToken) != null
    if (isDuplicateOrRawUrl) return null
    return cleanNonPlaceholderTitle(normalized, extractedUrl, rawMatchedUrl)
}

private const val TEXT_MIME_PREFIX = "text/"
private const val PDF_MIME_TYPE = "application/pdf"
private const val EPUB_MIME_TYPE = "application/epub+zip"
private const val PDF_EXT_LEN = 4
private const val EPUB_EXT_LEN = 5
private const val MAX_PDF_SLUG_LEN = 48
private const val MIN_DELIMITED_LENGTH = 2
private const val DEFAULT_DOCUMENT_SLUG = "document"
private val ALLOWED_HTTP_SCHEMES = setOf("http", "https")
internal val DISALLOWED_SHARE_URI_SCHEMES =
    listOf(
        "blob:",
        "javascript:",
        "vbscript:",
        "data:",
        "file:",
        "ftp:",
        "mailto:",
        "content:",
        "tel:",
        "intent:",
        "localpdf:",
        "localepub:",
        "view-source:",
    )
private val SHARE_URL_CANDIDATE_REGEX =
    Regex(
        """(?:feed|pcast|itpc|podcasts?|rss):https?://[^\s"'<>]+|(?:https?|pcast|itpc|feed|podcasts?|rss)://[^\s"'<>]+""",
        RegexOption.IGNORE_CASE,
    )
private val ARXIV_PDF_FILENAME_REGEX =
    Regex("""(?:arxiv[_:\s-]*)?(\d{4}\.\d{4,5}(?:v\d+)?)(?:\.pdf)?\b""", RegexOption.IGNORE_CASE)
private val NON_SLUG_CHARS_REGEX = Regex("""[^a-z0-9]+""")
private val LEADING_URL_WRAPPERS =
    charArrayOf('(', '<', '[', '"', '\'', '\u2018', '\u2019', '\u201C', '\u201D')
private val TRAILING_URL_PUNCTUATION =
    charArrayOf(
        '.',
        ',',
        ';',
        ':',
        '!',
        '?',
        '>',
        ']',
        '"',
        '\'',
        '\u2018',
        '\u2019',
        '\u201C',
        '\u201D',
        '\u2026',
    )
private val TITLE_TRAILING_SEPARATORS = charArrayOf('-', '–', '—', ':', '|', '(', '<', '[')
private val SURROUNDING_TITLE_DELIMITERS =
    listOf(
        '[' to ']',
        '"' to '"',
        '\'' to '\'',
        '\u201C' to '\u201D',
        '\u2018' to '\u2019',
    )
