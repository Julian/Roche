package com.grayvines.roche.data.catalog

import com.grayvines.roche.core.SORT_TITLE_COMPARATOR
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.MergeRedirectIndex
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.buildSqlContainsPattern
import com.grayvines.roche.data.local.buildSqlPrefixPattern
import com.grayvines.roche.data.local.extractFtsTokenQueries
import com.grayvines.roche.data.local.followMergedIdInDao
import com.grayvines.roche.data.local.isDynamic
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryIdentifierDto
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.ListStatusFilter
import com.grayvines.roche.model.hasValidArtworkUrl
import com.grayvines.roche.ranking.EpRankingEngine
import com.grayvines.roche.ranking.RankClusterCandidate
import java.util.Locale
import kotlin.random.Random

internal const val DEFAULT_COLLECTION_PAGE_SIZE = 100
internal const val SMALL_COLLECTION_IN_MEMORY_LIMIT = 500
internal const val LARGE_RANK_UNCOMPARED_SAMPLE_SIZE = 64
internal const val RECENT_UNCOMPARED_LIMIT = 64
private const val RECENT_UNCOMPARED_SCAN_WINDOW = 512

internal data class RankClusterQuery(
    val focusEntryId: String? = null,
    val roundIndex: Int = 0,
    val forceRandomNext: Boolean = false,
    val maxK: Int = EpRankingEngine.MAX_K_DEFAULT,
    val excludedOpponentIds: Set<String> = emptySet(),
    val minConfusability: Double = EpRankingEngine.MIN_CONFUSABILITY,
    val unrestrictedRandomSeed: Boolean = false,
    val focused: FocusedRankSessionConfig = FocusedRankSessionConfig(),
    val kindFilter: EntryKind? = null,
)

internal suspend fun loadCollectionPageFromDao(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    epScoreCache: EpScoreCache?,
    statusFilter: ListStatusFilter? = null,
    tierFilter: Char? = null,
    kindFilter: EntryKind? = null,
    kindFilters: Set<EntryKind> = emptySet(),
    limit: Int = DEFAULT_COLLECTION_PAGE_SIZE,
    offset: Int = 0,
): CatalogCollectionPageResult {
    val safeLimit = limit.coerceAtLeast(1)
    val safeOffset = offset.coerceAtLeast(0)
    val effectiveKinds = kindFilters.ifEmpty { kindFilter?.let(::setOf) ?: emptySet() }
    val largeSource =
        if (isWantQueueCollection(spec)) null else resolveLargeBandedSource(dao, spec, epScoreCache)
    return largeSource?.let { source ->
        BandedRankingEngine(dao, source, epScoreCache)
            .loadPage(
                statusFilter = statusFilter,
                tierFilter = tierFilter,
                kindFilters = effectiveKinds,
                limit = safeLimit,
                offset = safeOffset,
            )
    }
        ?: loadSmallCollectionPage(
            dao = dao,
            spec = spec,
            epScoreCache = epScoreCache,
            statusFilter = statusFilter,
            tierFilter = tierFilter,
            kindFilters = effectiveKinds,
            limit = safeLimit,
            offset = safeOffset,
        )
}

private suspend fun resolveLargeBandedSource(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    epScoreCache: EpScoreCache?,
): BandedSourceAdapter? {
    if (!spec.isDynamic) {
        return resolveLargeManualSource(dao, spec, epScoreCache)
    }
    val simpleAllKind = parseSimpleAllKindRule(spec.ruleJson)
    if (simpleAllKind != null) {
        return resolveLargeAllKindSource(dao, spec.collectionId, simpleAllKind, epScoreCache)
    }
    val simpleConsumedKind = parseSimpleConsumedKindRule(spec.ruleJson) ?: return null
    val totalCount = dao.countConsumedEntriesForKind(simpleConsumedKind.wireValue)
    return if (totalCount > SMALL_COLLECTION_IN_MEMORY_LIMIT) {
        DynamicKindBandedSource(
            dao = dao,
            collectionId = spec.collectionId,
            kind = simpleConsumedKind,
            defaultStatus = ListStatusFilter.ALL,
            ruleConsumedOnly = true,
            comparedIds = emptySet(),
            totalCount = totalCount,
            allTotalCount = totalCount,
        )
    } else {
        null
    }
}

private suspend fun resolveLargeAllKindSource(
    dao: RocheDao,
    collectionId: String,
    kind: EntryKind,
    epScoreCache: EpScoreCache?,
): BandedSourceAdapter? {
    val comparedIds = loadGlobalComparedIds(dao, epScoreCache)
    val comparedJson = encodeOptionalSqlJsonArray(comparedIds.toList())
    val poolCount =
        dao.countKindEntriesByStatus(
            kind.wireValue,
            ListStatusFilter.ENGAGED.wireValue,
            comparedJson,
        )
    val allCount =
        dao.countKindEntriesByStatus(kind.wireValue, ListStatusFilter.ALL.wireValue, null)
    return if (allCount > SMALL_COLLECTION_IN_MEMORY_LIMIT) {
        DynamicKindBandedSource(
            dao = dao,
            collectionId = collectionId,
            kind = kind,
            defaultStatus = ListStatusFilter.ENGAGED,
            ruleConsumedOnly = false,
            comparedIds = comparedIds,
            totalCount = poolCount,
            allTotalCount = allCount,
        )
    } else {
        null
    }
}

private suspend fun resolveLargeManualSource(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    epScoreCache: EpScoreCache?,
): BandedSourceAdapter? {
    val hasGenerator =
        isGeneratorEligible(spec) && dao.getCollectionGenerator(spec.collectionId) != null
    val defaultStatus = defaultListStatusFilter(spec, hasGenerator)
    val comparedIds =
        if (defaultStatus == ListStatusFilter.ENGAGED) {
            loadGlobalComparedIds(dao, epScoreCache)
        } else {
            emptySet()
        }
    val comparedJson = encodeOptionalSqlJsonArray(comparedIds.toList())
    val kindCounts = loadManualKindCounts(dao, spec.collectionId, defaultStatus, comparedJson)
    val poolTotal = kindCounts.sumOf { it.second }
    val allTotal =
        if (defaultStatus == ListStatusFilter.ALL) {
            poolTotal
        } else {
            dao.countColMembersByStatus(spec.collectionId, ListStatusFilter.ALL.wireValue, null)
        }
    return if (allTotal > SMALL_COLLECTION_IN_MEMORY_LIMIT) {
        ManualCollectionBandedSource(
            dao = dao,
            spec = spec,
            defaultStatus = defaultStatus,
            comparedIds = comparedIds,
            totalCount = poolTotal,
            allTotalCount = allTotal,
            kindCounts = kindCounts,
        )
    } else {
        null
    }
}

private data class SmallStatusConfig(
    val isWantQueue: Boolean,
    val defaultStatus: ListStatusFilter,
    val effectiveStatus: ListStatusFilter,
    val includeUnengaged: Boolean,
    val poolFilterStatus: ListStatusFilter?,
    val statusNarrowsPool: Boolean,
)

private suspend fun resolveSmallStatusConfig(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    statusFilter: ListStatusFilter?,
): SmallStatusConfig {
    val isWantQueue = isWantQueueCollection(spec)
    val hasGenerator =
        !spec.isDynamic &&
            isGeneratorEligible(spec) &&
            dao.getCollectionGenerator(spec.collectionId) != null
    val defaultStatus =
        if (isWantQueue) ListStatusFilter.ALL else defaultListStatusFilter(spec, hasGenerator)
    val effectiveStatus = if (isWantQueue) ListStatusFilter.ALL else statusFilter ?: defaultStatus
    val includeUnengaged = defaultStatus == ListStatusFilter.ENGAGED && effectiveStatus.includeNew
    val poolFilterStatus =
        if (defaultStatus == ListStatusFilter.ENGAGED) {
            effectiveStatus.engagedPoolFilter()
        } else {
            effectiveStatus
        }
    return SmallStatusConfig(
        isWantQueue = isWantQueue,
        defaultStatus = defaultStatus,
        effectiveStatus = effectiveStatus,
        includeUnengaged = includeUnengaged,
        poolFilterStatus = poolFilterStatus,
        statusNarrowsPool = poolFilterStatus != defaultStatus,
    )
}

private suspend fun loadSmallCollectionPage(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    epScoreCache: EpScoreCache?,
    statusFilter: ListStatusFilter?,
    tierFilter: Char?,
    kindFilters: Set<EntryKind>,
    limit: Int,
    offset: Int,
): CatalogCollectionPageResult {
    val cfg = resolveSmallStatusConfig(dao, spec, statusFilter)
    val comparedJson =
        loadSmallComparedJson(dao, cfg.defaultStatus, cfg.effectiveStatus, epScoreCache)
    val ranked = loadSmallCollectionRanked(dao, spec, epScoreCache)
    val poolEntries =
        if (cfg.isWantQueue) ranked.sortedWith(WANT_ADDED_AT_DESC_COMPARATOR) else ranked
    val needsUnengagedRows = cfg.includeUnengaged && tierFilter == null
    val unengagedAll =
        if (needsUnengagedRows) loadSmallUnengagedEntries(dao, spec, comparedJson) else emptyList()
    val unengagedCount =
        when {
            needsUnengagedRows -> unengagedAll.size
            cfg.defaultStatus == ListStatusFilter.ENGAGED ->
                countSmallUnengagedEntries(dao, spec, comparedJson)
            else -> 0
        }
    val statusMatchedPool = filterSmallPoolByStatus(dao, poolEntries, cfg, comparedJson)
    val filteredPool = applySmallTierAndKindFilters(statusMatchedPool, cfg, tierFilter, kindFilters)
    val combined =
        appendUnengagedSmallRows(filteredPool, unengagedAll, needsUnengagedRows, kindFilters)
    val displayKinds =
        computeSmallDisplayKindCounts(statusMatchedPool, unengagedAll, needsUnengagedRows)
    val page =
        if (offset >= combined.size) {
            emptyList()
        } else {
            combined.subList(offset, offset + minOf(limit, combined.size - offset))
        }
    return CatalogCollectionPageResult(
        collectionId = spec.collectionId,
        entries = page,
        totalCount = poolEntries.size,
        allTotalCount = poolEntries.size + unengagedCount,
        filteredTotalCount = combined.size,
        statusFilter = cfg.effectiveStatus,
        defaultStatusFilter = cfg.defaultStatus,
        tierCounts = computeRankedTierCounts(statusMatchedPool),
        kindCounts = displayKinds,
        hasMore = offset + page.size < combined.size,
    )
}

private suspend fun loadSmallComparedJson(
    dao: RocheDao,
    defaultStatus: ListStatusFilter,
    effectiveStatus: ListStatusFilter,
    epScoreCache: EpScoreCache?,
): String? {
    val needsCompared =
        defaultStatus == ListStatusFilter.ENGAGED ||
            effectiveStatus == ListStatusFilter.ENGAGED ||
            effectiveStatus.includeNew
    if (!needsCompared) return null
    return encodeOptionalSqlJsonArray(loadGlobalComparedIds(dao, epScoreCache).toList())
}

private suspend fun filterSmallPoolByStatus(
    dao: RocheDao,
    poolEntries: List<RankedCatalogEntry>,
    cfg: SmallStatusConfig,
    comparedJson: String?,
): List<RankedCatalogEntry> {
    val poolStatus = cfg.poolFilterStatus ?: return emptyList()
    if (!cfg.statusNarrowsPool) return poolEntries
    val allowed =
        filterEntryIdsByStatusChunked(
            dao = dao,
            ids = poolEntries.map { it.entry.id },
            status = poolStatus,
            comparedJson = comparedJson,
        )
    return poolEntries.filter { it.entry.id in allowed }
}

private fun applySmallTierAndKindFilters(
    statusMatched: List<RankedCatalogEntry>,
    cfg: SmallStatusConfig,
    tierFilter: Char?,
    kindFilters: Set<EntryKind>,
): List<RankedCatalogEntry> {
    val isFiltered = tierFilter != null || kindFilters.isNotEmpty() || cfg.statusNarrowsPool
    if (!isFiltered) return statusMatched
    val matched = statusMatched.filter { item ->
        (tierFilter == null || item.tier == tierFilter) &&
            (kindFilters.isEmpty() || item.entry.kind in kindFilters)
    }
    return if (cfg.isWantQueue) {
        matched
    } else {
        matched.mapIndexed { idx, item -> item.copy(rank = idx + 1) }
    }
}

private fun computeSmallDisplayKindCounts(
    statusMatched: List<RankedCatalogEntry>,
    unengagedAll: List<CatalogEntryItem>,
    includeUnengaged: Boolean,
): List<Pair<EntryKind, Int>> {
    if (!includeUnengaged || unengagedAll.isEmpty()) return computeRankedKindCounts(statusMatched)
    val counts = HashMap<EntryKind, Int>()
    for (item in statusMatched) {
        counts[item.entry.kind] = (counts[item.entry.kind] ?: 0) + 1
    }
    for (entry in unengagedAll) {
        counts[entry.kind] = (counts[entry.kind] ?: 0) + 1
    }
    return counts.entries
        .sortedWith(
            compareByDescending<Map.Entry<EntryKind, Int>> { it.value }.thenBy { it.key.wireValue }
        )
        .map { it.key to it.value }
}

private fun appendUnengagedSmallRows(
    filteredPool: List<RankedCatalogEntry>,
    unengagedAllEntries: List<CatalogEntryItem>,
    includeUnengaged: Boolean,
    kindFilters: Set<EntryKind>,
): List<RankedCatalogEntry> {
    if (!includeUnengaged) return filteredPool
    val matchingUnengaged = unengagedAllEntries.filter {
        kindFilters.isEmpty() || it.kind in kindFilters
    }
    val baseRank = filteredPool.size
    return filteredPool +
        matchingUnengaged.mapIndexed { idx, entry ->
            RankedCatalogEntry(
                entry = entry,
                rank = baseRank + idx + 1,
                mean = 0.0,
                variance = 1.0,
                scoreOutOfTen = 5.0,
                tier = null,
                isUnranked = true,
            )
        }
}

private suspend fun countSmallUnengagedEntries(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    comparedJson: String?,
): Int =
    if (!spec.isDynamic) {
        dao.countUnengagedCol(spec.collectionId, comparedJson, kindsJson = null)
    } else {
        val simpleAllKind = parseSimpleAllKindRule(spec.ruleJson)
        if (simpleAllKind != null) {
            dao.countUnengagedKindEntries(simpleAllKind.wireValue, comparedJson)
        } else {
            0
        }
    }

private suspend fun loadSmallUnengagedEntries(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    comparedJson: String?,
): List<CatalogEntryItem> {
    val raw =
        if (!spec.isDynamic) {
            dao.getUnengagedColPage(
                collectionId = spec.collectionId,
                comparedJson = comparedJson,
                kindsJson = null,
                limit = SMALL_COLLECTION_IN_MEMORY_LIMIT + 1,
                offset = 0,
            )
        } else {
            val simpleAllKind = parseSimpleAllKindRule(spec.ruleJson) ?: return emptyList()
            dao.getUnengagedKindEntriesPage(
                kind = simpleAllKind.wireValue,
                comparedJson = comparedJson,
                limit = SMALL_COLLECTION_IN_MEMORY_LIMIT + 1,
                offset = 0,
            )
        }
    return hydrateDomainEntriesFromDao(dao, raw)
}

private data class SmallCollectionEpData(
    val memberEntries: List<CatalogEntryItem>,
    val addedAtByEntryId: Map<String, String>,
    val isPriorityScoped: Boolean,
    val orderings: List<List<List<String>>>,
    val scores: Map<String, EpRankingEngine.Score>,
    val comparedIdSet: Set<String>,
)

internal suspend fun loadSmallCollectionRanked(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    epScoreCache: EpScoreCache?,
): List<RankedCatalogEntry> {
    val data = loadSmallCollectionEpData(dao, spec, epScoreCache)
    if (data.memberEntries.isEmpty()) return emptyList()
    return rankEntriesByOrderings(
        entries = data.memberEntries,
        isPriorityScoped = data.isPriorityScoped,
        orderings = data.orderings,
        precomputedScores = data.scores,
        addedAtByEntryId = data.addedAtByEntryId,
    )
}

private suspend fun loadSmallCollectionEpData(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    epScoreCache: EpScoreCache?,
): SmallCollectionEpData {
    val isPriorityScoped = isPriorityScopedCollection(spec)
    val hasGenerator =
        isGeneratorEligible(spec) && dao.getCollectionGenerator(spec.collectionId) != null
    val (memberEntries, addedAtByEntryId) =
        loadMembersWithAddedAt(dao, spec, hasGenerator, epScoreCache)
    if (memberEntries.isEmpty()) {
        return SmallCollectionEpData(
            memberEntries = emptyList(),
            addedAtByEntryId = emptyMap(),
            isPriorityScoped = isPriorityScoped,
            orderings = emptyList(),
            scores = emptyMap(),
            comparedIdSet = emptySet(),
        )
    }
    val memberIds = memberEntries.map { it.id }
    val ep = loadScopeEpForMembers(dao, spec, memberIds, isPriorityScoped, epScoreCache)
    val comparedIdSet = collectOrderingIds(ep.orderings)
    return SmallCollectionEpData(
        memberEntries = memberEntries,
        addedAtByEntryId = addedAtByEntryId,
        isPriorityScoped = isPriorityScoped,
        orderings = ep.orderings,
        scores = ep.scores,
        comparedIdSet = comparedIdSet,
    )
}

private suspend fun loadScopeEpForMembers(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    memberIds: List<String>,
    isPriorityScoped: Boolean,
    epScoreCache: EpScoreCache?,
): CachedEpScores =
    if (isPriorityScoped) {
        epScoreCache?.resolveLocalFromDao(dao, spec.collectionId, persistToSqlite = true)
            ?: run {
                val redirects = MergeRedirectIndex.load(dao)
                computeEpScoresCold(
                    loadScopedComparisons(dao, spec.collectionId, redirects),
                    redirects,
                )
            }
    } else if (epScoreCache != null) {
        val scope = epScoreCache.loadGlobalScopeSnapshot(dao)
        val scores =
            epScoreCache.resolveScoresForTargets(
                snapshot = scope,
                targetIds = memberIds,
                dao = dao,
                persistToSqlite = true,
            )
        CachedEpScores(orderings = scope.orderings, scores = scores)
    } else {
        computeEpScoresCold(dao.getGlobalComparisons(), MergeRedirectIndex.load(dao))
    }

private fun collectOrderingIds(orderings: List<List<List<String>>>): Set<String> {
    if (orderings.isEmpty()) return emptySet()
    val ids = HashSet<String>()
    for (ordering in orderings) {
        for (group in ordering) {
            ids.addAll(group)
        }
    }
    return ids
}

private suspend fun loadMembersWithAddedAt(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    hasGenerator: Boolean,
    epScoreCache: EpScoreCache?,
): Pair<List<CatalogEntryItem>, Map<String, String>> {
    val defaultStatus = defaultListStatusFilter(spec, hasGenerator)
    val comparedJson =
        if (defaultStatus == ListStatusFilter.ENGAGED) {
            encodeOptionalSqlJsonArray(loadGlobalComparedIds(dao, epScoreCache).toList())
        } else {
            null
        }
    if (!spec.isDynamic) {
        val raw =
            dao.getColEntriesWithAdded(
                collectionId = spec.collectionId,
                statusMode = defaultStatus.wireValue,
                comparedJson = comparedJson,
            )
        val addedAtByEntryId = raw.associate { it.entry.id to it.addedAt }
        return hydrateDomainEntriesFromDao(dao, raw.map { it.entry }) to addedAtByEntryId
    }
    val simpleAllKind = parseSimpleAllKindRule(spec.ruleJson)
    if (simpleAllKind != null) {
        val raw =
            dao.getKindEntriesByStatus(
                kind = simpleAllKind.wireValue,
                statusMode = ListStatusFilter.ENGAGED.wireValue,
                comparedJson = comparedJson,
            )
        return hydrateDomainEntriesFromDao(dao, raw) to emptyMap()
    }
    val simpleConsumedKind = parseSimpleConsumedKindRule(spec.ruleJson)
    val entries =
        if (simpleConsumedKind != null) {
            hydrateDomainEntriesFromDao(
                dao,
                dao.getActiveConsumedEntriesByKind(simpleConsumedKind.wireValue),
            )
        } else {
            loadCustomDynamicEntries(dao, spec)
        }
    return entries to emptyMap()
}

private fun isPriorityScopedCollection(spec: CollectionSpecEntity): Boolean =
    CollectionRole.fromWireValue(spec.role) == CollectionRole.WANT ||
        spec.collectionId == UP_NEXT_COLLECTION_ID

private fun isWantQueueCollection(spec: CollectionSpecEntity): Boolean =
    CollectionRole.fromWireValue(spec.role) == CollectionRole.WANT ||
        spec.collectionId == WANT_TO_READ_COLLECTION_ID

internal val WANT_ADDED_AT_DESC_COMPARATOR: Comparator<RankedCatalogEntry> =
    compareByDescending<RankedCatalogEntry> { it.addedAt.orEmpty() }
        .thenByDescending { it.entry.id }

internal suspend fun loadRankCandidatePoolSnapshot(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    epScoreCache: EpScoreCache?,
    focusEntryId: String?,
    excludedSamplePadding: Int = 0,
    kindFilter: EntryKind? = null,
): RankCandidatePoolSnapshot {
    val resolvedFocus = focusEntryId?.let { followMergedIdInDao(dao, it) ?: it }
    val isPriorityScope = isPriorityScopedCollection(spec)
    if (spec.collectionId == STARRED_COLLECTION_ID) {
        return emptyRankCandidatePoolSnapshot(isPriorityScope, resolvedFocus)
    }
    val resolvedKindFilter =
        resolveEffectiveManualKindFilter(
            dao = dao,
            spec = spec,
            epScoreCache = epScoreCache,
            isPriorityScope = isPriorityScope,
            resolvedFocusId = resolvedFocus,
            requestedKindFilter = kindFilter,
        )
    if (resolvedKindFilter.blockedMixedKind) {
        return emptyRankCandidatePoolSnapshot(isPriorityScope, resolvedFocus)
    }
    val effectiveKindFilter = resolvedKindFilter.kindFilter
    val recentConsumedIds =
        if (resolvedFocus == null && !isPriorityScope) {
            loadScopedRecentConsumedIds(dao, spec)
        } else {
            emptyList()
        }
    val largeSource =
        if (isWantQueueCollection(spec) || effectiveKindFilter != null) {
            null
        } else {
            resolveLargeBandedSource(dao, spec, epScoreCache)
        }
    return largeSource?.let { source ->
        BandedRankingEngine(dao, source, epScoreCache)
            .loadRankPoolSnapshot(
                resolvedFocusId = resolvedFocus,
                excludedSamplePadding = excludedSamplePadding,
                recentConsumedIds = recentConsumedIds,
            )
    }
        ?: loadSmallRankPoolSnapshot(
            dao = dao,
            spec = spec,
            epScoreCache = epScoreCache,
            resolvedFocusId = resolvedFocus,
            isPriorityScope = isPriorityScope,
            recentConsumedIds = recentConsumedIds,
            kindFilter = effectiveKindFilter,
        )
}

private data class ResolvedManualKindFilter(
    val kindFilter: EntryKind?,
    val blockedMixedKind: Boolean = false,
)

private fun emptyRankCandidatePoolSnapshot(
    isPriorityScope: Boolean,
    resolvedFocusId: String?,
): RankCandidatePoolSnapshot =
    RankCandidatePoolSnapshot(
        memberIds = emptyList(),
        scores = emptyMap(),
        orderings = emptyList(),
        isPriorityScope = isPriorityScope,
        recentUncomparedIds = emptyList(),
        resolvedFocusId = resolvedFocusId,
    )

private suspend fun resolveEffectiveManualKindFilter(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    epScoreCache: EpScoreCache?,
    isPriorityScope: Boolean,
    resolvedFocusId: String?,
    requestedKindFilter: EntryKind?,
): ResolvedManualKindFilter {
    val needsMixedGuard =
        requestedKindFilter == null &&
            !spec.isDynamic &&
            !isPriorityScope &&
            isMixedKindManualCollection(dao, spec, epScoreCache)
    if (!needsMixedGuard) {
        return ResolvedManualKindFilter(requestedKindFilter)
    }
    val focusKind = resolvedFocusId?.let { id ->
        dao.getEntryById(id)?.let { EntryKind.fromWireValue(it.kind) }
    }
    return if (focusKind != null) {
        ResolvedManualKindFilter(focusKind)
    } else {
        ResolvedManualKindFilter(null, blockedMixedKind = true)
    }
}

private suspend fun loadScopedRecentConsumedIds(
    dao: RocheDao,
    spec: CollectionSpecEntity,
): List<String> {
    if (!spec.isDynamic) {
        return dao.getRecentConsumedEntryIdsInCollection(
            collectionId = spec.collectionId,
            limit = RECENT_UNCOMPARED_LIMIT,
        )
    }
    val ruleKinds = parseDynamicCollectionRule(spec.ruleJson)?.let(::extractRuleTargetKinds)
    return when {
        ruleKinds != null && ruleKinds.size == 1 && ruleKinds.single() == EntryKind.SONG ->
            dao.getRecentConsumedEntryIdsBoundedByKind(
                    kind = EntryKind.SONG.wireValue,
                    scanWindow = RECENT_UNCOMPARED_SCAN_WINDOW,
                )
                .distinct()
                .take(RECENT_UNCOMPARED_LIMIT)
        ruleKinds != null && ruleKinds.size == 1 ->
            dao.getRecentConsumedEntryIdsByKind(
                kind = ruleKinds.single().wireValue,
                limit = RECENT_UNCOMPARED_LIMIT,
            )
        ruleKinds != null && ruleKinds.isNotEmpty() && EntryKind.SONG !in ruleKinds ->
            dao.getRecentConsumedEntryIdsByKinds(
                kinds = ruleKinds.map { it.wireValue },
                limit = RECENT_UNCOMPARED_LIMIT,
            )
        else ->
            dao.getRecentConsumedEntryIdsBounded(RECENT_UNCOMPARED_SCAN_WINDOW)
                .distinct()
                .take(RECENT_UNCOMPARED_LIMIT)
    }
}

private suspend fun loadSmallRankPoolSnapshot(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    epScoreCache: EpScoreCache?,
    resolvedFocusId: String?,
    isPriorityScope: Boolean,
    recentConsumedIds: List<String>,
    kindFilter: EntryKind? = null,
): RankCandidatePoolSnapshot {
    val hasGenerator =
        isGeneratorEligible(spec) && dao.getCollectionGenerator(spec.collectionId) != null
    val baseIds = loadSmallMemberIds(dao, spec, hasGenerator, epScoreCache, kindFilter)
    val memberIds = appendMissingFocusId(dao, spec, baseIds, resolvedFocusId, kindFilter)
    if (memberIds.isEmpty()) {
        return RankCandidatePoolSnapshot(
            memberIds = emptyList(),
            scores = emptyMap(),
            orderings = emptyList(),
            isPriorityScope = isPriorityScope,
            recentUncomparedIds = emptyList(),
            resolvedFocusId = resolvedFocusId,
        )
    }
    val memberIdSet = memberIds.toHashSet()
    val ep = loadScopeEpForMembers(dao, spec, memberIds, isPriorityScope, epScoreCache)
    val comparedIdSet = collectOrderingIds(ep.orderings)
    val memberScores = ep.scores.filterKeys { it in memberIdSet }
    val recentUncomparedIds =
        recentConsumedIds
            .filter { it in memberIdSet && it !in comparedIdSet }
            .take(RECENT_UNCOMPARED_LIMIT)
    val familiaritySignals =
        if (!isPriorityScope) {
            val knownKinds = inferKnownCollectionKindsForFamiliarity(spec, kindFilter)
            loadFamiliaritySignalsForCollection(
                dao = dao,
                memberIds = memberIds,
                knownKinds = knownKinds,
                writeLock = epScoreCache?.writeLock,
            )
        } else {
            emptyMap()
        }
    return RankCandidatePoolSnapshot(
        memberIds = memberIds,
        scores = memberScores,
        orderings = ep.orderings,
        isPriorityScope = isPriorityScope,
        recentUncomparedIds = recentUncomparedIds,
        resolvedFocusId = resolvedFocusId,
        familiaritySignals = familiaritySignals,
    )
}

private fun inferKnownCollectionKindsForFamiliarity(
    spec: CollectionSpecEntity,
    kindFilter: EntryKind?,
): List<EntryKind> {
    if (kindFilter != null) return listOf(kindFilter)
    if (!spec.isDynamic) return emptyList()
    return parseDynamicCollectionRule(spec.ruleJson)?.let(::extractRuleTargetKinds)?.toList()
        ?: emptyList()
}

private suspend fun loadSmallMemberIds(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    hasGenerator: Boolean,
    epScoreCache: EpScoreCache?,
    kindFilter: EntryKind? = null,
): List<String> {
    val defaultStatus = defaultListStatusFilter(spec, hasGenerator)
    val comparedJson =
        if (defaultStatus == ListStatusFilter.ENGAGED) {
            encodeOptionalSqlJsonArray(loadGlobalComparedIds(dao, epScoreCache).toList())
        } else {
            null
        }
    val simpleAllKind = if (spec.isDynamic) parseSimpleAllKindRule(spec.ruleJson) else null
    val simpleConsumedKind =
        if (spec.isDynamic && simpleAllKind == null) {
            parseSimpleConsumedKindRule(spec.ruleJson)
        } else {
            null
        }
    val baseIds =
        when {
            !spec.isDynamic ->
                dao.getColMemberIdsByStatus(
                    spec.collectionId,
                    defaultStatus.wireValue,
                    comparedJson,
                )
            simpleAllKind != null ->
                dao.getKindEntryIdsByStatus(
                    kind = simpleAllKind.wireValue,
                    statusMode = ListStatusFilter.ENGAGED.wireValue,
                    comparedJson = comparedJson,
                )
            simpleConsumedKind != null ->
                dao.getKindEntryIdsByStatus(
                    kind = simpleConsumedKind.wireValue,
                    statusMode = ListStatusFilter.CONSUMED.wireValue,
                    comparedJson = null,
                )
            else -> loadCustomDynamicEntries(dao, spec).map { it.id }
        }
    if (kindFilter == null || baseIds.isEmpty()) return baseIds
    return filterEntryIdsByKindChunked(dao, baseIds, kindFilter)
}

private suspend fun filterEntryIdsByKindChunked(
    dao: RocheDao,
    ids: List<String>,
    kindFilter: EntryKind,
): List<String> {
    val matching = HashSet<String>(ids.size)
    for (chunk in ids.chunked(CATALOG_SQL_BIND_CHUNK_SIZE)) {
        for (row in dao.getActiveEntryKindsByIds(chunk)) {
            if (EntryKind.fromWireValue(row.kind) == kindFilter) {
                matching.add(row.id)
            }
        }
    }
    return ids.filter { it in matching }
}

private suspend fun appendMissingFocusId(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    memberIds: List<String>,
    resolvedFocusId: String?,
    kindFilter: EntryKind? = null,
): List<String> {
    if (resolvedFocusId == null || resolvedFocusId in memberIds) {
        return memberIds
    }
    val focusRaw =
        dao.getEntryById(resolvedFocusId)?.takeIf { it.mergedIntoId.isNullOrBlank() }
            ?: return memberIds
    if (kindFilter != null && EntryKind.fromWireValue(focusRaw.kind) != kindFilter) {
        return memberIds
    }
    return if (entryMatchesFullCollection(dao, spec, focusRaw)) {
        memberIds + resolvedFocusId
    } else {
        memberIds
    }
}

internal fun selectClusterIdsFromSnapshot(
    snapshot: RankCandidatePoolSnapshot,
    query: RankClusterQuery,
    random: Random,
): EpRankingEngine.SelectedCluster {
    if (snapshot.memberIds.size < EpRankingEngine.MIN_K) {
        val reason =
            snapshot.resolvedFocusId?.let {
                EpRankingEngine.FocusedSettlementReason.INSUFFICIENT_ITEMS
            }
        return EpRankingEngine.SelectedCluster(emptyList(), emptyList(), reason)
    }
    val focusedContext =
        snapshot.resolvedFocusId
            ?.takeIf { it in snapshot.memberIdSet }
            ?.let { focusId ->
                EpRankingEngine.FocusedSessionContext(
                    focusId = focusId,
                    sessionRound = query.roundIndex,
                    roundCap = query.focused.roundCap,
                    minRoundsBeforeSettle = query.focused.minRoundsBeforeSettle,
                    bypassSettlement = query.focused.bypassSettlement,
                    sessionFacedIds = query.focused.sessionFacedIds,
                )
            }
    if (snapshot.resolvedFocusId != null && focusedContext == null) {
        return EpRankingEngine.SelectedCluster(
            orderedIds = emptyList(),
            priorityIds = emptyList(),
            settlementReason = EpRankingEngine.FocusedSettlementReason.INSUFFICIENT_ITEMS,
        )
    }
    return EpRankingEngine.selectRankCluster(
        request =
            EpRankingEngine.RankClusterRequest(
                itemIds = snapshot.memberIds,
                scores = snapshot.scores,
                orderings = snapshot.orderings,
                maxK = query.maxK,
                roundIndex = query.roundIndex,
                isPriorityScope = snapshot.isPriorityScope,
                forceRandomSeed = query.forceRandomNext,
                unrestrictedRandomSeed = query.unrestrictedRandomSeed,
                minConfusability = query.minConfusability,
                excludedIds = query.excludedOpponentIds.toList(),
                recentUncomparedIds = snapshot.recentUncomparedIds,
                familiaritySignals = snapshot.familiaritySignals,
                nowMs = System.currentTimeMillis(),
                focused = focusedContext,
            ),
        random = random,
    )
}

internal suspend fun hydrateRankCandidates(
    dao: RocheDao,
    winningIds: List<String>,
    priorityIds: List<String>,
    scores: Map<String, EpRankingEngine.Score>,
): List<RankClusterCandidate> {
    if (winningIds.isEmpty()) return emptyList()
    val raw = dao.getEntriesByIds(winningIds.distinct()).filter { it.mergedIntoId.isNullOrBlank() }
    val domainEntries = hydrateDomainEntriesFromDao(dao, raw)
    val parentArtworkByChildId = resolveParentArtworkForChildEntries(dao, domainEntries)
    val domainById = domainEntries.associateBy { it.id }
    val priorityById = priorityIds.withIndex().associate { (idx, id) -> id to idx }
    return winningIds.mapIndexedNotNull { idx, id ->
        domainById[id]?.let { entry ->
            val effectiveEntry =
                parentArtworkByChildId[id]?.let { fallbackThumb ->
                    entry.copy(thumbnailUrl = fallbackThumb)
                } ?: entry
            val score = scores[id] ?: EpRankingEngine.Score()
            effectiveEntry.toRankCandidate(
                score = score,
                selectionPriority = priorityById[id] ?: idx,
            )
        }
    }
}

private suspend fun resolveParentArtworkForChildEntries(
    dao: RocheDao,
    entries: List<CatalogEntryItem>,
): Map<String, String> {
    val needyChildIds =
        entries
            .filter { entry ->
                (entry.kind == EntryKind.SONG || entry.kind == EntryKind.PODCAST_EPISODE) &&
                    !hasValidArtworkUrl(entry.thumbnailUrl)
            }
            .map { it.id }
    if (needyChildIds.isEmpty()) return emptyMap()
    val memberships = dao.getMembershipsByEntryIds(needyChildIds)
    val parentIds = memberships.map { it.collectionId }.distinct()
    if (parentIds.isEmpty()) return emptyMap()
    val parentsById =
        dao.getEntriesByIds(parentIds)
            .filter { parent ->
                parent.mergedIntoId.isNullOrBlank() &&
                    (parent.kind == EntryKind.ALBUM.wireValue ||
                        parent.kind == EntryKind.PODCAST.wireValue) &&
                    hasValidArtworkUrl(parent.thumbnailUrl)
            }
            .associateBy { it.id }
    if (parentsById.isEmpty()) return emptyMap()
    val resolved = HashMap<String, String>(needyChildIds.size)
    for (membership in memberships) {
        if (membership.entryId in resolved) continue
        val parentThumb = parentsById[membership.collectionId]?.thumbnailUrl?.trim()
        if (!parentThumb.isNullOrEmpty()) {
            resolved[membership.entryId] = parentThumb
        }
    }
    return resolved
}

internal suspend fun selectNextRankClusterFromDao(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    epScoreCache: EpScoreCache?,
    query: RankClusterQuery,
    random: Random,
): RankClusterSelection {
    val snapshot =
        loadRankCandidatePoolSnapshot(
            dao = dao,
            spec = spec,
            epScoreCache = epScoreCache,
            focusEntryId = query.focusEntryId,
            excludedSamplePadding = query.excludedOpponentIds.size,
            kindFilter = query.kindFilter,
        )
    val selected = selectClusterIdsFromSnapshot(snapshot, query, random)
    if (selected.orderedIds.size < EpRankingEngine.MIN_K) {
        return RankClusterSelection(emptyList(), selected.settlementReason)
    }
    val hydrated =
        hydrateRankCandidates(
            dao = dao,
            winningIds = selected.orderedIds,
            priorityIds = selected.priorityIds,
            scores = snapshot.scores,
        )
    return if (hydrated.size < EpRankingEngine.MIN_K) {
        RankClusterSelection(emptyList(), selected.settlementReason)
    } else {
        RankClusterSelection(hydrated, selected.settlementReason)
    }
}

private suspend fun entryMatchesFullCollection(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    raw: EntryEntity,
): Boolean {
    if (!spec.isDynamic) {
        return dao.hasCollectionMembership(spec.collectionId, raw.id) > 0
    }
    val rule = parseDynamicCollectionRule(spec.ruleJson) ?: return false
    val statuses =
        dao.getStatusesForEntry(raw.id).mapNotNull(ConsumptionStatus::fromWireValueOrNull).toSet()
    return matchesDynamicCollectionRule(
        rule = rule,
        kind = EntryKind.fromWireValue(raw.kind),
        creators = com.grayvines.roche.core.decodeCreatorsJson(raw.creatorsJson),
        releaseYear = raw.releaseYear,
        statuses = statuses,
    )
}

internal suspend fun resolveCollectionMemberCount(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    epScoreCache: EpScoreCache? = null,
    kindFilter: EntryKind? = null,
): Int =
    if (!spec.isDynamic) {
        countManualCollectionMembers(dao, spec, epScoreCache, kindFilter)
    } else {
        countDynamicCollectionMembers(dao, spec, epScoreCache, kindFilter)
    }

internal suspend fun isMixedKindManualCollection(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    epScoreCache: EpScoreCache? = null,
): Boolean {
    if (spec.isDynamic || isPriorityScopedCollection(spec)) return false
    val (defaultStatus, comparedJson) = resolveManualStatusQueryArgs(dao, spec, epScoreCache)
    val kindCounts =
        dao.getColKindCountsByStatus(spec.collectionId, defaultStatus.wireValue, comparedJson)
    return kindCounts.count { it.count > 0 } > 1
}

private suspend fun resolveManualStatusQueryArgs(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    epScoreCache: EpScoreCache?,
): Pair<ListStatusFilter, String?> {
    val hasGen = isGeneratorEligible(spec) && dao.getCollectionGenerator(spec.collectionId) != null
    val defaultStatus = defaultListStatusFilter(spec, hasGen)
    val comparedJson =
        if (defaultStatus == ListStatusFilter.ENGAGED) {
            encodeOptionalSqlJsonArray(loadGlobalComparedIds(dao, epScoreCache).toList())
        } else {
            null
        }
    return defaultStatus to comparedJson
}

private suspend fun countManualCollectionMembers(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    epScoreCache: EpScoreCache?,
    kindFilter: EntryKind?,
): Int {
    val (defaultStatus, comparedJson) = resolveManualStatusQueryArgs(dao, spec, epScoreCache)
    return if (kindFilter != null) {
        val kindRow =
            dao.getColKindCountsByStatus(spec.collectionId, defaultStatus.wireValue, comparedJson)
                .firstOrNull { EntryKind.fromWireValue(it.kind) == kindFilter }
        kindRow?.count ?: 0
    } else {
        dao.countColMembersByStatus(
            spec.collectionId,
            defaultStatus.wireValue,
            comparedJson,
        )
    }
}

private suspend fun countDynamicCollectionMembers(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    epScoreCache: EpScoreCache?,
    kindFilter: EntryKind?,
): Int {
    val simpleAllKind = parseSimpleAllKindRule(spec.ruleJson)
    val simpleKind = parseSimpleConsumedKindRule(spec.ruleJson)
    return when {
        simpleAllKind != null ->
            countSimpleAllKindMembers(dao, simpleAllKind, epScoreCache, kindFilter)
        simpleKind != null -> countSimpleConsumedKindMembers(dao, simpleKind, kindFilter)
        else -> countCustomDynamicMembers(dao, spec, kindFilter)
    }
}

private suspend fun countSimpleConsumedKindMembers(
    dao: RocheDao,
    simpleKind: EntryKind,
    kindFilter: EntryKind?,
): Int =
    if (kindFilter != null && simpleKind != kindFilter) {
        0
    } else {
        dao.countConsumedEntriesForKind(simpleKind.wireValue)
    }

private suspend fun countCustomDynamicMembers(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    kindFilter: EntryKind?,
): Int {
    val dynamicEntries = loadCustomDynamicEntries(dao, spec)
    return if (kindFilter != null) {
        dynamicEntries.count { it.kind == kindFilter }
    } else {
        dynamicEntries.size
    }
}

private suspend fun countSimpleAllKindMembers(
    dao: RocheDao,
    simpleAllKind: EntryKind,
    epScoreCache: EpScoreCache?,
    kindFilter: EntryKind?,
): Int {
    if (kindFilter != null && simpleAllKind != kindFilter) {
        return 0
    }
    val comparedJson = encodeOptionalSqlJsonArray(loadGlobalComparedIds(dao, epScoreCache).toList())
    return dao.countKindEntriesByStatus(
        simpleAllKind.wireValue,
        ListStatusFilter.ENGAGED.wireValue,
        comparedJson,
    )
}

internal suspend fun resolveEntrySettlementFromDao(
    dao: RocheDao,
    entryId: String,
    targetSpec: CollectionSpecEntity,
    specTitle: String,
    epScoreCache: EpScoreCache?,
    includeNeighbors: Boolean = true,
    preferComparedPool: Boolean = true,
    kindFilter: EntryKind? = null,
): RankSettlementSummary? {
    val largeSource =
        if (kindFilter != null) null else resolveLargeBandedSource(dao, targetSpec, epScoreCache)
    if (largeSource != null) {
        return BandedRankingEngine(dao, largeSource, epScoreCache)
            .resolveSettlement(
                entryId = entryId,
                specTitle = specTitle,
                includeNeighbors = includeNeighbors,
                preferComparedPool = preferComparedPool,
            )
    }
    return resolveSmallListSettlement(
        dao = dao,
        entryId = entryId,
        targetSpec = targetSpec,
        specTitle = specTitle,
        epScoreCache = epScoreCache,
        includeNeighbors = includeNeighbors,
        preferComparedPool = preferComparedPool,
        kindFilter = kindFilter,
    )
}

private suspend fun resolveSmallListSettlement(
    dao: RocheDao,
    entryId: String,
    targetSpec: CollectionSpecEntity,
    specTitle: String,
    epScoreCache: EpScoreCache?,
    includeNeighbors: Boolean,
    preferComparedPool: Boolean = true,
    kindFilter: EntryKind? = null,
): RankSettlementSummary? {
    val data = loadSmallCollectionEpData(dao, targetSpec, epScoreCache)
    val scopedMembers =
        if (kindFilter != null) {
            data.memberEntries.filter { it.kind == kindFilter }
        } else {
            data.memberEntries
        }
    if (scopedMembers.none { it.id == entryId }) return null
    val totalCount = scopedMembers.size
    val comparedEntries = scopedMembers.filter { it.id in data.comparedIdSet }
    val comparedCount = comparedEntries.size
    val isCompared = entryId in data.comparedIdSet
    val useComparedPool = preferComparedPool && isCompared && comparedCount < totalCount
    val rankingEntries = if (useComparedPool) comparedEntries else scopedMembers
    val precomputedScores =
        if (useComparedPool) {
            comparedEntries.associate { it.id to (data.scores[it.id] ?: EpRankingEngine.Score()) }
        } else {
            data.scores
        }
    val rankedList =
        rankEntriesByOrderings(
            entries = rankingEntries,
            isPriorityScoped = data.isPriorityScoped,
            orderings = data.orderings,
            precomputedScores = precomputedScores,
            addedAtByEntryId = data.addedAtByEntryId,
        )
    val idx = rankedList.indexOfFirst { it.entry.id == entryId }
    if (idx < 0) return null
    val match = rankedList[idx]
    val neighbors =
        if (!includeNeighbors || rankedList.size < 2) {
            emptyList()
        } else {
            val start = (idx - 1).coerceAtLeast(0)
            val end = (idx + 1).coerceAtMost(rankedList.lastIndex)
            rankedList.subList(start, end + 1)
        }
    return RankSettlementSummary(
        entryId = entryId,
        title = match.entry.title,
        collectionTitle = specTitle,
        rank = match.rank,
        totalCount = totalCount,
        tier = match.tier,
        scoreOutOfTen = match.scoreOutOfTen,
        subtitle = match.entry.subtitleLine,
        thumbnailUrl = match.entry.thumbnailUrl,
        neighbors = neighbors,
        url = match.entry.url,
        comparedCount = comparedCount,
        isCompared = isCompared,
        kind = match.entry.kind,
    )
}

/** Matches SQLite's built-in ASCII-only `LOWER()` semantics for exact cursor parity. */
private fun asciiLowercase(value: String): String {
    var hasUpper = false
    for (ch in value) {
        if (ch in 'A'..'Z') {
            hasUpper = true
            break
        }
    }
    if (!hasUpper) return value
    return buildString(value.length) {
        for (ch in value) {
            append(if (ch in 'A'..'Z') (ch.code + ASCII_CASE_DELTA).toChar() else ch)
        }
    }
}

internal suspend fun loadCatalogEntryFromDao(
    dao: RocheDao,
    entryId: String,
): CatalogEntryItem? {
    val resolvedId = followMergedIdInDao(dao, entryId) ?: entryId.trim()
    if (resolvedId.isEmpty()) return null
    val raw =
        dao.getEntryById(resolvedId)?.takeIf { it.mergedIntoId.isNullOrBlank() } ?: return null
    val idents = dao.getIdentifiersForEntry(raw.id).map { EntryIdentifierDto(it.scheme, it.value) }
    return raw.toCatalogEntryItem(idents)
}

internal suspend fun loadEntryDetailFromDao(
    dao: RocheDao,
    entryId: String,
    previousEntryId: String?,
    globalTiers: GlobalTierIndex,
    epScoreCache: EpScoreCache?,
): CatalogEntryDetailResult? {
    val entry = loadCatalogEntryFromDao(dao, entryId) ?: return null
    val statuses =
        dao.getStatusesForEntry(entry.id).mapTo(HashSet()) { ConsumptionStatus.fromWireValue(it) }
    val memberships = dao.getCollectionEntriesForEntry(entry.id)
    val memberColIds = memberships.mapTo(HashSet()) { it.collectionId }
    val allSpecs = dao.getAllCollectionSpecs()
    val specsById = allSpecs.associateBy { it.collectionId }
    val titlesById = loadEntryTitlesChunked(dao, allSpecs.map { it.collectionId })
    val isStarred = STARRED_COLLECTION_ID in memberColIds
    val isInWantQueue = memberColIds.any { colId ->
        colId == WANT_TO_READ_COLLECTION_ID ||
            CollectionRole.fromWireValue(specsById[colId]?.role) == CollectionRole.WANT
    }
    val appearances =
        loadAppearancesForEntry(
            dao = dao,
            entry = entry,
            statuses = statuses,
            memberColIds = memberColIds,
            allSpecs = allSpecs,
            titlesById = titlesById,
            epScoreCache = epScoreCache,
        )
    val matchingArtistId =
        if (entry.kind == EntryKind.ALBUM && entry.primaryCreator.isNotBlank()) {
            dao.findActiveArtistByTitle(entry.primaryCreator)?.id
        } else {
            null
        }
    val artistLibraryAlbums =
        if (entry.kind == EntryKind.ARTIST) {
            loadArtistLibraryAlbumsFromDao(dao, entry.title, globalTiers)
        } else {
            emptyList()
        }
    val albumChildSongs = loadAlbumChildSongsFromDao(dao, entry)
    val previousEntryTitle = loadPreviousEntryTitleFromDao(dao, previousEntryId)
    return CatalogEntryDetailResult(
        entry = entry,
        appearances = appearances,
        matchingArtistId = matchingArtistId,
        artistLibraryAlbums = artistLibraryAlbums,
        albumChildSongs = albumChildSongs,
        isStarred = isStarred,
        isInWantQueue = isInWantQueue,
        previousEntryTitle = previousEntryTitle,
    )
}

private suspend fun loadAlbumChildSongsFromDao(
    dao: RocheDao,
    entry: CatalogEntryItem,
): List<CatalogEntryItem> =
    if (entry.kind == EntryKind.ALBUM) {
        hydrateDomainEntriesFromDao(
            dao,
            dao.getAlbumChildSongs(entry.id, MAX_ALBUM_CHILD_SONGS),
        )
    } else {
        emptyList()
    }

private suspend fun loadPreviousEntryTitleFromDao(
    dao: RocheDao,
    previousEntryId: String?,
): String? =
    previousEntryId
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.let { prevId ->
            val resolvedPrev = followMergedIdInDao(dao, prevId) ?: prevId
            dao.getEntryById(resolvedPrev)?.title
        }

private suspend fun loadAppearancesForEntry(
    dao: RocheDao,
    entry: CatalogEntryItem,
    statuses: Set<ConsumptionStatus>,
    memberColIds: Set<String>,
    allSpecs: List<CollectionSpecEntity>,
    titlesById: Map<String, String>,
    epScoreCache: EpScoreCache?,
): List<CatalogListAppearance> =
    allSpecs
        .mapNotNull { spec ->
            resolveAppearanceForSpec(
                dao = dao,
                spec = spec,
                entry = entry,
                statuses = statuses,
                memberColIds = memberColIds,
                titlesById = titlesById,
                epScoreCache = epScoreCache,
            )
        }
        .sortedWith(
            compareByDescending<CatalogListAppearance> { it.isDynamic }
                .thenBy(SORT_TITLE_COMPARATOR) { it.title }
        )

private suspend fun resolveAppearanceForSpec(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    entry: CatalogEntryItem,
    statuses: Set<ConsumptionStatus>,
    memberColIds: Set<String>,
    titlesById: Map<String, String>,
    epScoreCache: EpScoreCache?,
): CatalogListAppearance? {
    val rawRole = CollectionRole.fromWireValue(spec.role)
    val role = if (spec.collectionId == STARRED_COLLECTION_ID) CollectionRole.LIST else rawRole
    if (role != CollectionRole.LIST || spec.collectionId == UP_NEXT_COLLECTION_ID) return null
    val matches =
        if (spec.isDynamic) {
            matchesDynamicCollectionRule(
                rule = parseDynamicCollectionRule(spec.ruleJson),
                kind = entry.kind,
                creators = entry.creators,
                releaseYear = entry.releaseYear,
                statuses = statuses,
            )
        } else {
            spec.collectionId in memberColIds
        }
    if (!matches) return null
    val specTitle = resolveSpecTitle(spec, titlesById)
    val settlement =
        resolveEntrySettlementFromDao(
            dao = dao,
            entryId = entry.id,
            targetSpec = spec,
            specTitle = specTitle,
            epScoreCache = epScoreCache,
            includeNeighbors = false,
            preferComparedPool = false,
        )
    if (settlement != null) {
        return CatalogListAppearance(
            collectionId = spec.collectionId,
            title = specTitle,
            rank = settlement.rank,
            totalCount = settlement.totalCount,
            tier = settlement.tier,
            isDynamic = spec.isDynamic,
            scoreOutOfTen = settlement.scoreOutOfTen.takeIf { settlement.tier != null },
        )
    }
    val poolTotal = resolveCollectionMemberCount(dao, spec, epScoreCache)
    return CatalogListAppearance(
        collectionId = spec.collectionId,
        title = specTitle,
        rank = null,
        totalCount = poolTotal,
        tier = null,
        isDynamic = spec.isDynamic,
        scoreOutOfTen = null,
    )
}

private suspend fun loadArtistLibraryAlbumsFromDao(
    dao: RocheDao,
    artistName: String,
    globalTiers: GlobalTierIndex,
): List<ArtistLibraryAlbum> {
    val normalized = artistName.trim().lowercase(Locale.ROOT)
    if (normalized.isEmpty()) return emptyList()
    val rawCandidates = dao.getActiveAlbumsByCreatorLike(buildSqlContainsPattern(artistName.trim()))
    val hydrated =
        hydrateDomainEntriesFromDao(dao, rawCandidates).filter { album ->
            album.creators.any { it.trim().lowercase(Locale.ROOT) == normalized }
        }
    if (hydrated.isEmpty()) return emptyList()
    val comparedJson = encodeOptionalSqlJsonArray(globalTiers.tierByComparedEntryId.keys.toList())
    val engagedIds =
        filterEntryIdsByStatusChunked(
            dao = dao,
            ids = hydrated.map { it.id },
            status = ListStatusFilter.ENGAGED,
            comparedJson = comparedJson,
        )
    return hydrated
        .sortedWith(
            compareByDescending<CatalogEntryItem> { it.releaseYear ?: Int.MIN_VALUE }
                .thenBy(SORT_TITLE_COMPARATOR) { it.title }
        )
        .map { album ->
            val tier =
                if (album.id in engagedIds) {
                    globalTiers.tierForConsumed(album.id, EntryKind.ALBUM)
                } else {
                    null
                }
            ArtistLibraryAlbum(entry = album, tier = tier)
        }
}

internal suspend fun searchCatalogEntriesFromDao(
    dao: RocheDao,
    rawQuery: String,
    includeWhenBlank: Boolean,
    limit: Int,
    globalTiers: GlobalTierIndex,
): CatalogSearchPageResult {
    val cleanQuery = rawQuery.replace("\u0000", "").trim().trimStart('#').trim()
    val safeLimit = limit.coerceAtLeast(1)
    return when {
        cleanQuery.isEmpty() && !includeWhenBlank -> CatalogSearchPageResult()
        cleanQuery.isEmpty() -> loadBlankCatalogBrowse(dao, safeLimit, globalTiers)
        else -> executeNonBlankCatalogSearch(dao, cleanQuery, safeLimit, globalTiers)
    }
}

private suspend fun loadBlankCatalogBrowse(
    dao: RocheDao,
    safeLimit: Int,
    globalTiers: GlobalTierIndex,
): CatalogSearchPageResult {
    val total = dao.countBrowseCatalogEntries()
    val rawPage = dao.getBrowseCatalogEntriesPage(safeLimit, 0)
    val matches = hydrateCatalogSearchMatches(dao, rawPage, "", globalTiers, safeLimit)
    return CatalogSearchPageResult(
        matches = matches,
        totalCount = total,
        hasMore = matches.size < total,
    )
}

private suspend fun executeNonBlankCatalogSearch(
    dao: RocheDao,
    cleanQuery: String,
    safeLimit: Int,
    globalTiers: GlobalTierIndex,
): CatalogSearchPageResult {
    val fetchLimit = maxOf(safeLimit * 2, CATALOG_SEARCH_SQL_FETCH_FLOOR)
    val byId = LinkedHashMap<String, EntryEntity>()
    val textTotal = fetchCatalogTextMatches(dao, cleanQuery, fetchLimit, byId)
    val extraTotal = appendCatalogYearKindMatches(dao, cleanQuery, fetchLimit, byId)
    val anyHitLimit = textTotal >= fetchLimit || extraTotal >= fetchLimit
    val finalTotal = if (anyHitLimit) maxOf(textTotal, extraTotal, byId.size) else byId.size
    val matches =
        hydrateCatalogSearchMatches(
            dao = dao,
            rawEntries = byId.values.toList(),
            cleanQuery = cleanQuery,
            globalTiers = globalTiers,
            limit = safeLimit,
        )
    return CatalogSearchPageResult(
        matches = matches,
        totalCount = finalTotal,
        hasMore = matches.size < finalTotal,
    )
}

private suspend fun fetchCatalogTextMatches(
    dao: RocheDao,
    cleanQuery: String,
    fetchLimit: Int,
    outById: MutableMap<String, EntryEntity>,
): Int {
    val likePattern = buildSqlContainsPattern(cleanQuery)
    val prefixPattern = buildSqlPrefixPattern(asciiLowercase(cleanQuery))
    val tokens = extractFtsTokenQueries(cleanQuery)
    if (tokens.isEmpty()) {
        dao.searchCatalogEntriesByLike(likePattern, prefixPattern, fetchLimit).forEach {
            outById[it.id] = it
        }
        return dao.countCatalogEntriesByLike(likePattern)
    }
    val ftsQuery = "{title creatorsJson} : (${tokens.joinToString(" ")})"
    val ftsRows = runSuspendCatching {
        dao.searchCatalogEntriesByFts(ftsQuery, prefixPattern, fetchLimit)
    }
        .getOrElse { dao.searchCatalogEntriesByLike(likePattern, prefixPattern, fetchLimit) }
    ftsRows.forEach { outById[it.id] = it }
    return runSuspendCatching { dao.countCatalogEntriesByFts(ftsQuery) }
        .getOrElse { dao.countCatalogEntriesByLike(likePattern) }
}

private suspend fun appendCatalogYearKindMatches(
    dao: RocheDao,
    cleanQuery: String,
    fetchLimit: Int,
    outById: MutableMap<String, EntryEntity>,
): Int {
    var maxCount = 0
    val yearInt = cleanQuery.toIntOrNull()?.takeIf { it in MIN_CATALOG_YEAR..MAX_CATALOG_YEAR }
    if (yearInt != null) {
        dao.searchCatalogEntriesByYear(yearInt, fetchLimit).forEach {
            outById.putIfAbsent(it.id, it)
        }
        maxCount = maxOf(maxCount, dao.countCatalogEntriesByYear(yearInt))
    }
    val matchedKinds =
        SEARCHABLE_CATALOG_ENTRY_KINDS.filter {
                it.displayLabel.contains(cleanQuery, ignoreCase = true)
            }
            .map { it.wireValue }
    if (matchedKinds.isNotEmpty()) {
        dao.searchCatalogEntriesByKinds(matchedKinds, fetchLimit).forEach {
            outById.putIfAbsent(it.id, it)
        }
        maxCount = maxOf(maxCount, dao.countCatalogEntriesByKinds(matchedKinds))
    }
    return maxCount
}

private suspend fun hydrateCatalogSearchMatches(
    dao: RocheDao,
    rawEntries: List<EntryEntity>,
    cleanQuery: String,
    globalTiers: GlobalTierIndex,
    limit: Int,
): List<CatalogSearchEntryMatch> {
    if (rawEntries.isEmpty()) return emptyList()
    val domainEntries = hydrateDomainEntriesFromDao(dao, rawEntries)
    val comparedJson = encodeOptionalSqlJsonArray(globalTiers.tierByComparedEntryId.keys.toList())
    val engagedIds =
        filterEntryIdsByStatusChunked(
            dao = dao,
            ids = domainEntries.map { it.id },
            status = ListStatusFilter.ENGAGED,
            comparedJson = comparedJson,
        )
    val tierById =
        domainEntries
            .mapNotNull { entry ->
                if (entry.id in engagedIds) {
                    globalTiers.tierForConsumed(entry.id, entry.kind)?.let { entry.id to it }
                } else {
                    null
                }
            }
            .toMap()
    val comparator =
        compareByDescending<CatalogEntryItem> {
                cleanQuery.isNotEmpty() && it.title.startsWith(cleanQuery, ignoreCase = true)
            }
            .thenByDescending { it.id in tierById }
            .thenBy(SORT_TITLE_COMPARATOR) { it.title }
    return domainEntries.sortedWith(comparator).take(limit).map { entry ->
        CatalogSearchEntryMatch(entry = entry, tier = tierById[entry.id])
    }
}

private suspend fun loadEntryTitlesChunked(dao: RocheDao, ids: List<String>): Map<String, String> {
    if (ids.isEmpty()) return emptyMap()
    val result = HashMap<String, String>(ids.size)
    for (chunk in ids.distinct().chunked(CATALOG_SQL_BIND_CHUNK_SIZE)) {
        for (row in dao.getEntryTitlesByIds(chunk)) {
            result[row.id] = row.title
        }
    }
    return result
}

private fun computeRankedTierCounts(entries: List<RankedCatalogEntry>): Map<Char, Int> {
    val counts = LinkedHashMap<Char, Int>()
    for (item in entries) {
        val tier = item.tier ?: continue
        counts[tier] = (counts[tier] ?: 0) + 1
    }
    return counts
}

internal fun computeRankedKindCounts(
    entries: List<RankedCatalogEntry>
): List<Pair<EntryKind, Int>> {
    val counts = HashMap<EntryKind, Int>()
    for (item in entries) {
        counts[item.entry.kind] = (counts[item.entry.kind] ?: 0) + 1
    }
    return counts.entries
        .sortedWith(
            compareByDescending<Map.Entry<EntryKind, Int>> { it.value }.thenBy { it.key.wireValue }
        )
        .map { it.key to it.value }
}

private val SEARCHABLE_CATALOG_ENTRY_KINDS =
    listOf(
        EntryKind.ALBUM,
        EntryKind.ARTIST,
        EntryKind.MOVIE,
        EntryKind.TV,
        EntryKind.BOOK,
        EntryKind.GAME,
        EntryKind.SONG,
    )
private const val CATALOG_SEARCH_SQL_FETCH_FLOOR = 64
private const val ASCII_CASE_DELTA = 'a'.code - 'A'.code
private const val MIN_CATALOG_YEAR = 1_000
private const val MAX_CATALOG_YEAR = 2_999
