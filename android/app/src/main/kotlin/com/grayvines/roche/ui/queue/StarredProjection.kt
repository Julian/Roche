package com.grayvines.roche.ui.queue

import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.ui.catalog.CatalogCollectionUiState

internal sealed interface StarredDisplayRow {
    val stableKey: String

    data class ReaderRow(val entry: InboxEntry) : StarredDisplayRow {
        override val stableKey: String = entry.id
    }

    data class CatalogRow(val item: RankedCatalogEntry) : StarredDisplayRow {
        override val stableKey: String = "cat_${item.entry.id}"
    }
}

internal enum class StarredFilterTab(
    val key: String,
    val label: String,
    val emptyPluralLabel: String,
    val testTag: String,
    val sqlKinds: Set<EntryKind>,
) {
    ALL("all", "All", "items", "starred_filter_all", emptySet()),
    ARTICLES(
        "articles",
        "Articles",
        "articles",
        "starred_filter_articles",
        setOf(EntryKind.ARTICLE),
    ),
    PAPERS("papers", "Papers", "papers", "starred_filter_papers", setOf(EntryKind.PAPER)),
    VIDEOS(
        "videos",
        "Videos",
        "videos",
        "starred_filter_videos",
        setOf(EntryKind.VIDEO, EntryKind.CHANNEL),
    ),
    PODCASTS(
        "podcasts",
        "Podcasts",
        "podcasts",
        "starred_filter_podcasts",
        setOf(EntryKind.PODCAST_EPISODE, EntryKind.PODCAST),
    ),
    AUDIO(
        "audio",
        "Audio",
        "audio items",
        "starred_filter_audio",
        setOf(EntryKind.PODCAST_EPISODE, EntryKind.PODCAST),
    ),
    CATALOG(
        "catalog",
        "Catalog",
        "catalog items",
        "starred_filter_catalog",
        STARRED_CATALOG_KINDS,
    ),
}

internal data class StarredFilterChipSpec(
    val key: String,
    val label: String,
    val emptyPluralLabel: String,
    val testTag: String,
    val sqlKinds: Set<EntryKind>,
    val fixedTab: StarredFilterTab? = null,
    val catalogKind: EntryKind? = null,
)

internal fun buildOrderedStarredRows(
    starredEntries: List<InboxEntry>,
    starredCollection: CatalogCollectionUiState,
    starredCatalogEntryIds: Set<String>,
): List<StarredDisplayRow> {
    val readerById = starredEntries.associateBy { it.id }
    val catalogRanked = starredCollection.entries
    val seenIds = HashSet<String>(readerById.size + catalogRanked.size)
    val includeRemainingReaders = !starredCollection.hasMore
    return buildList {
        catalogRanked.forEach { catItem ->
            if (seenIds.add(catItem.entry.id)) {
                add(toStarredDisplayRow(catItem, readerById))
            }
        }
        starredEntries
            .filter { includeRemainingReaders || it.id !in starredCatalogEntryIds }
            .forEach { readerEntry ->
                if (seenIds.add(readerEntry.id)) {
                    add(StarredDisplayRow.ReaderRow(readerEntry))
                }
            }
    }
}

private fun toStarredDisplayRow(
    catItem: RankedCatalogEntry,
    readerById: Map<String, InboxEntry>,
): StarredDisplayRow =
    readerById[catItem.entry.id]?.let(StarredDisplayRow::ReaderRow)
        ?: StarredDisplayRow.CatalogRow(catItem)

internal fun buildStarredFilterChips(
    allCount: Int,
    kindCounts: List<Pair<EntryKind, Int>>,
): List<StarredFilterChipSpec> = buildList {
    StarredFilterTab.entries.forEach { tab ->
        add(
            StarredFilterChipSpec(
                key = tab.key,
                label = if (tab == StarredFilterTab.ALL) "All ($allCount)" else tab.label,
                emptyPluralLabel = tab.emptyPluralLabel,
                testTag = tab.testTag,
                sqlKinds = tab.sqlKinds,
                fixedTab = tab,
            )
        )
    }
    kindCounts.forEach { (kind, count) ->
        if (kind !in STARRED_READER_FILTER_KINDS && count > 0) {
            add(
                StarredFilterChipSpec(
                    key = "kind_${kind.wireValue}",
                    label = "${kind.systemListTitle} ($count)",
                    emptyPluralLabel = kind.systemListTitle.lowercase(),
                    testTag = "starred_filter_${kind.wireValue}",
                    sqlKinds = setOf(kind),
                    catalogKind = kind,
                )
            )
        }
    }
}

internal fun matchesStarredChip(row: StarredDisplayRow, chip: StarredFilterChipSpec): Boolean {
    val fixed = chip.fixedTab
    if (fixed != null) return matchesStarredFilter(row, fixed)
    val targetKind = chip.catalogKind ?: return true
    return when (row) {
        is StarredDisplayRow.ReaderRow -> row.entry.entryKind == targetKind
        is StarredDisplayRow.CatalogRow -> row.item.entry.kind == targetKind
    }
}

internal fun resolveStarredTotalCount(
    starredCollection: CatalogCollectionUiState,
    starredCatalogEntryIds: Set<String>,
    orderedCount: Int,
): Int =
    if (starredCollection.isLoaded) {
        maxOf(starredCollection.totalCount, orderedCount)
    } else {
        maxOf(orderedCount, starredCatalogEntryIds.size)
    }

private fun matchesStarredFilter(row: StarredDisplayRow, filter: StarredFilterTab): Boolean =
    when (filter) {
        StarredFilterTab.ALL -> true
        StarredFilterTab.CATALOG -> row is StarredDisplayRow.CatalogRow
        StarredFilterTab.ARTICLES -> matchesStarredContentType(row, ContentType.ARTICLE)
        StarredFilterTab.PAPERS -> matchesStarredContentType(row, ContentType.PDF)
        StarredFilterTab.VIDEOS -> matchesStarredContentType(row, ContentType.VIDEO)
        StarredFilterTab.PODCASTS ->
            when (row) {
                is StarredDisplayRow.ReaderRow -> row.entry.isPodcastEpisode
                is StarredDisplayRow.CatalogRow ->
                    row.item.entry.kind == EntryKind.PODCAST_EPISODE ||
                        row.item.entry.kind == EntryKind.PODCAST
            }
        StarredFilterTab.AUDIO ->
            when (row) {
                is StarredDisplayRow.ReaderRow -> row.entry.isPlayableAudio
                is StarredDisplayRow.CatalogRow ->
                    row.item.entry.kind == EntryKind.PODCAST_EPISODE ||
                        row.item.entry.kind == EntryKind.PODCAST
            }
    }

private fun matchesStarredContentType(row: StarredDisplayRow, target: ContentType): Boolean =
    when (row) {
        is StarredDisplayRow.ReaderRow -> row.entry.contentType == target
        is StarredDisplayRow.CatalogRow ->
            when (row.item.entry.kind) {
                EntryKind.PODCAST_EPISODE,
                EntryKind.PODCAST -> target == ContentType.AUDIO
                EntryKind.ARTICLE -> target == ContentType.ARTICLE
                EntryKind.PAPER -> target == ContentType.PDF
                EntryKind.VIDEO,
                EntryKind.CHANNEL -> target == ContentType.VIDEO
                else -> false
            }
    }

private val STARRED_INBOX_KINDS =
    setOf(EntryKind.ARTICLE, EntryKind.PAPER, EntryKind.VIDEO, EntryKind.PODCAST_EPISODE)

private val STARRED_CATALOG_KINDS: Set<EntryKind> =
    EntryKind.entries.filterTo(LinkedHashSet()) { it !in STARRED_INBOX_KINDS }

private val STARRED_READER_FILTER_KINDS =
    setOf(
        EntryKind.ARTICLE,
        EntryKind.PAPER,
        EntryKind.VIDEO,
        EntryKind.PODCAST_EPISODE,
        EntryKind.PODCAST,
        EntryKind.CHANNEL,
    )
