package com.grayvines.roche.data.catalog

import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.MergeRedirectIndex
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.isDynamic
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.ListStatusFilter

internal fun defaultListStatusFilter(
    spec: CollectionSpecEntity,
    hasGenerator: Boolean,
): ListStatusFilter {
    val role = CollectionRole.fromWireValue(spec.role)
    if (role == CollectionRole.WANT) return ListStatusFilter.ALL
    if (hasGenerator) return ListStatusFilter.ENGAGED
    if (spec.isDynamic && parseSimpleAllKindRule(spec.ruleJson) != null) {
        return ListStatusFilter.ENGAGED
    }
    return ListStatusFilter.ALL
}

internal fun parseSimpleAllKindRule(rawJson: String?): EntryKind? {
    val rule = parseDynamicCollectionRule(rawJson) ?: return null
    val isSimple =
        !rule.kind.isNullOrBlank() &&
            rule.kinds.isEmpty() &&
            rule.consumed == null &&
            rule.status.isNullOrBlank() &&
            rule.releaseYear == null &&
            rule.creator.isNullOrBlank() &&
            rule.creatorContains.isNullOrBlank()
    return if (isSimple) EntryKind.fromWireValueOrNull(rule.kind) else null
}

internal suspend fun loadGlobalComparedIds(
    dao: RocheDao,
    epScoreCache: EpScoreCache?,
): Set<String> {
    val scope =
        epScoreCache?.loadGlobalScopeSnapshot(dao)
            ?: buildColdScopeSnapshot(dao.getGlobalComparisons(), MergeRedirectIndex.load(dao))
    return scope.comparedIds.toSet()
}

internal suspend fun filterEntryIdsByStatusChunked(
    dao: RocheDao,
    ids: Collection<String>,
    status: ListStatusFilter,
    comparedJson: String?,
): Set<String> {
    if (ids.isEmpty()) return emptySet()
    if (status == ListStatusFilter.ALL) return ids.toSet()
    val out = HashSet<String>(ids.size)
    for (chunk in ids.distinct().chunked(CATALOG_SQL_BIND_CHUNK_SIZE)) {
        out.addAll(dao.filterEntryIdsByStatus(chunk, status.wireValue, comparedJson))
    }
    return out
}
