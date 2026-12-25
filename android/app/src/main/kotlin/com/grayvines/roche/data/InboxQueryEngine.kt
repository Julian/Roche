package com.grayvines.roche.data

import com.grayvines.roche.core.cleanSearchSnippetText
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.InboxFormatFilter

internal fun filterInboxEntries(
    entries: List<InboxEntry>,
    filter: InboxFilter,
    searchQuery: String = "",
    selectedTag: String? = null,
    selectedFeedId: String? = null,
    formatFilter: InboxFormatFilter = InboxFormatFilter.ALL,
): List<InboxEntry> {
    val normalizedQuery = searchQuery.trim().lowercase()
    return entries.filter { entry ->
        matchesScope(entry, filter, selectedTag, selectedFeedId, formatFilter) &&
            matchesSearchQuery(entry, normalizedQuery)
    }
}

internal fun matchesScope(
    entry: InboxEntry,
    filter: InboxFilter,
    selectedTag: String?,
    selectedFeedId: String?,
    formatFilter: InboxFormatFilter = InboxFormatFilter.ALL,
): Boolean =
    when {
        selectedTag != null ->
            entry.tags.any { it.equals(selectedTag, ignoreCase = true) } &&
                matchesInboxFilter(entry, filter, formatFilter)
        selectedFeedId != null ->
            entry.feedId == selectedFeedId && matchesInboxFilter(entry, filter, formatFilter)
        else -> entry.visibleInFeedInbox && matchesInboxFilter(entry, filter, formatFilter)
    }

internal fun matchesInboxFilter(
    entry: InboxEntry,
    filter: InboxFilter,
    formatFilter: InboxFormatFilter = InboxFormatFilter.ALL,
): Boolean {
    val matchesStatus =
        when (filter) {
            InboxFilter.UNREAD -> entry.isNew
            InboxFilter.FINISHED -> entry.isFinished
            InboxFilter.ARCHIVED -> entry.isDismissed
            InboxFilter.ALL -> true
            InboxFilter.STARRED -> entry.isFavorite
        }
    return matchesStatus && matchesInboxFormatFilter(entry, formatFilter)
}

internal fun matchesInboxFormatFilter(
    entry: InboxEntry,
    formatFilter: InboxFormatFilter,
): Boolean =
    when (formatFilter) {
        InboxFormatFilter.ALL -> true
        InboxFormatFilter.ARTICLES ->
            entry.contentType == ContentType.ARTICLE || entry.hasLinkedArticle
        InboxFormatFilter.PAPERS -> entry.contentType == ContentType.PDF || entry.hasLinkedPaper
        InboxFormatFilter.VIDEOS -> entry.contentType == ContentType.VIDEO || entry.hasLinkedVideo
        InboxFormatFilter.PODCASTS -> entry.isPodcastEpisode || entry.hasLinkedPodcast
        InboxFormatFilter.AUDIO -> entry.isPlayableAudio || entry.hasLinkedAudio
    }

internal enum class SearchScopeFilter(val label: String) {
    ALL("All"),
    FEEDS("Feeds"),
    CATALOG("Catalog"),
    LISTS("Lists"),
    DIARY("Diary"),
    UNREAD("New"),
    STARRED("Starred"),
    ARTICLES("Articles"),
    PAPERS("Papers"),
    VIDEOS("Videos"),
    PODCASTS("Podcasts"),
    AUDIO("Audio"),
}

internal fun matchesSearchScopeFilter(entry: InboxEntry, scope: SearchScopeFilter): Boolean =
    when (scope) {
        SearchScopeFilter.ALL -> true
        SearchScopeFilter.FEEDS,
        SearchScopeFilter.CATALOG,
        SearchScopeFilter.LISTS,
        SearchScopeFilter.DIARY -> false
        SearchScopeFilter.UNREAD -> entry.isNew
        SearchScopeFilter.STARRED -> entry.isFavorite
        SearchScopeFilter.ARTICLES -> matchesInboxFormatFilter(entry, InboxFormatFilter.ARTICLES)
        SearchScopeFilter.PAPERS -> matchesInboxFormatFilter(entry, InboxFormatFilter.PAPERS)
        SearchScopeFilter.VIDEOS -> matchesInboxFormatFilter(entry, InboxFormatFilter.VIDEOS)
        SearchScopeFilter.PODCASTS -> matchesInboxFormatFilter(entry, InboxFormatFilter.PODCASTS)
        SearchScopeFilter.AUDIO -> matchesInboxFormatFilter(entry, InboxFormatFilter.AUDIO)
    }

internal fun matchesSearchQuery(entry: InboxEntry, normalizedQuery: String): Boolean {
    if (cleanSearchQuery(normalizedQuery).isEmpty()) return true
    val foldedTokens =
        tokenizeSearchQuery(normalizedQuery).map(::normalizeForSearchFolded).filter {
            it.isNotEmpty()
        }
    if (foldedTokens.isEmpty()) return false
    val fields = prepareInboxSearchFields(entry)
    return foldedTokens.all { token -> fields.matchesToken(token) }
}

private class InboxSearchFields(
    private val entry: InboxEntry,
    private val foldedHaystacks: List<String>,
) {
    private var htmlStripped: Boolean = false
    private var foldedContentHtml: String? = null

    fun matchesToken(token: String): Boolean =
        foldedHaystacks.any { it.contains(token) } || matchesContentHtml(token)

    private fun matchesContentHtml(token: String): Boolean {
        if (!htmlStripped) {
            foldedContentHtml =
                entry.contentHtml
                    ?.let(::cleanSearchSnippetText)
                    ?.let(::stripInlineMathDelimiters)
                    ?.let(::normalizeForSearchFolded)
            htmlStripped = true
        }
        return foldedContentHtml?.contains(token) == true
    }
}

private fun prepareInboxSearchFields(entry: InboxEntry): InboxSearchFields {
    val searchableFeedTitle = resolveSearchableFeedTitle(entry.feedId, entry.feedTitle)
    val haystacks = buildList {
        add(normalizeForSearchFolded(stripInlineMathDelimiters(entry.title)))
        add(normalizeForSearchFolded(entry.title))
        searchableFeedTitle?.let { ft ->
            add(normalizeForSearchFolded(stripInlineMathDelimiters(ft)))
            add(normalizeForSearchFolded(ft))
        }
        entry.author?.let { add(normalizeForSearchFolded(stripInlineMathDelimiters(it))) }
        add(normalizeForSearchFolded(stripUrlScheme(entry.url)))
        entry.summary?.let { add(normalizeForSearchFolded(stripInlineMathDelimiters(it))) }
        entry.contentText?.let { add(normalizeForSearchFolded(stripInlineMathDelimiters(it))) }
        entry.tags.forEach { add(normalizeForSearchFolded(it)) }
    }
    return InboxSearchFields(entry = entry, foldedHaystacks = haystacks)
}

internal fun extractSearchMatchSnippet(entry: InboxEntry, rawQuery: String): String? {
    val cleanQuery = rawQuery.trim().trimStart('#').trim()
    if (cleanQuery.length < MIN_SNIPPET_QUERY_LEN) return null
    val fallbackTokens =
        cleanQuery
            .split(WHITESPACE_REGEX)
            .filter { it.length >= MIN_SNIPPET_QUERY_LEN }
            .sortedByDescending { it.length }
    val candidates =
        listOfNotNull(
            entry.contentText?.takeIf { it.isNotBlank() },
            entry.summary?.let { stripBasicHtmlTags(it) }?.takeIf { it.isNotBlank() },
            entry.contentHtml?.let { stripBasicHtmlTags(it) }?.takeIf { it.isNotBlank() },
        )
    for (source in candidates) {
        val normalizedSource = source.replace(WHITESPACE_REGEX, " ").trim()
        findSnippetNeedle(normalizedSource, cleanQuery, fallbackTokens)?.let { (matchIndex, len) ->
            val start = (matchIndex - SNIPPET_CONTEXT_RADIUS).coerceAtLeast(0)
            val end =
                (matchIndex + len + SNIPPET_CONTEXT_RADIUS).coerceAtMost(normalizedSource.length)
            val prefix = if (start > 0) "…" else ""
            val suffix = if (end < normalizedSource.length) "…" else ""
            return "$prefix${normalizedSource.substring(start, end).trim()}$suffix"
        }
    }
    return null
}

private fun findSnippetNeedle(
    normalizedSource: String,
    cleanQuery: String,
    fallbackTokens: List<String>,
): Pair<Int, Int>? {
    val direct = normalizedSource.indexOf(cleanQuery, ignoreCase = true)
    if (direct != -1) {
        return direct to cleanQuery.length
    }
    for (token in fallbackTokens) {
        val tokenIdx = normalizedSource.indexOf(token, ignoreCase = true)
        if (tokenIdx != -1) {
            return tokenIdx to token.length
        }
    }
    return null
}

private fun stripBasicHtmlTags(raw: String): String = cleanSearchSnippetText(raw)

private const val MIN_SNIPPET_QUERY_LEN = 2
private const val SNIPPET_CONTEXT_RADIUS = 48
private val WHITESPACE_REGEX = Regex("""\s+""")
