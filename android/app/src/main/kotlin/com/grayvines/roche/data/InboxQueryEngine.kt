package com.grayvines.roche.data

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
        else -> entry.inFeedInbox && matchesInboxFilter(entry, filter, formatFilter)
    }

internal fun matchesInboxFilter(
    entry: InboxEntry,
    filter: InboxFilter,
    formatFilter: InboxFormatFilter = InboxFormatFilter.ALL,
): Boolean {
    val legacyFormat = InboxFormatFilter.fromLegacyInboxFilter(filter)
    val effectiveFormat =
        if (formatFilter != InboxFormatFilter.ALL) {
            formatFilter
        } else {
            legacyFormat ?: InboxFormatFilter.ALL
        }
    val matchesStatus =
        when {
            legacyFormat != null -> entry.isNew
            filter == InboxFilter.UNREAD -> entry.isNew
            filter == InboxFilter.FINISHED -> entry.isFinished
            filter == InboxFilter.ARCHIVED -> entry.isDismissed
            filter == InboxFilter.ALL -> true
            filter == InboxFilter.STARRED -> entry.isFavorite
            else -> entry.isNew
        }
    return matchesStatus && matchesInboxFormatFilter(entry, effectiveFormat)
}

internal fun matchesInboxFormatFilter(
    entry: InboxEntry,
    formatFilter: InboxFormatFilter,
): Boolean =
    when (formatFilter) {
        InboxFormatFilter.ALL -> true
        InboxFormatFilter.ARTICLES -> entry.contentType == ContentType.ARTICLE
        InboxFormatFilter.PAPERS -> entry.contentType == ContentType.PDF
        InboxFormatFilter.VIDEOS -> entry.contentType == ContentType.VIDEO
        InboxFormatFilter.PODCASTS -> entry.isPodcastEpisode
        InboxFormatFilter.AUDIO -> entry.isPlayableAudio
    }

internal enum class SearchScopeFilter(val label: String) {
    ALL("All"),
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
        SearchScopeFilter.CATALOG,
        SearchScopeFilter.LISTS,
        SearchScopeFilter.DIARY -> false
        SearchScopeFilter.UNREAD -> entry.isNew
        SearchScopeFilter.STARRED -> entry.isFavorite
        SearchScopeFilter.ARTICLES -> entry.contentType == ContentType.ARTICLE
        SearchScopeFilter.PAPERS -> entry.contentType == ContentType.PDF
        SearchScopeFilter.VIDEOS -> entry.contentType == ContentType.VIDEO
        SearchScopeFilter.PODCASTS -> entry.isPodcastEpisode
        SearchScopeFilter.AUDIO -> entry.isPlayableAudio
    }

internal fun matchesSearchQuery(entry: InboxEntry, normalizedQuery: String): Boolean {
    if (normalizedQuery.isBlank()) return true
    val cleanQuery = normalizedQuery.trimStart('#')
    if (cleanQuery.isBlank()) return true
    return entry.title.contains(cleanQuery, ignoreCase = true) ||
        entry.feedTitle.contains(cleanQuery, ignoreCase = true) ||
        entry.author?.contains(cleanQuery, ignoreCase = true) == true ||
        entry.url.contains(cleanQuery, ignoreCase = true) ||
        entry.summary?.contains(cleanQuery, ignoreCase = true) == true ||
        entry.contentText?.contains(cleanQuery, ignoreCase = true) == true ||
        entry.contentHtml?.contains(cleanQuery, ignoreCase = true) == true ||
        entry.tags.any { it.contains(cleanQuery, ignoreCase = true) }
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

private fun stripBasicHtmlTags(raw: String): String =
    raw.replace(HTML_TAG_STRIP_REGEX, " ").replace("&nbsp;", " ")

private const val MIN_SNIPPET_QUERY_LEN = 2
private const val SNIPPET_CONTEXT_RADIUS = 48
private val HTML_TAG_STRIP_REGEX = Regex("""<[^>]+>""")
private val WHITESPACE_REGEX = Regex("""\s+""")
