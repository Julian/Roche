package com.grayvines.roche.data

import com.grayvines.roche.core.HTTPS_URL_PREFIX
import com.grayvines.roche.core.HTTP_URL_PREFIX
import com.grayvines.roche.data.local.MAX_FTS_QUERY_TOKENS
import java.text.Normalizer
import java.util.Locale

internal const val MAX_SEARCH_QUERY_CHARS = 256
private const val NUL_CHAR = "\u0000"
private const val EMPTY_TEXT = ""
private const val DEFAULT_SAVED_LINK_TITLE = "Saved Link"
private const val DIACRITIC_MAIN_START = 0x0300
private const val DIACRITIC_MAIN_END = 0x036F
private const val DIACRITIC_EXT_START = 0x1AB0
private const val DIACRITIC_EXT_END = 0x1AFF
private const val DIACRITIC_SUPP_START = 0x1DC0
private const val DIACRITIC_SUPP_END = 0x1DFF
private const val DIACRITIC_SYM_START = 0x20D0
private const val DIACRITIC_SYM_END = 0x20FF
private const val DIACRITIC_HALF_START = 0xFE20
private const val DIACRITIC_HALF_END = 0xFE2F
private val SEARCH_WHITESPACE_REGEX = Regex("""\s+""")

internal fun cleanSearchQuery(raw: String): String {
    val stripped = raw.replace(NUL_CHAR, EMPTY_TEXT).trim()
    return if (stripped.length > MAX_SEARCH_QUERY_CHARS) {
        stripped.substring(0, MAX_SEARCH_QUERY_CHARS).trim()
    } else {
        stripped
    }
}

internal fun tokenizeSearchQuery(raw: String): List<String> {
    val clean = cleanSearchQuery(raw)
    if (clean.isEmpty()) return emptyList()
    return clean
        .split(SEARCH_WHITESPACE_REGEX)
        .mapNotNull { piece ->
            val cleaned = piece.trim('"').trimStart('#').trim('"').trim()
            cleaned.takeIf { it.isNotEmpty() && it.any(Char::isLetterOrDigit) }
        }
        .take(MAX_FTS_QUERY_TOKENS)
}

internal fun normalizeForSearchFolded(raw: String): String {
    if (raw.isEmpty()) return EMPTY_TEXT
    val lower = raw.lowercase(Locale.ROOT)
    val decomposed = Normalizer.normalize(lower, Normalizer.Form.NFKD)
    val out = StringBuilder(decomposed.length)
    var index = 0
    while (index < decomposed.length) {
        val cp = decomposed.codePointAt(index)
        if (!isCombiningDiacriticalMark(cp)) {
            appendFoldedCodePoint(out, cp)
        }
        index += Character.charCount(cp)
    }
    return Normalizer.normalize(out.toString(), Normalizer.Form.NFC)
}

private fun isCombiningDiacriticalMark(cp: Int): Boolean =
    cp in DIACRITIC_MAIN_START..DIACRITIC_MAIN_END ||
        cp in DIACRITIC_EXT_START..DIACRITIC_EXT_END ||
        cp in DIACRITIC_SUPP_START..DIACRITIC_SUPP_END ||
        cp in DIACRITIC_SYM_START..DIACRITIC_SYM_END ||
        cp in DIACRITIC_HALF_START..DIACRITIC_HALF_END

internal fun collapseFoldedWhitespace(raw: String): String =
    normalizeForSearchFolded(raw)
        .split(SEARCH_WHITESPACE_REGEX)
        .filter { it.isNotEmpty() }
        .joinToString(" ")

internal fun stripUrlScheme(url: String): String {
    val trimmed = url.trim()
    return when {
        trimmed.startsWith(HTTPS_URL_PREFIX, ignoreCase = true) ->
            trimmed.substring(HTTPS_URL_PREFIX.length)
        trimmed.startsWith(HTTP_URL_PREFIX, ignoreCase = true) ->
            trimmed.substring(HTTP_URL_PREFIX.length)
        else -> trimmed
    }
}

internal fun resolveSearchableFeedTitle(feedId: String?, feedTitle: String?): String? {
    val trimmed = feedTitle?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    return if (feedId != null || !trimmed.equals(DEFAULT_SAVED_LINK_TITLE, ignoreCase = true)) {
        trimmed
    } else {
        null
    }
}

private fun appendFoldedCodePoint(out: StringBuilder, cp: Int) {
    val special = foldedLatinSpecial(cp)
    if (special != null) {
        out.append(special)
    } else {
        out.appendCodePoint(cp)
    }
}

private fun foldedLatinSpecial(cp: Int): String? =
    when (cp) {
        'ß'.code -> "ss"
        'æ'.code -> "ae"
        'œ'.code -> "oe"
        'þ'.code -> "th"
        'ø'.code -> "o"
        'ł'.code -> "l"
        'đ'.code,
        'ð'.code -> "d"
        'ı'.code -> "i"
        'ħ'.code -> "h"
        'ŧ'.code -> "t"
        else -> null
    }
