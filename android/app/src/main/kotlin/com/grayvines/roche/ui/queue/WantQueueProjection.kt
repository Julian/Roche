package com.grayvines.roche.ui.queue

import com.grayvines.roche.core.extractCleanDomain
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.data.catalog.WANT_ADDED_AT_DESC_COMPARATOR
import com.grayvines.roche.data.catalog.WantQueueSort
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.components.formatRelativeTimeAgo
import java.time.Instant
import java.util.Locale

internal fun filterAndSortWantQueueEntries(
    entries: List<RankedCatalogEntry>,
    sort: WantQueueSort,
    query: String,
    selectedKind: EntryKind?,
): List<RankedCatalogEntry> =
    sortWantQueueEntries(filterWantQueueEntries(entries, query, selectedKind), sort)

internal fun filterWantQueueEntries(
    entries: List<RankedCatalogEntry>,
    query: String,
    selectedKind: EntryKind?,
): List<RankedCatalogEntry> {
    val needle = query.trim()
    if (needle.isEmpty() && selectedKind == null) return entries
    return entries.filter { item ->
        val matchesKind = selectedKind == null || item.entry.kind == selectedKind
        val matchesQuery = needle.isEmpty() || matchesWantQueueQuery(item.entry, needle)
        matchesKind && matchesQuery
    }
}

private fun matchesWantQueueQuery(entry: CatalogEntryItem, needle: String): Boolean =
    stripInlineMathDelimiters(entry.title).contains(needle, ignoreCase = true) ||
        entry.creators.any { stripInlineMathDelimiters(it).contains(needle, ignoreCase = true) } ||
        entry.url?.let(::extractCleanDomain)?.contains(needle, ignoreCase = true) == true ||
        entry.kind.displayLabel.contains(needle, ignoreCase = true)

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
                    .thenBy(String.CASE_INSENSITIVE_ORDER) {
                        stripInlineMathDelimiters(it.entry.title)
                    }
                    .thenBy { it.entry.id }
            )
        WantQueueSort.NEWEST_PUBLISHED ->
            entries.sortedWith(
                compareByDescending<RankedCatalogEntry> {
                        wantPublishedSortKey(it.entry).isNotEmpty()
                    }
                    .thenByDescending { wantPublishedSortKey(it.entry) }
                    .thenByDescending { it.addedAt.orEmpty() }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) {
                        stripInlineMathDelimiters(it.entry.title)
                    }
            )
        WantQueueSort.TITLE_ASC ->
            entries.sortedWith(
                compareBy<RankedCatalogEntry, String>(String.CASE_INSENSITIVE_ORDER) {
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

internal fun buildWantMetaLine(
    item: RankedCatalogEntry,
    now: Instant = Instant.now(),
    duration: String? = null,
): String = buildList {
    val cleanCreators =
        item.entry.creators.map(::stripInlineMathDelimiters).filter { it.isNotEmpty() }
    if (cleanCreators.isNotEmpty()) add(cleanCreators.joinToString(", "))
    val domain = item.entry.url?.let(::extractCleanDomain)?.takeIf { it.isNotBlank() }
    if (domain != null) add(domain)
    duration?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
    add(item.entry.kind.displayLabel)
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
