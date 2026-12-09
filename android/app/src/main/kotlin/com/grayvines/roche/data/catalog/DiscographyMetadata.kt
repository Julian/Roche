package com.grayvines.roche.data.catalog

import com.grayvines.roche.core.coreJson
import com.grayvines.roche.core.stripAlbumEditionSuffix
import java.text.Normalizer
import java.util.Locale
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal const val RELEASE_TYPE_ALBUM = "album"
internal const val RELEASE_TYPE_EP = "ep"
internal const val RELEASE_TYPE_SINGLE = "single"
internal const val RELEASE_TYPE_LIVE = "live"
internal const val RELEASE_TYPE_COMPILATION = "compilation"

private const val KEY_RELEASE_TYPE = "release_type"
private const val RANK_ALBUM = 0
private const val RANK_EP = 1
private const val RANK_LIVE = 2
private const val RANK_COMPILATION = 3
private const val RANK_SINGLE = 4
private const val RANK_OTHER = 5
private const val MAX_STRIP_PASSES = 8
private const val DASH_SEP_LEN = 3

private val KNOWN_RELEASE_TYPES =
    setOf(
        RELEASE_TYPE_ALBUM,
        RELEASE_TYPE_EP,
        RELEASE_TYPE_SINGLE,
        RELEASE_TYPE_LIVE,
        RELEASE_TYPE_COMPILATION,
    )

private val TYPE_MARKER_SUFFIXES =
    listOf(
        " - single" to RELEASE_TYPE_SINGLE,
        " (single)" to RELEASE_TYPE_SINGLE,
        " [single]" to RELEASE_TYPE_SINGLE,
        " - ep" to RELEASE_TYPE_EP,
        " (ep)" to RELEASE_TYPE_EP,
        " [ep]" to RELEASE_TYPE_EP,
    )

private val DASH_EDITION_SUFFIXES =
    listOf(
        " - deluxe edition",
        " - deluxe version",
        " - deluxe",
        " - expanded edition",
        " - special edition",
        " - collector's edition",
        " - collectors edition",
        " - anniversary edition",
        " - bonus track version",
        " - bonus edition",
        " - remastered edition",
        " - remastered",
        " - remaster",
        " - super deluxe",
    )

private val LIVE_TOKEN_PREFIXES = listOf("live at ", "live in ", "live from ", "live on ")
private val LIVE_PADDED_PHRASES = listOf(" mtv unplugged ", " unplugged ")
private val COMPILATION_PADDED_PHRASES =
    listOf(
        " greatest hits ",
        " best of ",
        " very best ",
        " anthology ",
        " complete recordings ",
        " singles collection ",
        " platinum collection ",
    )
private val COMPILATION_PREFIXES = listOf("the essential ", "essential ")

private val COMBINING_MARKS_REGEX = Regex("""\p{M}+""")
private val NON_ALNUM_REGEX = Regex("""[^\p{L}\p{N}]+""")
private val BRACKETED_LIVE_REGEX = Regex("""[(\[]live(?![\p{L}\p{N}])""")

internal fun parseCanonicalReleaseType(raw: String?): String? =
    raw?.trim()?.lowercase(Locale.ROOT)?.takeIf { it in KNOWN_RELEASE_TYPES }

internal fun extractReleaseType(metadataJson: String, title: String = ""): String {
    val obj = runCatching { coreJson.parseToJsonElement(metadataJson) as? JsonObject }.getOrNull()
    val explicit =
        parseCanonicalReleaseType((obj?.get(KEY_RELEASE_TYPE) as? JsonPrimitive)?.contentOrNull)
    return explicit ?: inferReleaseTypeFromTitle(title)
}

internal fun inferReleaseTypeFromTitle(rawTitle: String): String {
    val trimmed = rawTitle.trim()
    if (trimmed.isEmpty()) return RELEASE_TYPE_ALBUM
    val explicit = stripTitleAndExtractMarker(trimmed).second
    if (explicit != null) return explicit

    val lower = trimmed.lowercase(Locale.ROOT)
    val tokens = tokenizeTitle(trimmed)
    val padded = " $tokens "
    return when {
        isLiveTitle(lower, tokens, padded) -> RELEASE_TYPE_LIVE
        isCompilationTitle(tokens, padded) -> RELEASE_TYPE_COMPILATION
        else -> RELEASE_TYPE_ALBUM
    }
}

private fun isLiveTitle(lower: String, tokens: String, padded: String): Boolean =
    BRACKETED_LIVE_REGEX.containsMatchIn(lower) ||
        lower.endsWith(" - live") ||
        lower.contains(" - live ") ||
        LIVE_TOKEN_PREFIXES.any { tokens.startsWith(it) } ||
        LIVE_PADDED_PHRASES.any { padded.contains(it) }

private fun isCompilationTitle(tokens: String, padded: String): Boolean =
    COMPILATION_PADDED_PHRASES.any { padded.contains(it) } ||
        COMPILATION_PREFIXES.any { tokens.startsWith(it) }

internal fun normalizeDiscographyTitleKey(rawTitle: String): String {
    val clean = stripTitleAndExtractMarker(rawTitle.trim()).first
    val folded =
        COMBINING_MARKS_REGEX.replace(Normalizer.normalize(clean, Normalizer.Form.NFD), "")
            .lowercase(Locale.ROOT)
            .replace("&", " and ")
    return tokenizeTitle(folded).removePrefix("the ").trim()
}

private fun stripTitleAndExtractMarker(trimmed: String): Pair<String, String?> {
    var cur = trimmed
    var explicitType: String? = null
    var changed = true
    var passes = 0
    while (changed && passes < MAX_STRIP_PASSES) {
        val (next, foundType) = stripOneSuffixPass(cur)
        if (explicitType == null && foundType != null) explicitType = foundType
        changed = next != cur
        cur = next
        passes += 1
    }
    return cur to explicitType
}

private fun stripOneSuffixPass(raw: String): Pair<String, String?> {
    var cur = raw
    val lower = cur.lowercase(Locale.ROOT)
    val matched = TYPE_MARKER_SUFFIXES.firstOrNull { (suf, _) -> lower.endsWith(suf) }
    if (matched != null) {
        val prefix = cur.dropLast(matched.first.length).trimEnd()
        if (prefix.isNotEmpty()) cur = prefix
    }
    cur = stripAlbumEditionSuffix(cur)
    return stripOneDashEditionSuffix(cur) to matched?.second
}

private fun stripOneDashEditionSuffix(raw: String): String {
    val cur = raw.trim()
    val lower = cur.lowercase(Locale.ROOT)
    val matched = DASH_EDITION_SUFFIXES.firstOrNull { lower.endsWith(it) }
    val fromKnown = matched?.let { cur.dropLast(it.length).trimEnd() }?.takeIf { it.isNotEmpty() }
    val dashIdx = cur.lastIndexOf(" - ")
    val fromYear =
        if (fromKnown == null && dashIdx > 0) {
            val tail = cur.substring(dashIdx + DASH_SEP_LEN).trim().lowercase(Locale.ROOT)
            val isYearOrOrdinalEdition =
                tail.firstOrNull()?.isDigit() == true &&
                    (tail.contains("remaster") || tail.contains("anniversary"))
            if (isYearOrOrdinalEdition) cur.substring(0, dashIdx).trimEnd() else null
        } else {
            null
        }
    return fromKnown ?: fromYear ?: cur
}

internal fun releaseTypeSortRank(releaseType: String): Int =
    when (releaseType.lowercase(Locale.ROOT)) {
        RELEASE_TYPE_ALBUM -> RANK_ALBUM
        RELEASE_TYPE_EP -> RANK_EP
        RELEASE_TYPE_LIVE -> RANK_LIVE
        RELEASE_TYPE_COMPILATION -> RANK_COMPILATION
        RELEASE_TYPE_SINGLE -> RANK_SINGLE
        else -> RANK_OTHER
    }

private fun tokenizeTitle(raw: String): String =
    NON_ALNUM_REGEX.replace(raw.replace("'", "").replace("\u2019", "").lowercase(Locale.ROOT), " ")
        .trim()
