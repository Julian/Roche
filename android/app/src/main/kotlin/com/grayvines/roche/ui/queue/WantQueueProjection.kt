package com.grayvines.roche.ui.queue

import com.grayvines.roche.core.SORT_TITLE_COMPARATOR
import com.grayvines.roche.core.extractCleanDomain
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.data.catalog.WANT_ADDED_AT_DESC_COMPARATOR
import com.grayvines.roche.data.catalog.WantQueueSort
import com.grayvines.roche.data.cleanSearchQuery
import com.grayvines.roche.data.normalizeForSearchFolded
import com.grayvines.roche.data.resolveSearchableFeedTitle
import com.grayvines.roche.data.stripUrlScheme
import com.grayvines.roche.data.tokenizeSearchQuery
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.ui.components.formatRelativeTimeAgo
import com.grayvines.roche.ui.shell.InProgressItem
import java.time.Instant
import java.util.Locale

internal fun resolveQueueEntryFeedTitle(entry: InboxEntry?): String? =
    resolveSearchableFeedTitle(entry?.feedId, entry?.feedTitle)

internal fun resolveWantEntryFeedTitle(
    entryId: String,
    feedTitleByEntryId: Map<String, String>,
    entryById: Map<String, InboxEntry>,
): String? = feedTitleByEntryId[entryId] ?: resolveQueueEntryFeedTitle(entryById[entryId])

internal fun filterAndSortWantQueueEntries(
    entries: List<RankedCatalogEntry>,
    sort: WantQueueSort,
    query: String,
    selectedKind: EntryKind?,
    feedTitleProvider: (String) -> String? = { null },
): List<RankedCatalogEntry> =
    sortWantQueueEntries(
        filterWantQueueEntries(entries, query, selectedKind, feedTitleProvider),
        sort,
    )

internal fun filterWantQueueEntries(
    entries: List<RankedCatalogEntry>,
    query: String,
    selectedKind: EntryKind?,
    feedTitleProvider: (String) -> String? = { null },
): List<RankedCatalogEntry> {
    val hasRawQuery = cleanSearchQuery(query).isNotEmpty()
    val foldedTokens = tokenizeFoldedQueueQuery(query)
    if (!hasRawQuery && selectedKind == null) return entries
    if (hasRawQuery && foldedTokens.isEmpty()) return emptyList()
    return entries.filter { item ->
        val matchesKind = selectedKind == null || item.entry.kind == selectedKind
        val matchesQuery =
            foldedTokens.isEmpty() ||
                matchesWantQueueTokens(item.entry, foldedTokens, feedTitleProvider(item.entry.id))
        matchesKind && matchesQuery
    }
}

internal fun filterInProgressItems(
    items: List<InProgressItem>,
    query: String,
    selectedKind: EntryKind?,
    feedTitleProvider: (String) -> String? = { null },
): List<InProgressItem> {
    val hasRawQuery = cleanSearchQuery(query).isNotEmpty()
    val foldedTokens = tokenizeFoldedQueueQuery(query)
    if (!hasRawQuery && selectedKind == null) return items
    if (hasRawQuery && foldedTokens.isEmpty()) return emptyList()
    return items.filter { item ->
        when (item) {
            is InProgressItem.ReaderItem ->
                matchesReaderInProgress(
                    entry = item.entry,
                    selectedKind = selectedKind,
                    foldedTokens = foldedTokens,
                    extraFeedTitle = feedTitleProvider(item.entry.id),
                )
            is InProgressItem.StartedCatalogItem ->
                matchesStartedInProgress(
                    item = item.item,
                    selectedKind = selectedKind,
                    foldedTokens = foldedTokens,
                    feedTitle = feedTitleProvider(item.item.entryId),
                )
        }
    }
}

private fun tokenizeFoldedQueueQuery(query: String): List<String> =
    tokenizeSearchQuery(query).map(::normalizeForSearchFolded).filter { it.isNotEmpty() }

private fun matchesWantQueueTokens(
    entry: CatalogEntryItem,
    foldedTokens: List<String>,
    feedTitle: String?,
): Boolean {
    val haystacks = buildList {
        addFoldedTextVariants(entry.title)
        feedTitle?.let { addFoldedTextVariants(it) }
        entry.creators.forEach { addFoldedTextVariants(it) }
        entry.url?.let { addFoldedUrlVariants(it) }
        add(normalizeForSearchFolded(entry.kind.displayLabel))
    }
    return foldedTokens.all { token -> haystacks.any { it.contains(token) } }
}

private fun matchesReaderInProgress(
    entry: InboxEntry,
    selectedKind: EntryKind?,
    foldedTokens: List<String>,
    extraFeedTitle: String?,
): Boolean {
    if (selectedKind != null && entry.entryKind != selectedKind) return false
    if (foldedTokens.isEmpty()) return true
    val haystacks = buildList {
        addFoldedTextVariants(entry.title)
        entry.author?.let { addFoldedTextVariants(it) }
        resolveQueueEntryFeedTitle(entry)?.let { addFoldedTextVariants(it) }
        extraFeedTitle?.let { addFoldedTextVariants(it) }
        addFoldedUrlVariants(entry.url)
        add(normalizeForSearchFolded(entry.entryKind.displayLabel))
    }
    return foldedTokens.all { token -> haystacks.any { it.contains(token) } }
}

private fun matchesStartedInProgress(
    item: DiaryEntryItem,
    selectedKind: EntryKind?,
    foldedTokens: List<String>,
    feedTitle: String?,
): Boolean {
    if (selectedKind != null && item.kind != selectedKind) return false
    if (foldedTokens.isEmpty()) return true
    val haystacks = buildList {
        addFoldedTextVariants(item.title)
        item.creators.forEach { addFoldedTextVariants(it) }
        feedTitle?.let { addFoldedTextVariants(it) }
        item.url?.let { addFoldedUrlVariants(it) }
        item.notes?.let { addFoldedTextVariants(it) }
        add(normalizeForSearchFolded(item.kind.displayLabel))
    }
    return foldedTokens.all { token -> haystacks.any { it.contains(token) } }
}

private fun MutableList<String>.addFoldedTextVariants(raw: String) {
    if (raw.isBlank()) return
    add(normalizeForSearchFolded(stripInlineMathDelimiters(raw)))
    add(normalizeForSearchFolded(raw))
}

private fun MutableList<String>.addFoldedUrlVariants(rawUrl: String) {
    if (rawUrl.isBlank()) return
    extractCleanDomain(rawUrl).takeIf { it.isNotBlank() }?.let { add(normalizeForSearchFolded(it)) }
    add(normalizeForSearchFolded(stripUrlScheme(rawUrl)))
}

internal fun sortWantQueueEntries(
    entries: List<RankedCatalogEntry>,
    sort: WantQueueSort,
): List<RankedCatalogEntry> =
    when (sort) {
        WantQueueSort.RECENTLY_ADDED -> entries.sortedWith(WANT_ADDED_AT_DESC_COMPARATOR)
        WantQueueSort.PRIORITY ->
            entries.sortedWith(
                compareBy<RankedCatalogEntry> { it.rank }
                    .thenByDescending { it.scoreOutOfTen }
                    .thenBy(SORT_TITLE_COMPARATOR) { stripInlineMathDelimiters(it.entry.title) }
                    .thenBy { it.entry.id }
            )
        WantQueueSort.NEWEST_PUBLISHED ->
            entries.sortedWith(
                compareByDescending<RankedCatalogEntry> {
                        wantPublishedSortKey(it.entry).isNotEmpty()
                    }
                    .thenByDescending { wantPublishedSortKey(it.entry) }
                    .thenByDescending { it.addedAt.orEmpty() }
                    .thenBy(SORT_TITLE_COMPARATOR) { stripInlineMathDelimiters(it.entry.title) }
            )
        WantQueueSort.TITLE_ASC ->
            entries.sortedWith(
                compareBy<RankedCatalogEntry, String>(SORT_TITLE_COMPARATOR) {
                        stripInlineMathDelimiters(it.entry.title)
                    }
                    .thenBy { it.entry.id }
            )
    }

private fun wantPublishedSortKey(entry: CatalogEntryItem): String {
    val published = entry.publishedAt?.trim().orEmpty()
    if (published.isNotEmpty()) return published
    val year = entry.releaseYear?.takeIf { it > 0 } ?: return ""
    return "%04d-00-00".format(Locale.US, year)
}

internal fun buildWantMetaCoreParts(
    entry: CatalogEntryItem,
    duration: String? = null,
    includeReleaseYear: Boolean = !entry.kind.isReaderOpenable,
    includeCreatorsForReader: Boolean = true,
): List<String> = buildList {
    val includeCreators = includeCreatorsForReader || !entry.kind.isReaderOpenable
    val cleanCreators =
        if (includeCreators) {
            entry.creators.map(::stripInlineMathDelimiters).filter { it.isNotEmpty() }
        } else {
            emptyList()
        }
    if (cleanCreators.isNotEmpty()) add(cleanCreators.joinToString(", "))
    if (includeReleaseYear) {
        entry.releaseYear?.takeIf { it > 0 }?.let { add(it.toString()) }
    }
    val domain = entry.url?.let(::extractCleanDomain)?.takeIf { it.isNotBlank() }
    if (domain != null) add(domain)
    duration?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
    add(entry.kind.displayLabel)
}

internal fun buildWantMetaLine(
    item: RankedCatalogEntry,
    now: Instant = Instant.now(),
    duration: String? = null,
): String = buildList {
    addAll(buildWantMetaCoreParts(item.entry, duration = duration))
    val addedRel =
        item.addedAt
            ?.takeIf { it.isNotBlank() }
            ?.let { raw ->
                formatRelativeTimeAgo(isoTimestamp = raw, fallback = "", now = now).takeIf {
                    it.isNotEmpty()
                }
            }
    if (addedRel != null) add(addedRel)
}
    .joinToString(" · ")
