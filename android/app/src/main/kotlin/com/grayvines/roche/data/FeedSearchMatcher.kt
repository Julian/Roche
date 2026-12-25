package com.grayvines.roche.data

import com.grayvines.roche.core.SORT_TITLE_COMPARATOR
import com.grayvines.roche.core.isUrlPlaceholderFeedTitle
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.core.stripLeadingSortArticle
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.TagRow
import com.grayvines.roche.model.FeedItem

private const val TIER_EXACT_TITLE = 0
private const val TIER_TITLE_PREFIX = 1
private const val TIER_TITLE_TOKENS = 2
private const val TIER_METADATA = 3
private const val CJK_KANA_START = 0x3040
private const val CJK_KANA_END = 0x30FF
private const val CJK_KANA_EXT_START = 0x31F0
private const val CJK_KANA_EXT_END = 0x31FF
private const val CJK_EXT_A_START = 0x3400
private const val CJK_EXT_A_END = 0x4DBF
private const val CJK_UNIFIED_START = 0x4E00
private const val CJK_UNIFIED_END = 0x9FFF
private const val CJK_COMPAT_START = 0xF900
private const val CJK_COMPAT_END = 0xFAFF
private const val CJK_HALFWIDTH_KANA_START = 0xFF65
private const val CJK_HALFWIDTH_KANA_END = 0xFF9F
private const val CJK_EXT_B_TO_SUPP_START = 0x20000
private const val CJK_EXT_B_TO_SUPP_END = 0x2FA1F
private const val SHORT_ALNUM_TOKEN_MAX_CODE_POINTS = 2

private data class NormalizedFeedHaystacks(
    val feed: FeedItem,
    val cleanSortTitle: String,
    val titleHaystacks: List<String>,
    val secondaryHaystacks: List<String>,
)

private data class RankedFeedMatch(
    val feed: FeedItem,
    val cleanTitle: String,
    val tier: Int,
)

internal data class MatchedFeedIds(
    val allTermsFeedIds: Set<String> = emptySet(),
    val anyTermFeedIds: Set<String> = emptySet(),
    val perTermFeedIds: List<Set<String>> = emptyList(),
)

private val FEED_BROWSE_COMPARATOR: Comparator<FeedItem> =
    compareByDescending<FeedItem> { it.isActive }
        .thenBy(SORT_TITLE_COMPARATOR) { stripInlineMathDelimiters(it.title) }
        .thenBy { it.title }
        .thenBy { it.id }

private val RANKED_FEED_MATCH_COMPARATOR: Comparator<RankedFeedMatch> =
    compareBy<RankedFeedMatch> { it.tier }
        .thenByDescending { it.feed.isActive }
        .thenBy(SORT_TITLE_COMPARATOR) { it.cleanTitle }
        .thenBy { it.feed.title }
        .thenBy { it.feed.id }

internal fun tokenizeFeedSearchQuery(rawQuery: String): List<String> = tokenizeSearchQuery(rawQuery)

internal fun matchesFeedSearch(feed: FeedItem, rawQuery: String): Boolean {
    if (cleanSearchQuery(rawQuery).isEmpty()) return true
    val foldedTokens = tokenizeFolded(rawQuery)
    if (foldedTokens.isEmpty()) return false
    val haystacks = buildFeedHaystacks(feed)
    return foldedTokens.all { token -> haystacks.matchesAnyField(token) }
}

internal fun sortFeedsForSearchBrowse(feeds: List<FeedItem>): List<FeedItem> =
    feeds.sortedWith(FEED_BROWSE_COMPARATOR)

internal fun searchAndRankFeeds(feeds: List<FeedItem>, rawQuery: String): List<FeedItem> {
    val foldedTokens = tokenizeFolded(rawQuery)
    if (foldedTokens.isEmpty() || feeds.isEmpty()) return emptyList()
    val normalizedQuery = foldedTokens.joinToString(" ")
    return feeds
        .mapNotNull { feed -> rankFeedMatch(feed, foldedTokens, normalizedQuery) }
        .sortedWith(RANKED_FEED_MATCH_COMPARATOR)
        .map { it.feed }
}

internal fun findMatchingFeedIdsByTitle(
    feeds: List<FeedRow>,
    rawTokens: List<String>,
): MatchedFeedIds {
    val foldedTokens = rawTokens.map(::normalizeForSearchFolded)
    if (foldedTokens.isEmpty() || feeds.isEmpty()) {
        return MatchedFeedIds(perTermFeedIds = List(foldedTokens.size) { emptySet() })
    }
    val perTermSets = List(foldedTokens.size) { HashSet<String>() }
    val anyTermSet = HashSet<String>()
    val allTermsSet = HashSet<String>()
    for (feed in feeds) {
        recordFeedTitleMatches(feed, foldedTokens, perTermSets, anyTermSet, allTermsSet)
    }
    return MatchedFeedIds(
        allTermsFeedIds = allTermsSet,
        anyTermFeedIds = anyTermSet,
        perTermFeedIds = perTermSets,
    )
}

private fun recordFeedTitleMatches(
    feed: FeedRow,
    foldedTokens: List<String>,
    perTermSets: List<MutableSet<String>>,
    anyTermSet: MutableSet<String>,
    allTermsSet: MutableSet<String>,
) {
    val haystacks = realTitleHaystacks(feed.title, feed.url)
    if (haystacks.isEmpty()) return
    var matchedAll = true
    for (index in foldedTokens.indices) {
        val token = foldedTokens[index]
        val matched =
            token.isNotEmpty() &&
                haystacks.any { haystack -> containsCollectionSearchToken(haystack, token) }
        if (matched) {
            perTermSets[index].add(feed.id)
            anyTermSet.add(feed.id)
        } else {
            matchedAll = false
        }
    }
    if (matchedAll) {
        allTermsSet.add(feed.id)
    }
}

internal fun findMatchingTagIdsPerToken(
    tags: List<TagRow>,
    rawTokens: List<String>,
): List<Set<String>> {
    val foldedTokens = rawTokens.map(::normalizeForSearchFolded)
    if (foldedTokens.isEmpty() || tags.isEmpty()) {
        return List(foldedTokens.size) { emptySet() }
    }
    val foldedTags = tags.map { it.id to normalizeForSearchFolded(it.name) }
    return foldedTokens.map { token ->
        if (token.isEmpty()) {
            emptySet()
        } else {
            foldedTags.mapNotNullTo(HashSet()) { (id, name) ->
                if (containsCollectionSearchToken(name, token)) id else null
            }
        }
    }
}

internal fun containsCollectionSearchToken(haystack: String, needle: String): Boolean {
    if (needle.isEmpty() || haystack.length < needle.length) return false
    val requireStartBoundary = !isCjkOrKana(needle.codePointAt(0))
    val requireEndBoundary = isShortNonCjkAlphaNumToken(needle)
    var matchStart = haystack.indexOf(needle)
    while (matchStart >= 0) {
        val matchEnd = matchStart + needle.length
        if (
            matchesCollectionBoundaries(
                haystack = haystack,
                matchStart = matchStart,
                matchEnd = matchEnd,
                requireStartBoundary = requireStartBoundary,
                requireEndBoundary = requireEndBoundary,
            )
        ) {
            return true
        }
        val nextIndex = matchStart + Character.charCount(haystack.codePointAt(matchStart))
        matchStart =
            if (nextIndex <= haystack.length - needle.length) {
                haystack.indexOf(needle, startIndex = nextIndex)
            } else {
                -1
            }
    }
    return false
}

private fun isCjkOrKana(cp: Int): Boolean =
    cp in CJK_KANA_START..CJK_KANA_END ||
        cp in CJK_KANA_EXT_START..CJK_KANA_EXT_END ||
        cp in CJK_EXT_A_START..CJK_EXT_A_END ||
        cp in CJK_UNIFIED_START..CJK_UNIFIED_END ||
        cp in CJK_COMPAT_START..CJK_COMPAT_END ||
        cp in CJK_HALFWIDTH_KANA_START..CJK_HALFWIDTH_KANA_END ||
        cp in CJK_EXT_B_TO_SUPP_START..CJK_EXT_B_TO_SUPP_END

private fun isShortNonCjkAlphaNumToken(needle: String): Boolean {
    var count = 0
    var idx = 0
    while (idx < needle.length) {
        val cp = needle.codePointAt(idx)
        count++
        if (
            count > SHORT_ALNUM_TOKEN_MAX_CODE_POINTS ||
                !Character.isLetterOrDigit(cp) ||
                isCjkOrKana(cp)
        ) {
            return false
        }
        idx += Character.charCount(cp)
    }
    return count in 1..SHORT_ALNUM_TOKEN_MAX_CODE_POINTS
}

private fun matchesCollectionBoundaries(
    haystack: String,
    matchStart: Int,
    matchEnd: Int,
    requireStartBoundary: Boolean,
    requireEndBoundary: Boolean,
): Boolean {
    val startOk =
        !requireStartBoundary ||
            matchStart == 0 ||
            !Character.isLetterOrDigit(haystack.codePointBefore(matchStart))
    val endOk =
        !requireEndBoundary ||
            matchEnd == haystack.length ||
            !Character.isLetterOrDigit(haystack.codePointAt(matchEnd))
    return startOk && endOk
}

private fun tokenizeFolded(rawQuery: String): List<String> =
    tokenizeSearchQuery(rawQuery).map(::normalizeForSearchFolded).filter { it.isNotEmpty() }

private fun rankFeedMatch(
    feed: FeedItem,
    foldedTokens: List<String>,
    normalizedQuery: String,
): RankedFeedMatch? {
    val haystacks = buildFeedHaystacks(feed)
    if (!foldedTokens.all { token -> haystacks.matchesAnyField(token) }) return null
    val tier =
        when {
            haystacks.isExactTitleMatch(normalizedQuery) -> TIER_EXACT_TITLE
            haystacks.isTitlePrefixMatch(normalizedQuery) -> TIER_TITLE_PREFIX
            haystacks.matchesAllTitleTokens(foldedTokens) -> TIER_TITLE_TOKENS
            else -> TIER_METADATA
        }
    return RankedFeedMatch(feed = feed, cleanTitle = haystacks.cleanSortTitle, tier = tier)
}

private fun buildFeedHaystacks(feed: FeedItem): NormalizedFeedHaystacks {
    val titleHaystacks = realTitleHaystacks(feed.title, feed.url)
    val secondary = buildList {
        addUniqueNonEmpty(normalizeForSearchFolded(stripUrlScheme(feed.url)))
        feed.siteUrl
            ?.takeIf { it.isNotBlank() }
            ?.let {
                addUniqueNonEmpty(normalizeForSearchFolded(stripUrlScheme(it)))
            }
        feed.displayDomain
            .takeIf { it.isNotBlank() }
            ?.let {
                addUniqueNonEmpty(normalizeForSearchFolded(it))
            }
        feed.description
            ?.takeIf { it.isNotBlank() }
            ?.let { desc ->
                addUniqueNonEmpty(normalizeForSearchFolded(stripInlineMathDelimiters(desc)))
                addUniqueNonEmpty(normalizeForSearchFolded(desc))
            }
    }
    val sortTitle =
        if (titleHaystacks.isNotEmpty()) stripInlineMathDelimiters(feed.title) else feed.url
    return NormalizedFeedHaystacks(
        feed = feed,
        cleanSortTitle = sortTitle,
        titleHaystacks = titleHaystacks,
        secondaryHaystacks = secondary,
    )
}

private fun realTitleHaystacks(title: String, feedUrl: String): List<String> {
    val trimmed = title.trim()
    if (trimmed.isEmpty() || isUrlPlaceholderFeedTitle(trimmed, feedUrl)) return emptyList()
    return buildList {
        addUniqueNonEmpty(collapseFoldedWhitespace(stripInlineMathDelimiters(trimmed)))
        addUniqueNonEmpty(collapseFoldedWhitespace(trimmed))
    }
}

private fun MutableList<String>.addUniqueNonEmpty(value: String) {
    if (value.isNotEmpty() && value !in this) {
        add(value)
    }
}

private fun NormalizedFeedHaystacks.isExactTitleMatch(normalizedQuery: String): Boolean =
    titleHaystacks.any { h ->
        h == normalizedQuery || stripLeadingSortArticle(h) == normalizedQuery
    }

private fun NormalizedFeedHaystacks.isTitlePrefixMatch(normalizedQuery: String): Boolean =
    titleHaystacks.any { h ->
        h.startsWith(normalizedQuery) || stripLeadingSortArticle(h).startsWith(normalizedQuery)
    }

private fun NormalizedFeedHaystacks.matchesAllTitleTokens(tokens: List<String>): Boolean =
    titleHaystacks.isNotEmpty() && tokens.all { tok -> titleHaystacks.any { it.contains(tok) } }

private fun NormalizedFeedHaystacks.matchesAnyField(token: String): Boolean =
    titleHaystacks.any { it.contains(token) } || secondaryHaystacks.any { it.contains(token) }
