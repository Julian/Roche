package com.grayvines.roche.data.catalog

import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ranking.EpRankingEngine
import java.util.Locale
import kotlin.math.abs

internal data class VirtualQuantileResult(
    val bucketByComparedId: Map<String, Int> = emptyMap(),
    val defaultBucket: Int? = null,
    val tierCounts: Map<Char, Int> = emptyMap(),
)

internal data class ComparedMemberStub(
    val id: String,
    val kind: EntryKind,
    val title: String,
)

internal data class ComparedBands(
    val bandAbove: List<CatalogEntryItem> = emptyList(),
    val bandZeroCompared: List<CatalogEntryItem> = emptyList(),
    val bandBelow: List<CatalogEntryItem> = emptyList(),
)

internal data class ComparedStubBands(
    val bandAbove: List<ComparedMemberStub> = emptyList(),
    val bandZeroCompared: List<ComparedMemberStub> = emptyList(),
    val bandBelow: List<ComparedMemberStub> = emptyList(),
)

/**
 * Exact O(K log K) equivalent of [EpRankingEngine.rescaleToQuantiles] when a population has
 * `comparedScores.size` compared items plus [uncomparedCount] uncompared items (all with prior
 * `mean = 0.0`).
 */
internal fun computeQuantilesWithUncompared(
    comparedScores: Map<String, EpRankingEngine.Score>,
    uncomparedCount: Int,
    nQuantiles: Int = EpRankingEngine.N_QUANTILES,
): VirtualQuantileResult {
    val safeUncompared = uncomparedCount.coerceAtLeast(0)
    if (comparedScores.isEmpty() && safeUncompared == 0 || nQuantiles <= 0) {
        return VirtualQuantileResult()
    }
    val result =
        EpRankingEngine.rescaleToQuantilesWithUncompared(
            comparedScores = comparedScores,
            uncomparedCount = safeUncompared,
            nQuantiles = nQuantiles,
        )
    val tierCounts = LinkedHashMap<Char, Int>()
    for (bucket in result.compared.values) {
        val tier = EpRankingEngine.tierLabel(bucket)
        tierCounts[tier] = (tierCounts[tier] ?: 0) + 1
    }
    val defaultBucket = result.uncompared
    if (safeUncompared > 0 && defaultBucket != null) {
        val tier = EpRankingEngine.tierLabel(defaultBucket)
        tierCounts[tier] = (tierCounts[tier] ?: 0) + safeUncompared
    }
    return VirtualQuantileResult(
        bucketByComparedId = result.compared,
        defaultBucket = defaultBucket,
        tierCounts = tierCounts,
    )
}

internal fun computeGlobalTierIndex(
    consumedCountByKind: Map<EntryKind, Int>,
    comparedConsumedByKind: Map<EntryKind, List<String>>,
    globalScores: Map<String, EpRankingEngine.Score>,
    globalOrderings: List<List<List<String>>>,
): GlobalTierIndex {
    if (globalOrderings.isEmpty() || comparedConsumedByKind.isEmpty()) {
        return GlobalTierIndex()
    }
    val orderedIds = HashSet<String>(globalScores.size)
    for (ord in globalOrderings) {
        for (group in ord) {
            orderedIds.addAll(group)
        }
    }
    val tierByCompared = HashMap<String, Char>()
    val defaultTierByKind = HashMap<EntryKind, Char>()
    for ((kind, totalCount) in consumedCountByKind) {
        val comparedIds = comparedConsumedByKind[kind].orEmpty().distinct()
        if (comparedIds.none { it in orderedIds }) continue
        val comparedScores = comparedIds.associateWith { id ->
            globalScores[id] ?: EpRankingEngine.Score()
        }
        val uncomparedCount = (totalCount - comparedScores.size).coerceAtLeast(0)
        val result = computeQuantilesWithUncompared(comparedScores, uncomparedCount)
        for ((id, bucket) in result.bucketByComparedId) {
            tierByCompared[id] = EpRankingEngine.tierLabel(bucket)
        }
        result.defaultBucket?.let { bucket ->
            defaultTierByKind[kind] = EpRankingEngine.tierLabel(bucket)
        }
    }
    return GlobalTierIndex(
        tierByComparedEntryId = tierByCompared,
        defaultTierByKind = defaultTierByKind,
    )
}

/**
 * Splits a collection's compared entries into three ordered bands around the uncompared `mean =
 * 0.0` tie-group (`bandAbove`, `bandZeroCompared`, `bandBelow`) matching
 * [sortEntriesByScoreAndTitle].
 */
internal fun splitComparedBands(
    comparedEntries: List<CatalogEntryItem>,
    scores: Map<String, EpRankingEngine.Score>,
    hasUncomparedEntries: Boolean,
): ComparedBands {
    val bands =
        splitIntoComparedBands(
            items = comparedEntries,
            scores = scores,
            hasUncomparedEntries = hasUncomparedEntries,
            idOf = CatalogEntryItem::id,
            titleOf = CatalogEntryItem::title,
        )
    return ComparedBands(
        bandAbove = bands.bandAbove,
        bandZeroCompared = bands.bandZeroCompared,
        bandBelow = bands.bandBelow,
    )
}

/**
 * Lightweight equivalent of [splitComparedBands] operating directly on [ComparedMemberStub]s so
 * [BandedRankingEngine] defers full entry + identifier hydration to the rendered page slice.
 */
internal fun splitComparedStubBands(
    comparedStubs: List<ComparedMemberStub>,
    scores: Map<String, EpRankingEngine.Score>,
    hasUncomparedEntries: Boolean,
): ComparedStubBands {
    val bands =
        splitIntoComparedBands(
            items = comparedStubs,
            scores = scores,
            hasUncomparedEntries = hasUncomparedEntries,
            idOf = ComparedMemberStub::id,
            titleOf = ComparedMemberStub::title,
        )
    return ComparedStubBands(
        bandAbove = bands.bandAbove,
        bandZeroCompared = bands.bandZeroCompared,
        bandBelow = bands.bandBelow,
    )
}

private data class PartitionedBands<T>(
    val bandAbove: List<T> = emptyList(),
    val bandZeroCompared: List<T> = emptyList(),
    val bandBelow: List<T> = emptyList(),
)

private fun <T : Any> splitIntoComparedBands(
    items: List<T>,
    scores: Map<String, EpRankingEngine.Score>,
    hasUncomparedEntries: Boolean,
    idOf: (T) -> String,
    titleOf: (T) -> String,
): PartitionedBands<T> {
    if (items.isEmpty()) return PartitionedBands()
    if (!hasUncomparedEntries) {
        return PartitionedBands(bandAbove = sortItemsByScoreAndTitle(items, scores, idOf, titleOf))
    }
    // Walk ascending using the exact same comparator and tie-grouping direction as
    // computeQuantilesWithUncompared so every entry in bandZeroCompared is guaranteed to share
    // defaultBucket with uncompared items. A null sentinel stands in for the uncompared mean = 0.0
    // prior and sorts before any real id on exact ties (matching key "").
    val sortedAsc =
        ArrayList<T?>(items.size + 1).apply {
            addAll(items)
            add(null)
            sortWith { a, b ->
                val cmp = bandMean(a, scores, idOf).compareTo(bandMean(b, scores, idOf))
                if (cmp != 0) cmp else bandSortKey(a, idOf).compareTo(bandSortKey(b, idOf))
            }
        }
    val above = ArrayList<T>()
    val zero = ArrayList<T>()
    val below = ArrayList<T>()
    partitionSortedAscIntoBands(sortedAsc, scores, idOf, above, zero, below)
    val tieComparator = titleAndIdComparator(idOf, titleOf)
    return PartitionedBands(
        bandAbove = sortItemsByScoreAndTitle(above, scores, idOf, titleOf),
        bandZeroCompared = zero.sortedWith(tieComparator),
        bandBelow = sortItemsByScoreAndTitle(below, scores, idOf, titleOf),
    )
}

private fun <T : Any> bandSortKey(item: T?, idOf: (T) -> String): String =
    if (item == null) "" else idOf(item)

private fun <T : Any> bandMean(
    item: T?,
    scores: Map<String, EpRankingEngine.Score>,
    idOf: (T) -> String,
): Double = if (item == null) 0.0 else scoreMean(idOf(item), scores)

private fun scoreMean(id: String, scores: Map<String, EpRankingEngine.Score>): Double =
    (scores[id] ?: EpRankingEngine.Score()).mean

private fun <T : Any> titleAndIdComparator(
    idOf: (T) -> String,
    titleOf: (T) -> String,
): Comparator<T> =
    compareBy<T> { stripInlineMathDelimiters(titleOf(it)).lowercase(Locale.ROOT) }.thenBy(idOf)

internal fun <T : Any> sortItemsByScoreAndTitle(
    items: List<T>,
    scores: Map<String, EpRankingEngine.Score>,
    idOf: (T) -> String,
    titleOf: (T) -> String,
): List<T> {
    val sorted =
        items
            .sortedWith { a, b ->
                val meanCmp = scoreMean(idOf(b), scores).compareTo(scoreMean(idOf(a), scores))
                if (meanCmp != 0) {
                    meanCmp
                } else {
                    val titleA = stripInlineMathDelimiters(titleOf(a)).lowercase(Locale.ROOT)
                    val titleB = stripInlineMathDelimiters(titleOf(b)).lowercase(Locale.ROOT)
                    val titleCmp = titleA.compareTo(titleB)
                    if (titleCmp != 0) titleCmp else idOf(a).compareTo(idOf(b))
                }
            }
            .toMutableList()
    val tieComparator = titleAndIdComparator(idOf, titleOf)
    var tieStart = 0
    while (tieStart < sorted.size) {
        val baseMean = scoreMean(idOf(sorted[tieStart]), scores)
        var tieEnd = tieStart + 1
        while (
            tieEnd < sorted.size &&
                abs(scoreMean(idOf(sorted[tieEnd]), scores) - baseMean) <=
                    EpRankingEngine.MEAN_TIE_EPSILON
        ) {
            tieEnd += 1
        }
        if (tieEnd - tieStart > 1) {
            sorted.subList(tieStart, tieEnd).sortWith(tieComparator)
        }
        tieStart = tieEnd
    }
    return sorted
}

private fun <T : Any> partitionSortedAscIntoBands(
    sortedAsc: List<T?>,
    scores: Map<String, EpRankingEngine.Score>,
    idOf: (T) -> String,
    above: MutableList<T>,
    zero: MutableList<T>,
    below: MutableList<T>,
) {
    var seenZeroGroup = false
    var tieStart = 0
    while (tieStart < sortedAsc.size) {
        val baseMean = bandMean(sortedAsc[tieStart], scores, idOf)
        var tieEnd = tieStart + 1
        while (
            tieEnd < sortedAsc.size &&
                abs(bandMean(sortedAsc[tieEnd], scores, idOf) - baseMean) <=
                    EpRankingEngine.MEAN_TIE_EPSILON
        ) {
            tieEnd += 1
        }
        val slice = sortedAsc.subList(tieStart, tieEnd)
        val isZeroGroup = slice.any { it == null }
        val realItems = slice.filterNotNull()
        when {
            isZeroGroup -> {
                seenZeroGroup = true
                zero.addAll(realItems)
            }
            !seenZeroGroup -> {
                below.addAll(realItems)
            }
            else -> {
                above.addAll(realItems)
            }
        }
        tieStart = tieEnd
    }
}
