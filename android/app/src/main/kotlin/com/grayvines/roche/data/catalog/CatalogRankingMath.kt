package com.grayvines.roche.data.catalog

import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ranking.EpRankingEngine
import uniffi.roche_core.RankableItemRef
import uniffi.roche_core_ffi.rankingSortItemIndicesByScoreAndTitle
import uniffi.roche_core_ffi.rankingSplitComparedBandIndices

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
    val refs = buildRankableRefs(items, scores, idOf, titleOf)
    val split = rankingSplitComparedBandIndices(items = refs, hasUncompared = hasUncomparedEntries)
    return PartitionedBands(
        bandAbove = split.above.mapNotNull { items.getOrNull(it.toInt()) },
        bandZeroCompared = split.zeroCompared.mapNotNull { items.getOrNull(it.toInt()) },
        bandBelow = split.below.mapNotNull { items.getOrNull(it.toInt()) },
    )
}

internal fun <T : Any> sortItemsByScoreAndTitle(
    items: List<T>,
    scores: Map<String, EpRankingEngine.Score>,
    idOf: (T) -> String,
    titleOf: (T) -> String,
): List<T> {
    if (items.isEmpty()) return emptyList()
    val refs = buildRankableRefs(items, scores, idOf, titleOf)
    return rankingSortItemIndicesByScoreAndTitle(refs).mapNotNull { items.getOrNull(it.toInt()) }
}

private fun <T : Any> buildRankableRefs(
    items: List<T>,
    scores: Map<String, EpRankingEngine.Score>,
    idOf: (T) -> String,
    titleOf: (T) -> String,
): List<RankableItemRef> = items.map { item ->
    val id = idOf(item)
    RankableItemRef(id = id, title = titleOf(item), mean = scores[id]?.mean ?: 0.0)
}
