package com.grayvines.roche.data.catalog

import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.KindCountRow
import com.grayvines.roche.data.local.MergeRedirectIndex
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.ListStatusFilter
import com.grayvines.roche.ranking.EpRankingEngine
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

internal data class BandedSourceDescriptor(
    val collectionId: String,
    val totalCount: Int,
    val allTotalCount: Int,
    val defaultStatus: ListStatusFilter,
    val comparedJson: String?,
    val kindCounts: List<Pair<EntryKind, Int>>,
    val isPriorityScoped: Boolean,
)

@Suppress("ComplexInterface")
internal interface BandedSourceAdapter {
    val descriptor: BandedSourceDescriptor

    suspend fun loadScopeSnapshot(epScoreCache: EpScoreCache?): ScopeOrderingsSnapshot

    suspend fun loadComparedMemberStubs(candidateIds: Collection<String>): List<ComparedMemberStub>

    suspend fun containsEntry(raw: EntryEntity): Boolean

    suspend fun countZeroBand(
        status: ListStatusFilter,
        kindFilters: Set<EntryKind>,
        excludeIds: List<String>,
        comparedJsonOverride: String? = descriptor.comparedJson,
    ): Int

    suspend fun fetchZeroBandSlice(
        status: ListStatusFilter,
        kindFilters: Set<EntryKind>,
        excludeIds: List<String>,
        offset: Int,
        limit: Int,
        comparedJsonOverride: String? = descriptor.comparedJson,
    ): List<EntryEntity>

    suspend fun loadKindCounts(
        status: ListStatusFilter,
        comparedJsonOverride: String?,
    ): List<Pair<EntryKind, Int>>

    suspend fun countUnengaged(kindFilters: Set<EntryKind>): Int

    suspend fun fetchUnengagedSlice(
        kindFilters: Set<EntryKind>,
        offset: Int,
        limit: Int,
    ): List<EntryEntity>

    suspend fun findZeroBandNeighbor(
        raw: EntryEntity,
        excludeIds: List<String>,
        forward: Boolean,
    ): EntryEntity?

    suspend fun countZeroBandBefore(raw: EntryEntity, excludeIds: List<String>): Int

    suspend fun sampleRandomEntries(limit: Int): List<EntryEntity>

    suspend fun filterRecentMemberIds(recentConsumedIds: List<String>): List<String>

    suspend fun loadTopFamiliarUncompared(
        comparedIds: Set<String>,
        limit: Int,
        writeLock: com.grayvines.roche.data.local.DbWriteLock?,
    ): Pair<List<String>, FamiliarityScopeRefreshResult>

    suspend fun containsFocusEntry(focusEntryId: String): Boolean
}

internal class DynamicKindBandedSource(
    private val dao: RocheDao,
    collectionId: String,
    private val kind: EntryKind,
    private val defaultStatus: ListStatusFilter,
    private val ruleConsumedOnly: Boolean,
    private val comparedIds: Set<String>,
    private val totalCount: Int,
    private val allTotalCount: Int,
) : BandedSourceAdapter {
    private val comparedJson: String? = encodeOptionalSqlJsonArray(comparedIds.toList())
    private val poolStatusWire: String =
        if (ruleConsumedOnly) ListStatusFilter.CONSUMED.wireValue else defaultStatus.wireValue

    override val descriptor: BandedSourceDescriptor =
        BandedSourceDescriptor(
            collectionId = collectionId,
            totalCount = totalCount,
            allTotalCount = allTotalCount,
            defaultStatus = defaultStatus,
            comparedJson = comparedJson,
            kindCounts = if (totalCount > 0) listOf(kind to totalCount) else emptyList(),
            isPriorityScoped = false,
        )

    override suspend fun loadScopeSnapshot(epScoreCache: EpScoreCache?): ScopeOrderingsSnapshot =
        epScoreCache?.loadGlobalScopeSnapshot(dao)
            ?: buildColdScopeSnapshot(dao.getGlobalComparisons(), MergeRedirectIndex.load(dao))

    override suspend fun loadComparedMemberStubs(
        candidateIds: Collection<String>
    ): List<ComparedMemberStub> {
        if (candidateIds.isEmpty()) return emptyList()
        val result = ArrayList<ComparedMemberStub>()
        for (chunk in candidateIds.chunked(CATALOG_SQL_BIND_CHUNK_SIZE)) {
            val rows =
                if (ruleConsumedOnly) {
                    dao.getConsumedKindStubsByIds(kind.wireValue, chunk)
                } else {
                    dao.getActiveKindStubsByIds(kind.wireValue, chunk)
                }
            for (row in rows) {
                result.add(ComparedMemberStub(row.id, EntryKind.fromWireValue(row.kind), row.title))
            }
        }
        return result
    }

    override suspend fun containsEntry(raw: EntryEntity): Boolean {
        if (EntryKind.fromWireValue(raw.kind) != kind) return false
        return when {
            ruleConsumedOnly -> dao.hasConsumedLogForEntry(raw.id)
            defaultStatus == ListStatusFilter.ENGAGED ->
                raw.id in comparedIds || dao.hasEngagedStatusForEntry(raw.id)
            else -> true
        }
    }

    override suspend fun countZeroBand(
        status: ListStatusFilter,
        kindFilters: Set<EntryKind>,
        excludeIds: List<String>,
        comparedJsonOverride: String?,
    ): Int =
        when {
            kindFilters.isNotEmpty() && kind !in kindFilters -> 0
            ruleConsumedOnly && !status.includeFinished -> 0
            ruleConsumedOnly || status == defaultStatus ->
                (totalCount - excludeIds.size).coerceAtLeast(0)
            else -> countFilteredKindZeroBand(status, excludeIds, comparedJsonOverride)
        }

    private suspend fun countFilteredKindZeroBand(
        status: ListStatusFilter,
        excludeIds: List<String>,
        comparedJsonOverride: String?,
    ): Int {
        val modeCount =
            dao.countKindEntriesByStatus(kind.wireValue, status.wireValue, comparedJsonOverride)
        if (excludeIds.isEmpty()) return modeCount
        val excludedMatching =
            filterEntryIdsByStatusChunked(dao, excludeIds.toHashSet(), status, comparedJsonOverride)
                .size
        return (modeCount - excludedMatching).coerceAtLeast(0)
    }

    override suspend fun fetchZeroBandSlice(
        status: ListStatusFilter,
        kindFilters: Set<EntryKind>,
        excludeIds: List<String>,
        offset: Int,
        limit: Int,
        comparedJsonOverride: String?,
    ): List<EntryEntity> {
        if (kindFilters.isNotEmpty() && kind !in kindFilters) return emptyList()
        if (ruleConsumedOnly && !status.includeFinished) return emptyList()
        val effectiveMode =
            if (ruleConsumedOnly) ListStatusFilter.CONSUMED.wireValue else status.wireValue
        return dao.getKindEntriesPageByStatus(
            kind = kind.wireValue,
            statusMode = effectiveMode,
            comparedJson = comparedJsonOverride,
            excludedJson = encodeOptionalSqlJsonArray(excludeIds),
            limit = limit,
            offset = offset,
        )
    }

    override suspend fun loadKindCounts(
        status: ListStatusFilter,
        comparedJsonOverride: String?,
    ): List<Pair<EntryKind, Int>> {
        val count =
            when {
                ruleConsumedOnly && !status.includeFinished -> 0
                ruleConsumedOnly -> totalCount
                status == defaultStatus -> totalCount
                status == ListStatusFilter.ALL -> allTotalCount
                else ->
                    dao.countKindEntriesByStatus(
                        kind.wireValue,
                        status.wireValue,
                        comparedJsonOverride,
                    )
            }
        return if (count > 0) listOf(kind to count) else emptyList()
    }

    override suspend fun countUnengaged(kindFilters: Set<EntryKind>): Int {
        if (kindFilters.isNotEmpty() && kind !in kindFilters) return 0
        return dao.countUnengagedKindEntries(kind.wireValue, comparedJson)
    }

    override suspend fun fetchUnengagedSlice(
        kindFilters: Set<EntryKind>,
        offset: Int,
        limit: Int,
    ): List<EntryEntity> {
        if (kindFilters.isNotEmpty() && kind !in kindFilters) return emptyList()
        return dao.getUnengagedKindEntriesPage(
            kind = kind.wireValue,
            comparedJson = comparedJson,
            limit = limit,
            offset = offset,
        )
    }

    override suspend fun findZeroBandNeighbor(
        raw: EntryEntity,
        excludeIds: List<String>,
        forward: Boolean,
    ): EntryEntity? {
        val excludedJson = encodeOptionalSqlJsonArray(excludeIds)
        return if (forward) {
            dao.getKindNextByStatus(
                kind.wireValue,
                raw.title,
                raw.id,
                poolStatusWire,
                comparedJson,
                excludedJson,
            )
        } else {
            dao.getKindPrevByStatus(
                kind.wireValue,
                raw.title,
                raw.id,
                poolStatusWire,
                comparedJson,
                excludedJson,
            )
        }
    }

    override suspend fun countZeroBandBefore(raw: EntryEntity, excludeIds: List<String>): Int =
        dao.countKindBeforeByStatus(
            kind = kind.wireValue,
            title = raw.title,
            id = raw.id,
            statusMode = poolStatusWire,
            comparedJson = comparedJson,
            excludedJson = encodeOptionalSqlJsonArray(excludeIds),
        )

    override suspend fun sampleRandomEntries(limit: Int): List<EntryEntity> =
        dao.getRandomKindEntriesByStatus(kind.wireValue, poolStatusWire, comparedJson, limit)

    override suspend fun filterRecentMemberIds(recentConsumedIds: List<String>): List<String> {
        if (recentConsumedIds.isEmpty()) return emptyList()
        val matching = HashSet<String>()
        for (chunk in recentConsumedIds.chunked(CATALOG_SQL_BIND_CHUNK_SIZE)) {
            for (row in dao.getActiveEntryKindsByIds(chunk)) {
                if (row.kind == kind.wireValue) {
                    matching.add(row.id)
                }
            }
        }
        return recentConsumedIds.filter { it in matching }.take(RECENT_UNCOMPARED_LIMIT)
    }

    override suspend fun loadTopFamiliarUncompared(
        comparedIds: Set<String>,
        limit: Int,
        writeLock: com.grayvines.roche.data.local.DbWriteLock?,
    ): Pair<List<String>, FamiliarityScopeRefreshResult> {
        val excludeJson = encodeOptionalSqlJsonArray(comparedIds.toList())
        return loadTopFamiliarUncomparedForKind(
            dao = dao,
            kind = kind,
            statusMode = poolStatusWire,
            comparedIds = comparedIds,
            comparedJson = excludeJson,
            limit = limit,
            writeLock = writeLock,
        )
    }

    override suspend fun containsFocusEntry(focusEntryId: String): Boolean {
        val raw =
            dao.getEntryById(focusEntryId)?.takeIf { it.mergedIntoId.isNullOrBlank() }
                ?: return false
        if (EntryKind.fromWireValue(raw.kind) != kind) return false
        return !ruleConsumedOnly || dao.hasConsumedLogForEntry(focusEntryId)
    }
}

internal class ManualCollectionBandedSource(
    private val dao: RocheDao,
    spec: CollectionSpecEntity,
    private val defaultStatus: ListStatusFilter,
    private val comparedIds: Set<String>,
    private val totalCount: Int,
    private val allTotalCount: Int,
    kindCounts: List<Pair<EntryKind, Int>>,
) : BandedSourceAdapter {
    private val collectionId: String = spec.collectionId
    private val comparedJson: String? = encodeOptionalSqlJsonArray(comparedIds.toList())
    private val poolStatusWire: String = defaultStatus.wireValue
    private val isPriorityScoped: Boolean =
        CollectionRole.fromWireValue(spec.role) == CollectionRole.WANT ||
            spec.collectionId == UP_NEXT_COLLECTION_ID

    override val descriptor: BandedSourceDescriptor =
        BandedSourceDescriptor(
            collectionId = collectionId,
            totalCount = totalCount,
            allTotalCount = allTotalCount,
            defaultStatus = defaultStatus,
            comparedJson = comparedJson,
            kindCounts = kindCounts,
            isPriorityScoped = isPriorityScoped,
        )

    override suspend fun loadScopeSnapshot(epScoreCache: EpScoreCache?): ScopeOrderingsSnapshot =
        if (isPriorityScoped) {
            epScoreCache?.loadLocalScopeSnapshot(dao, collectionId)
                ?: run {
                    val redirects = MergeRedirectIndex.load(dao)
                    buildColdScopeSnapshot(
                        loadScopedComparisons(dao, collectionId, redirects),
                        redirects,
                    )
                }
        } else {
            epScoreCache?.loadGlobalScopeSnapshot(dao)
                ?: buildColdScopeSnapshot(dao.getGlobalComparisons(), MergeRedirectIndex.load(dao))
        }

    override suspend fun loadComparedMemberStubs(
        candidateIds: Collection<String>
    ): List<ComparedMemberStub> {
        if (candidateIds.isEmpty()) return emptyList()
        val result = ArrayList<ComparedMemberStub>()
        for (chunk in candidateIds.chunked(CATALOG_SQL_BIND_CHUNK_SIZE)) {
            for (row in
                dao.getColStubsByStatus(
                    collectionId,
                    chunk,
                    poolStatusWire,
                    comparedJson,
                )) {
                result.add(ComparedMemberStub(row.id, EntryKind.fromWireValue(row.kind), row.title))
            }
        }
        return result
    }

    override suspend fun containsEntry(raw: EntryEntity): Boolean {
        if (dao.hasCollectionMembership(collectionId, raw.id) <= 0) return false
        return defaultStatus != ListStatusFilter.ENGAGED ||
            raw.id in comparedIds ||
            dao.hasEngagedStatusForEntry(raw.id)
    }

    override suspend fun countZeroBand(
        status: ListStatusFilter,
        kindFilters: Set<EntryKind>,
        excludeIds: List<String>,
        comparedJsonOverride: String?,
    ): Int {
        if (kindFilters.isEmpty() && status == defaultStatus) {
            return (totalCount - excludeIds.size).coerceAtLeast(0)
        }
        val kindsJson =
            kindFilters
                .takeIf { it.isNotEmpty() }
                ?.let { encodeSqlStringJsonArray(it.map { k -> k.wireValue }) }
        return dao.countColByKindsStatus(
            collectionId = collectionId,
            statusMode = status.wireValue,
            comparedJson = comparedJsonOverride,
            kindsJson = kindsJson,
            excludedJson = encodeOptionalSqlJsonArray(excludeIds),
        )
    }

    override suspend fun fetchZeroBandSlice(
        status: ListStatusFilter,
        kindFilters: Set<EntryKind>,
        excludeIds: List<String>,
        offset: Int,
        limit: Int,
        comparedJsonOverride: String?,
    ): List<EntryEntity> {
        val kindsJson =
            kindFilters
                .takeIf { it.isNotEmpty() }
                ?.let { encodeSqlStringJsonArray(it.map { k -> k.wireValue }) }
        return dao.getColPageByStatus(
            collectionId = collectionId,
            statusMode = status.wireValue,
            comparedJson = comparedJsonOverride,
            kindsJson = kindsJson,
            excludedJson = encodeOptionalSqlJsonArray(excludeIds),
            limit = limit,
            offset = offset,
        )
    }

    override suspend fun loadKindCounts(
        status: ListStatusFilter,
        comparedJsonOverride: String?,
    ): List<Pair<EntryKind, Int>> =
        if (status == defaultStatus) {
            descriptor.kindCounts
        } else {
            loadManualKindCounts(dao, collectionId, status, comparedJsonOverride)
        }

    override suspend fun countUnengaged(kindFilters: Set<EntryKind>): Int {
        val kindsJson =
            kindFilters
                .takeIf { it.isNotEmpty() }
                ?.let { encodeSqlStringJsonArray(it.map { k -> k.wireValue }) }
        return dao.countUnengagedCol(collectionId, comparedJson, kindsJson)
    }

    override suspend fun fetchUnengagedSlice(
        kindFilters: Set<EntryKind>,
        offset: Int,
        limit: Int,
    ): List<EntryEntity> {
        val kindsJson =
            kindFilters
                .takeIf { it.isNotEmpty() }
                ?.let { encodeSqlStringJsonArray(it.map { k -> k.wireValue }) }
        return dao.getUnengagedColPage(
            collectionId = collectionId,
            comparedJson = comparedJson,
            kindsJson = kindsJson,
            limit = limit,
            offset = offset,
        )
    }

    override suspend fun findZeroBandNeighbor(
        raw: EntryEntity,
        excludeIds: List<String>,
        forward: Boolean,
    ): EntryEntity? {
        val excludedJson = encodeOptionalSqlJsonArray(excludeIds)
        return if (forward) {
            dao.getColNextByStatus(
                collectionId,
                raw.title,
                raw.id,
                poolStatusWire,
                comparedJson,
                excludedJson,
            )
        } else {
            dao.getColPrevByStatus(
                collectionId,
                raw.title,
                raw.id,
                poolStatusWire,
                comparedJson,
                excludedJson,
            )
        }
    }

    override suspend fun countZeroBandBefore(raw: EntryEntity, excludeIds: List<String>): Int =
        dao.countColBeforeByStatus(
            collectionId = collectionId,
            title = raw.title,
            id = raw.id,
            statusMode = poolStatusWire,
            comparedJson = comparedJson,
            excludedJson = encodeOptionalSqlJsonArray(excludeIds),
        )

    override suspend fun sampleRandomEntries(limit: Int): List<EntryEntity> =
        dao.getRandomColByStatus(collectionId, poolStatusWire, comparedJson, limit)

    override suspend fun filterRecentMemberIds(recentConsumedIds: List<String>): List<String> {
        if (recentConsumedIds.isEmpty()) return emptyList()
        val matching = HashSet<String>()
        for (chunk in recentConsumedIds.chunked(CATALOG_SQL_BIND_CHUNK_SIZE)) {
            for (row in
                dao.getColStubsByStatus(collectionId, chunk, poolStatusWire, comparedJson)) {
                matching.add(row.id)
            }
        }
        return recentConsumedIds.filter { it in matching }.take(RECENT_UNCOMPARED_LIMIT)
    }

    override suspend fun loadTopFamiliarUncompared(
        comparedIds: Set<String>,
        limit: Int,
        writeLock: com.grayvines.roche.data.local.DbWriteLock?,
    ): Pair<List<String>, FamiliarityScopeRefreshResult> {
        val kinds = descriptor.kindCounts.map { it.first }
        val excludeJson = encodeOptionalSqlJsonArray(comparedIds.toList())
        return loadTopFamiliarUncomparedForManualCollection(
            dao = dao,
            collectionId = collectionId,
            kinds = kinds,
            statusMode = poolStatusWire,
            comparedIds = comparedIds,
            comparedJson = excludeJson,
            limit = limit,
            writeLock = writeLock,
        )
    }

    override suspend fun containsFocusEntry(focusEntryId: String): Boolean {
        val raw =
            dao.getEntryById(focusEntryId)?.takeIf { it.mergedIntoId.isNullOrBlank() }
                ?: return false
        return dao.hasCollectionMembership(collectionId, raw.id) > 0
    }
}

internal data class BandedRankingContext(
    val collectionId: String,
    val totalCount: Int,
    val kindCounts: List<Pair<EntryKind, Int>>,
    val scopeComparedIds: List<String>,
    val comparedScores: Map<String, EpRankingEngine.Score>,
    val bands: ComparedStubBands,
    val quantiles: VirtualQuantileResult,
    val hasTierComparisons: Boolean,
    val minMean: Double,
    val maxMean: Double,
) {
    val nonZeroBandIds: List<String> = (bands.bandAbove + bands.bandBelow).map { it.id }

    val zeroBandTotalCount: Int =
        (totalCount - bands.bandAbove.size - bands.bandBelow.size).coerceAtLeast(0)

    val defaultTier: Char? =
        if (hasTierComparisons) quantiles.defaultBucket?.let(EpRankingEngine::tierLabel) else null

    val tierCounts: Map<Char, Int> = if (hasTierComparisons) quantiles.tierCounts else emptyMap()

    fun tierFor(entryId: String): Char? {
        if (!hasTierComparisons) return null
        val bucket = quantiles.bucketByComparedId[entryId] ?: quantiles.defaultBucket ?: return null
        return EpRankingEngine.tierLabel(bucket)
    }

    fun matchesStubFilters(
        stub: ComparedMemberStub,
        tierFilter: Char?,
        kindFilters: Set<EntryKind>,
    ): Boolean {
        val kindOk = kindFilters.isEmpty() || stub.kind in kindFilters
        val tierOk = tierFilter == null || tierFor(stub.id) == tierFilter
        return kindOk && tierOk
    }

    fun toRanked(entry: CatalogEntryItem, rank: Int): RankedCatalogEntry {
        val score = comparedScores[entry.id] ?: EpRankingEngine.Score()
        return RankedCatalogEntry(
            entry = entry,
            rank = rank,
            mean = score.mean,
            variance = score.variance,
            scoreOutOfTen = EpRankingEngine.displayScoreOutOfTen(score.mean, minMean, maxMean),
            tier = tierFor(entry.id),
        )
    }
}

internal data class EntryPlacementWithNeighbors(
    val ranked: RankedCatalogEntry,
    val neighbors: List<RankedCatalogEntry>,
)

internal class BandedRankingEngine(
    private val dao: RocheDao,
    private val source: BandedSourceAdapter,
    private val epScoreCache: EpScoreCache?,
) {
    suspend fun loadPage(
        statusFilter: ListStatusFilter?,
        tierFilter: Char?,
        kindFilters: Set<EntryKind>,
        limit: Int,
        offset: Int,
    ): CatalogCollectionPageResult {
        val ctx = buildContext()
        val desc = source.descriptor
        val effectiveStatus =
            if (desc.isPriorityScoped) ListStatusFilter.ALL else statusFilter ?: desc.defaultStatus
        val isIncludingUnengaged =
            desc.defaultStatus == ListStatusFilter.ENGAGED && effectiveStatus.includeNew
        val poolFilterStatus =
            if (desc.defaultStatus == ListStatusFilter.ENGAGED) {
                effectiveStatus.engagedPoolFilter()
            } else {
                effectiveStatus
            }
        val statusNarrowsPool = poolFilterStatus != desc.defaultStatus
        val (allowedCompared, overrides) =
            resolvePageOverrides(ctx, desc, effectiveStatus, poolFilterStatus, statusNarrowsPool)
        if (kindFilters.isNotEmpty() && overrides.kindCounts.none { it.first in kindFilters }) {
            return emptyFilteredPage(
                ctx,
                desc,
                effectiveStatus,
                overrides.tierCounts,
                overrides.kindCounts,
            )
        }
        return if (tierFilter != null && tierFilter != ctx.defaultTier) {
            buildTierOnlyPage(
                ctx = ctx,
                effectiveStatus = effectiveStatus,
                allowedCompared = allowedCompared,
                overrides = overrides,
                tierFilter = tierFilter,
                kindFilters = kindFilters,
                limit = limit,
                offset = offset,
            )
        } else {
            loadZeroBandPage(
                ctx = ctx,
                effectiveStatus = effectiveStatus,
                isIncludingUnengaged = isIncludingUnengaged,
                poolFilterStatus = poolFilterStatus,
                statusNarrowsPool = statusNarrowsPool,
                allowedCompared = allowedCompared,
                overrides = overrides,
                tierFilter = tierFilter,
                kindFilters = kindFilters,
                limit = limit,
                offset = offset,
            )
        }
    }

    private suspend fun resolvePageOverrides(
        ctx: BandedRankingContext,
        desc: BandedSourceDescriptor,
        effectiveStatus: ListStatusFilter,
        poolFilterStatus: ListStatusFilter?,
        statusNarrowsPool: Boolean,
    ): Pair<Set<String>?, PageDisplayOverrides> {
        val effectiveComparedJson = resolveEffectiveComparedJson(desc, ctx, effectiveStatus)
        val displayKindCounts =
            if (effectiveStatus == desc.defaultStatus) {
                ctx.kindCounts
            } else {
                source.loadKindCounts(effectiveStatus, effectiveComparedJson)
            }
        val allowedCompared =
            when {
                poolFilterStatus == null -> emptySet()
                statusNarrowsPool ->
                    filterEntryIdsByStatusChunked(
                        dao = dao,
                        ids = ctx.comparedScores.keys,
                        status = poolFilterStatus,
                        comparedJson = effectiveComparedJson,
                    )
                else -> null
            }
        val displayTierCounts =
            computeDisplayTierCounts(
                source = source,
                ctx = ctx,
                poolFilterStatus = poolFilterStatus,
                statusNarrowsPool = statusNarrowsPool,
                allowedCompared = allowedCompared,
                effectiveComparedJson = effectiveComparedJson,
            )
        return allowedCompared to
            PageDisplayOverrides(
                comparedJson = effectiveComparedJson,
                tierCounts = displayTierCounts,
                kindCounts = displayKindCounts,
            )
    }

    private fun emptyFilteredPage(
        ctx: BandedRankingContext,
        desc: BandedSourceDescriptor,
        effectiveStatus: ListStatusFilter,
        tierCounts: Map<Char, Int>,
        kindCounts: List<Pair<EntryKind, Int>>,
    ): CatalogCollectionPageResult =
        CatalogCollectionPageResult(
            collectionId = ctx.collectionId,
            entries = emptyList(),
            totalCount = ctx.totalCount,
            allTotalCount = desc.allTotalCount,
            filteredTotalCount = 0,
            statusFilter = effectiveStatus,
            defaultStatusFilter = desc.defaultStatus,
            tierCounts = tierCounts,
            kindCounts = kindCounts,
            hasMore = false,
        )

    suspend fun resolveSettlement(
        entryId: String,
        specTitle: String,
        includeNeighbors: Boolean,
        preferComparedPool: Boolean = true,
    ): RankSettlementSummary? {
        val raw =
            dao.getEntryById(entryId)?.takeIf { it.mergedIntoId.isNullOrBlank() } ?: return null
        if (!source.containsEntry(raw)) return null
        val ctx = buildContext()
        val comparedCount = ctx.comparedScores.size
        val isCompared = entryId in ctx.comparedScores
        val placement =
            if (preferComparedPool && isCompared && comparedCount < ctx.totalCount) {
                resolveComparedPoolPlacement(
                    dao = dao,
                    raw = raw,
                    ctx = ctx,
                    isPriorityScoped = source.descriptor.isPriorityScoped,
                    includeNeighbors = includeNeighbors,
                )
            } else {
                resolvePlacement(raw, ctx, includeNeighbors)
            }
        val entry = placement.ranked.entry
        return RankSettlementSummary(
            entryId = entryId,
            title = entry.title,
            collectionTitle = specTitle,
            rank = placement.ranked.rank,
            totalCount = ctx.totalCount,
            tier = placement.ranked.tier,
            scoreOutOfTen = placement.ranked.scoreOutOfTen,
            subtitle = entry.subtitleLine,
            thumbnailUrl = entry.thumbnailUrl,
            neighbors = placement.neighbors,
            url = entry.url,
            comparedCount = comparedCount,
            isCompared = isCompared,
            kind = entry.kind,
        )
    }

    suspend fun loadRankPoolSnapshot(
        resolvedFocusId: String?,
        excludedSamplePadding: Int,
        recentConsumedIds: List<String> = emptyList(),
    ): RankCandidatePoolSnapshot =
        loadBandedRankPoolSnapshot(
            dao = dao,
            source = source,
            epScoreCache = epScoreCache,
            resolvedFocusId = resolvedFocusId,
            excludedSamplePadding = excludedSamplePadding,
            recentConsumedIds = recentConsumedIds,
        )

    private suspend fun buildContext(): BandedRankingContext {
        val desc = source.descriptor
        val scope = source.loadScopeSnapshot(epScoreCache)
        val comparedStubs = source.loadComparedMemberStubs(scope.comparedIds)
        val targetIds = comparedStubs.map { it.id }
        val targetScores = resolveTargetScores(scope, targetIds)
        val comparedScores = comparedStubs.associate {
            it.id to (targetScores[it.id] ?: EpRankingEngine.Score())
        }
        val uncomparedCount = (desc.totalCount - comparedStubs.size).coerceAtLeast(0)
        val bands = splitComparedStubBands(comparedStubs, comparedScores, uncomparedCount > 0)
        val hasTierComparisons = !desc.isPriorityScoped && comparedStubs.isNotEmpty()
        val quantiles =
            if (hasTierComparisons) {
                computeQuantilesWithUncompared(comparedScores, uncomparedCount)
            } else {
                VirtualQuantileResult()
            }
        val comparedMin = comparedScores.values.minOfOrNull { it.mean }
        val comparedMax = comparedScores.values.maxOfOrNull { it.mean }
        val minMean =
            when {
                comparedMin == null -> 0.0
                uncomparedCount > 0 -> minOf(comparedMin, 0.0)
                else -> comparedMin
            }
        val maxMean =
            when {
                comparedMax == null -> 0.0
                uncomparedCount > 0 -> maxOf(comparedMax, 0.0)
                else -> comparedMax
            }
        return BandedRankingContext(
            collectionId = desc.collectionId,
            totalCount = desc.totalCount,
            kindCounts = desc.kindCounts,
            scopeComparedIds = scope.comparedIds,
            comparedScores = comparedScores,
            bands = bands,
            quantiles = quantiles,
            hasTierComparisons = hasTierComparisons,
            minMean = minMean,
            maxMean = maxMean,
        )
    }

    private suspend fun buildTierOnlyPage(
        ctx: BandedRankingContext,
        effectiveStatus: ListStatusFilter,
        allowedCompared: Set<String>?,
        overrides: PageDisplayOverrides,
        tierFilter: Char,
        kindFilters: Set<EntryKind>,
        limit: Int,
        offset: Int,
    ): CatalogCollectionPageResult {
        val desc = source.descriptor
        val matched =
            (ctx.bands.bandAbove + ctx.bands.bandZeroCompared + ctx.bands.bandBelow).filter { stub
                ->
                (allowedCompared == null || stub.id in allowedCompared) &&
                    ctx.matchesStubFilters(stub, tierFilter, kindFilters)
            }
        val sliceStubs =
            if (offset >= matched.size) {
                emptyList()
            } else {
                matched.subList(offset, offset + minOf(limit, matched.size - offset))
            }
        val hydratedById = hydrateLiveEntriesById(sliceStubs.map { it.id })
        val slice = sliceStubs.mapIndexedNotNull { idx, stub ->
            hydratedById[stub.id]?.let { entry -> ctx.toRanked(entry, offset + idx + 1) }
        }
        return CatalogCollectionPageResult(
            collectionId = ctx.collectionId,
            entries = slice,
            totalCount = ctx.totalCount,
            allTotalCount = desc.allTotalCount,
            filteredTotalCount = matched.size,
            statusFilter = effectiveStatus,
            defaultStatusFilter = desc.defaultStatus,
            tierCounts = overrides.tierCounts,
            kindCounts = overrides.kindCounts,
            hasMore = offset + sliceStubs.size < matched.size,
        )
    }

    private suspend fun computePoolBands(
        ctx: BandedRankingContext,
        criteria: BandFilterCriteria,
        poolFilterStatus: ListStatusFilter?,
        zeroStatus: ListStatusFilter,
        kindFilters: Set<EntryKind>,
        tierFilter: Char?,
        comparedJson: String?,
    ): Triple<List<Pair<Int, String>>, Int, List<Pair<Int, String>>> {
        if (poolFilterStatus == null) return Triple(emptyList(), 0, emptyList())
        val aboveRanked = rankBandEntries(ctx, ctx.bands.bandAbove, criteria, 1, 1)
        val excludeIds = buildZeroBandExclusions(ctx, tierFilter)
        val zeroTotal = source.countZeroBand(zeroStatus, kindFilters, excludeIds, comparedJson)
        val belowRanked =
            rankBandEntries(
                ctx,
                ctx.bands.bandBelow,
                criteria,
                aboveRanked.size + zeroTotal + 1,
                ctx.totalCount - ctx.bands.bandBelow.size + 1,
            )
        return Triple(aboveRanked, zeroTotal, belowRanked)
    }

    private suspend fun loadZeroBandPage(
        ctx: BandedRankingContext,
        effectiveStatus: ListStatusFilter,
        isIncludingUnengaged: Boolean,
        poolFilterStatus: ListStatusFilter?,
        statusNarrowsPool: Boolean,
        allowedCompared: Set<String>?,
        overrides: PageDisplayOverrides,
        tierFilter: Char?,
        kindFilters: Set<EntryKind>,
        limit: Int,
        offset: Int,
    ): CatalogCollectionPageResult {
        val desc = source.descriptor
        val criteria =
            BandFilterCriteria(
                tierFilter = tierFilter,
                kindFilters = kindFilters,
                allowedIds = allowedCompared,
                isFiltered = tierFilter != null || kindFilters.isNotEmpty() || statusNarrowsPool,
            )
        val zeroStatus = poolFilterStatus ?: desc.defaultStatus
        val (aboveRanked, zeroTotal, belowRanked) =
            computePoolBands(
                ctx = ctx,
                criteria = criteria,
                poolFilterStatus = poolFilterStatus,
                zeroStatus = zeroStatus,
                kindFilters = kindFilters,
                tierFilter = tierFilter,
                comparedJson = overrides.comparedJson,
            )
        val unengagedTotal =
            countUnengagedIfRequested(isIncludingUnengaged, tierFilter, kindFilters)
        val filteredTotal = aboveRanked.size + zeroTotal + belowRanked.size + unengagedTotal
        val slices =
            fetchFourBandSlices(
                zeroStatus,
                overrides.comparedJson,
                kindFilters,
                aboveRanked,
                belowRanked,
                buildZeroBandExclusions(ctx, tierFilter),
                zeroTotal,
                unengagedTotal,
                limit,
                offset,
            )
        val comparedIds = slices.aboveSlice.map { it.second } + slices.belowSlice.map { it.second }
        val pageEntries =
            buildFourBandResult(
                ctx,
                hydrateLiveEntriesById(comparedIds),
                criteria.isFiltered,
                aboveRanked.size,
                aboveRanked.size + zeroTotal + belowRanked.size,
                slices,
            )
        return buildCollectionPageResult(
            ctx,
            desc,
            pageEntries,
            filteredTotal,
            effectiveStatus,
            overrides,
            offset,
        )
    }

    private suspend fun countUnengagedIfRequested(
        isIncludingUnengaged: Boolean,
        tierFilter: Char?,
        kindFilters: Set<EntryKind>,
    ): Int =
        if (isIncludingUnengaged && tierFilter == null) {
            source.countUnengaged(kindFilters)
        } else {
            0
        }

    private suspend fun fetchFourBandSlices(
        zeroStatus: ListStatusFilter,
        comparedJson: String?,
        kindFilters: Set<EntryKind>,
        aboveRanked: List<Pair<Int, String>>,
        belowRanked: List<Pair<Int, String>>,
        excludeIds: List<String>,
        zeroTotal: Int,
        unengagedTotal: Int,
        limit: Int,
        offset: Int,
    ): FourBandSlices {
        var cursor = offset
        var remaining = limit
        val aboveSlice = takeRankedWindow(aboveRanked, cursor, remaining)
        remaining -= aboveSlice.size
        cursor += aboveSlice.size

        val zeroStartOffset = (cursor - aboveRanked.size).coerceAtLeast(0)
        val zeroDomain =
            if (remaining > 0 && zeroStartOffset < zeroTotal) {
                val raw =
                    source.fetchZeroBandSlice(
                        zeroStatus,
                        kindFilters,
                        excludeIds,
                        zeroStartOffset,
                        remaining,
                        comparedJson,
                    )
                hydrateDomainEntriesFromDao(dao, raw)
            } else {
                emptyList()
            }
        remaining -= zeroDomain.size
        cursor += zeroDomain.size

        val belowStartOffset = (cursor - aboveRanked.size - zeroTotal).coerceAtLeast(0)
        val belowSlice = takeRankedWindow(belowRanked, belowStartOffset, remaining)
        remaining -= belowSlice.size
        cursor += belowSlice.size

        val unengagedBase = aboveRanked.size + zeroTotal + belowRanked.size
        val unengagedStartOffset = (cursor - unengagedBase).coerceAtLeast(0)
        val unengagedDomain =
            if (remaining > 0 && unengagedStartOffset < unengagedTotal) {
                val raw = source.fetchUnengagedSlice(kindFilters, unengagedStartOffset, remaining)
                hydrateDomainEntriesFromDao(dao, raw)
            } else {
                emptyList()
            }
        return FourBandSlices(
            aboveSlice = aboveSlice,
            zeroStartOffset = zeroStartOffset,
            zeroDomain = zeroDomain,
            belowSlice = belowSlice,
            unengagedStartOffset = unengagedStartOffset,
            unengagedDomain = unengagedDomain,
        )
    }

    private suspend fun hydrateLiveEntriesById(ids: List<String>): Map<String, CatalogEntryItem> {
        if (ids.isEmpty()) return emptyMap()
        val raw = ArrayList<EntryEntity>(ids.size)
        for (chunk in ids.distinct().chunked(CATALOG_SQL_BIND_CHUNK_SIZE)) {
            for (entry in dao.getEntriesByIds(chunk)) {
                if (entry.mergedIntoId.isNullOrBlank()) {
                    raw.add(entry)
                }
            }
        }
        return hydrateDomainEntriesFromDao(dao, raw).associateBy { it.id }
    }

    private suspend fun hydrateSingleById(entryId: String): CatalogEntryItem? {
        val raw =
            dao.getEntryById(entryId)?.takeIf { it.mergedIntoId.isNullOrBlank() } ?: return null
        return hydrateDomainEntriesFromDao(dao, listOf(raw)).singleOrNull()
    }

    private suspend fun resolvePlacement(
        raw: EntryEntity,
        ctx: BandedRankingContext,
        includeNeighbors: Boolean,
    ): EntryPlacementWithNeighbors {
        val domain = hydrateDomainEntriesFromDao(dao, listOf(raw)).single()
        val aboveIdx = ctx.bands.bandAbove.indexOfFirst { it.id == raw.id }
        if (aboveIdx >= 0) {
            val ranked = ctx.toRanked(domain, aboveIdx + 1)
            val neighbors =
                if (includeNeighbors) buildAboveNeighbors(ctx, aboveIdx, ranked) else emptyList()
            return EntryPlacementWithNeighbors(ranked, neighbors)
        }
        val belowIdx = ctx.bands.bandBelow.indexOfFirst { it.id == raw.id }
        if (belowIdx >= 0) {
            val rank = ctx.totalCount - ctx.bands.bandBelow.size + belowIdx + 1
            val ranked = ctx.toRanked(domain, rank)
            val neighbors =
                if (includeNeighbors) buildBelowNeighbors(ctx, belowIdx, ranked) else emptyList()
            return EntryPlacementWithNeighbors(ranked, neighbors)
        }
        val zeroPos = source.countZeroBandBefore(raw, ctx.nonZeroBandIds)
        val rank = ctx.bands.bandAbove.size + zeroPos + 1
        val ranked = ctx.toRanked(domain, rank)
        val neighbors = if (includeNeighbors) buildZeroNeighbors(ctx, raw, ranked) else emptyList()
        return EntryPlacementWithNeighbors(ranked, neighbors)
    }

    private suspend fun buildAboveNeighbors(
        ctx: BandedRankingContext,
        aboveIdx: Int,
        self: RankedCatalogEntry,
    ): List<RankedCatalogEntry> = buildList {
        if (aboveIdx > 0) {
            hydrateSingleById(ctx.bands.bandAbove[aboveIdx - 1].id)?.let {
                add(ctx.toRanked(it, aboveIdx))
            }
        }
        add(self)
        when {
            aboveIdx + 1 < ctx.bands.bandAbove.size ->
                hydrateSingleById(ctx.bands.bandAbove[aboveIdx + 1].id)?.let {
                    add(ctx.toRanked(it, aboveIdx + 2))
                }
            ctx.zeroBandTotalCount > 0 ->
                source
                    .fetchZeroBandSlice(
                        source.descriptor.defaultStatus,
                        emptySet(),
                        ctx.nonZeroBandIds,
                        0,
                        1,
                    )
                    .firstOrNull()
                    ?.let { nextRaw ->
                        val nextDomain = hydrateDomainEntriesFromDao(dao, listOf(nextRaw)).single()
                        add(ctx.toRanked(nextDomain, self.rank + 1))
                    }
            ctx.bands.bandBelow.isNotEmpty() ->
                hydrateSingleById(ctx.bands.bandBelow.first().id)?.let {
                    add(ctx.toRanked(it, self.rank + 1))
                }
        }
    }

    private suspend fun buildBelowNeighbors(
        ctx: BandedRankingContext,
        belowIdx: Int,
        self: RankedCatalogEntry,
    ): List<RankedCatalogEntry> = buildList {
        when {
            belowIdx > 0 ->
                hydrateSingleById(ctx.bands.bandBelow[belowIdx - 1].id)?.let {
                    add(ctx.toRanked(it, self.rank - 1))
                }
            ctx.zeroBandTotalCount > 0 ->
                source
                    .fetchZeroBandSlice(
                        source.descriptor.defaultStatus,
                        emptySet(),
                        ctx.nonZeroBandIds,
                        ctx.zeroBandTotalCount - 1,
                        1,
                    )
                    .firstOrNull()
                    ?.let { prevRaw ->
                        val prevDomain = hydrateDomainEntriesFromDao(dao, listOf(prevRaw)).single()
                        add(ctx.toRanked(prevDomain, self.rank - 1))
                    }
            ctx.bands.bandAbove.isNotEmpty() ->
                hydrateSingleById(ctx.bands.bandAbove.last().id)?.let {
                    add(ctx.toRanked(it, self.rank - 1))
                }
        }
        add(self)
        if (belowIdx + 1 < ctx.bands.bandBelow.size) {
            hydrateSingleById(ctx.bands.bandBelow[belowIdx + 1].id)?.let {
                add(ctx.toRanked(it, self.rank + 1))
            }
        }
    }

    private suspend fun buildZeroNeighbors(
        ctx: BandedRankingContext,
        raw: EntryEntity,
        self: RankedCatalogEntry,
    ): List<RankedCatalogEntry> = buildList {
        val prevRaw = source.findZeroBandNeighbor(raw, ctx.nonZeroBandIds, forward = false)
        if (prevRaw != null) {
            val prevDomain = hydrateDomainEntriesFromDao(dao, listOf(prevRaw)).single()
            add(ctx.toRanked(prevDomain, self.rank - 1))
        } else if (ctx.bands.bandAbove.isNotEmpty()) {
            hydrateSingleById(ctx.bands.bandAbove.last().id)?.let {
                add(ctx.toRanked(it, self.rank - 1))
            }
        }
        add(self)
        val nextRaw = source.findZeroBandNeighbor(raw, ctx.nonZeroBandIds, forward = true)
        if (nextRaw != null) {
            val nextDomain = hydrateDomainEntriesFromDao(dao, listOf(nextRaw)).single()
            add(ctx.toRanked(nextDomain, self.rank + 1))
        } else if (ctx.bands.bandBelow.isNotEmpty()) {
            hydrateSingleById(ctx.bands.bandBelow.first().id)?.let {
                add(ctx.toRanked(it, self.rank + 1))
            }
        }
    }

    private suspend fun resolveTargetScores(
        snapshot: ScopeOrderingsSnapshot,
        targetIds: Collection<String>,
    ): Map<String, EpRankingEngine.Score> =
        if (targetIds.isEmpty() || snapshot.orderings.isEmpty()) {
            emptyMap()
        } else {
            epScoreCache?.resolveScoresForTargets(
                snapshot = snapshot,
                targetIds = targetIds,
                dao = dao,
                persistToSqlite = true,
            ) ?: EpRankingEngine.inferScores(targetIds.toList(), snapshot.orderings)
        }
}

internal data class BandFilterCriteria(
    val tierFilter: Char?,
    val kindFilters: Set<EntryKind>,
    val allowedIds: Set<String>?,
    val isFiltered: Boolean,
)

internal fun rankBandEntries(
    ctx: BandedRankingContext,
    stubs: List<ComparedMemberStub>,
    criteria: BandFilterCriteria,
    filteredBase: Int,
    globalBase: Int,
): List<Pair<Int, String>> {
    val matched = stubs.mapIndexedNotNull { idx, stub ->
        val statusOk = criteria.allowedIds == null || stub.id in criteria.allowedIds
        if (statusOk && ctx.matchesStubFilters(stub, criteria.tierFilter, criteria.kindFilters)) {
            idx to stub
        } else {
            null
        }
    }
    return matched.mapIndexed { ordinalIdx, (globalIdx, stub) ->
        val rank = if (criteria.isFiltered) filteredBase + ordinalIdx else globalBase + globalIdx
        rank to stub.id
    }
}

internal fun takeRankedWindow(
    source: List<Pair<Int, String>>,
    startOffset: Int,
    remaining: Int,
): List<Pair<Int, String>> {
    if (remaining <= 0 || startOffset >= source.size) return emptyList()
    val takeCount = minOf(remaining, source.size - startOffset)
    return source.subList(startOffset, startOffset + takeCount)
}

internal fun buildFourBandResult(
    ctx: BandedRankingContext,
    hydratedCompared: Map<String, CatalogEntryItem>,
    isFiltered: Boolean,
    aboveSize: Int,
    unengagedBase: Int,
    slices: FourBandSlices,
): List<RankedCatalogEntry> {
    val totalOut =
        slices.aboveSlice.size +
            slices.zeroDomain.size +
            slices.belowSlice.size +
            slices.unengagedDomain.size
    val result = ArrayList<RankedCatalogEntry>(minOf(totalOut, MAX_SLICE_INIT_CAP))
    slices.aboveSlice.forEach { (rank, id) ->
        hydratedCompared[id]?.let { result.add(ctx.toRanked(it, rank)) }
    }
    val zeroRankBase =
        if (isFiltered) {
            aboveSize + slices.zeroStartOffset + 1
        } else {
            ctx.bands.bandAbove.size + slices.zeroStartOffset + 1
        }
    slices.zeroDomain.forEachIndexed { idx, entry ->
        result.add(ctx.toRanked(entry, zeroRankBase + idx))
    }
    slices.belowSlice.forEach { (rank, id) ->
        hydratedCompared[id]?.let { result.add(ctx.toRanked(it, rank)) }
    }
    slices.unengagedDomain.forEachIndexed { idx, entry ->
        result.add(
            RankedCatalogEntry(
                entry = entry,
                rank = unengagedBase + slices.unengagedStartOffset + idx + 1,
                mean = 0.0,
                variance = 1.0,
                scoreOutOfTen = 5.0,
                tier = null,
                isUnranked = true,
            )
        )
    }
    return result
}

internal fun buildZeroBandExclusions(ctx: BandedRankingContext, tierFilter: Char?): List<String> {
    if (tierFilter == null) return ctx.nonZeroBandIds
    val extra = ctx.bands.bandZeroCompared.filter { ctx.tierFor(it.id) != tierFilter }.map { it.id }
    return if (extra.isEmpty()) ctx.nonZeroBandIds else ctx.nonZeroBandIds + extra
}

internal fun buildColdScopeSnapshot(
    comparisons: List<com.grayvines.roche.data.local.ComparisonEntity>,
    redirects: MergeRedirectIndex,
): ScopeOrderingsSnapshot {
    if (comparisons.isEmpty()) return ScopeOrderingsSnapshot.EMPTY
    val orderings = decodeCanonicalOrderings(comparisons, redirects)
    if (orderings.isEmpty()) return ScopeOrderingsSnapshot.EMPTY
    val comparedIds = orderings.asSequence().flatten().flatten().distinct().toList()
    return ScopeOrderingsSnapshot(
        orderings = orderings,
        comparedIds = comparedIds,
        components = emptyList(),
        itemToComponent = emptyMap(),
    )
}

internal data class PageDisplayOverrides(
    val comparedJson: String?,
    val tierCounts: Map<Char, Int>,
    val kindCounts: List<Pair<EntryKind, Int>>,
)

internal suspend fun computeDisplayTierCounts(
    source: BandedSourceAdapter,
    ctx: BandedRankingContext,
    poolFilterStatus: ListStatusFilter?,
    statusNarrowsPool: Boolean,
    allowedCompared: Set<String>?,
    effectiveComparedJson: String?,
): Map<Char, Int> {
    if (poolFilterStatus == null) return emptyMap()
    if (!statusNarrowsPool || !ctx.hasTierComparisons) return ctx.tierCounts
    val counts = LinkedHashMap<Char, Int>()
    for (id in ctx.comparedScores.keys) {
        if (allowedCompared == null || id in allowedCompared) {
            ctx.tierFor(id)?.let { t -> counts[t] = (counts[t] ?: 0) + 1 }
        }
    }
    val defaultTier = ctx.defaultTier
    if (defaultTier != null && ctx.totalCount > ctx.comparedScores.size) {
        val uncomparedMatching =
            source.countZeroBand(
                status = poolFilterStatus,
                kindFilters = emptySet(),
                excludeIds = ctx.comparedScores.keys.toList(),
                comparedJsonOverride = effectiveComparedJson,
            )
        if (uncomparedMatching > 0) {
            counts[defaultTier] = (counts[defaultTier] ?: 0) + uncomparedMatching
        }
    }
    return counts
}

internal fun resolveEffectiveComparedJson(
    desc: BandedSourceDescriptor,
    ctx: BandedRankingContext,
    effectiveStatus: ListStatusFilter,
): String? =
    when {
        desc.comparedJson != null -> desc.comparedJson
        !desc.isPriorityScoped &&
            (effectiveStatus == ListStatusFilter.ENGAGED || effectiveStatus.includeNew) ->
            encodeOptionalSqlJsonArray(ctx.scopeComparedIds)
        else -> null
    }

internal fun buildCollectionPageResult(
    ctx: BandedRankingContext,
    desc: BandedSourceDescriptor,
    pageEntries: List<RankedCatalogEntry>,
    filteredTotal: Int,
    effectiveStatus: ListStatusFilter,
    overrides: PageDisplayOverrides,
    offset: Int,
): CatalogCollectionPageResult =
    CatalogCollectionPageResult(
        collectionId = ctx.collectionId,
        entries = pageEntries,
        totalCount = ctx.totalCount,
        allTotalCount = desc.allTotalCount,
        filteredTotalCount = filteredTotal,
        statusFilter = effectiveStatus,
        defaultStatusFilter = desc.defaultStatus,
        tierCounts = overrides.tierCounts,
        kindCounts = overrides.kindCounts,
        hasMore = offset + pageEntries.size < filteredTotal,
    )

internal data class FourBandSlices(
    val aboveSlice: List<Pair<Int, String>>,
    val zeroStartOffset: Int,
    val zeroDomain: List<CatalogEntryItem>,
    val belowSlice: List<Pair<Int, String>>,
    val unengagedStartOffset: Int,
    val unengagedDomain: List<CatalogEntryItem>,
)

internal suspend fun loadManualKindCounts(
    dao: RocheDao,
    collectionId: String,
    status: ListStatusFilter,
    comparedJson: String?,
): List<Pair<EntryKind, Int>> =
    coalesceKindCounts(dao.getColKindCountsByStatus(collectionId, status.wireValue, comparedJson))

internal fun coalesceKindCounts(rows: List<KindCountRow>): List<Pair<EntryKind, Int>> {
    val sums = LinkedHashMap<EntryKind, Int>(rows.size)
    for (row in rows) {
        if (row.count > 0) {
            val kind = EntryKind.fromWireValue(row.kind)
            sums[kind] = (sums[kind] ?: 0) + row.count
        }
    }
    return sums.entries
        .sortedWith(
            compareByDescending<Map.Entry<EntryKind, Int>> { it.value }.thenBy { it.key.wireValue }
        )
        .map { it.key to it.value }
}

internal fun encodeSqlStringJsonArray(values: List<String>): String =
    Json.encodeToString(ListSerializer(String.serializer()), values)

internal fun encodeOptionalSqlJsonArray(values: List<String>): String? =
    if (values.isEmpty()) null else encodeSqlStringJsonArray(values)

private const val MAX_SLICE_INIT_CAP = 256

internal data class RankCandidatePoolSnapshot(
    val memberIds: List<String>,
    val scores: Map<String, EpRankingEngine.Score>,
    val orderings: List<List<List<String>>>,
    val isPriorityScope: Boolean,
    val recentUncomparedIds: List<String>,
    val resolvedFocusId: String?,
    val familiaritySignals: Map<String, EpRankingEngine.EntryFamiliarity> = emptyMap(),
) {
    val memberIdSet: Set<String> = memberIds.toHashSet()
}

internal suspend fun resolveComparedPoolPlacement(
    dao: RocheDao,
    raw: EntryEntity,
    ctx: BandedRankingContext,
    isPriorityScoped: Boolean,
    includeNeighbors: Boolean,
): EntryPlacementWithNeighbors {
    val allComparedStubs = ctx.bands.bandAbove + ctx.bands.bandZeroCompared + ctx.bands.bandBelow
    val sortedStubs =
        sortItemsByScoreAndTitle(
            items = allComparedStubs,
            scores = ctx.comparedScores,
            idOf = ComparedMemberStub::id,
            titleOf = ComparedMemberStub::title,
        )
    val idx = sortedStubs.indexOfFirst { it.id == raw.id }.coerceAtLeast(0)
    val quantiles =
        if (!isPriorityScoped && ctx.comparedScores.isNotEmpty()) {
            EpRankingEngine.rescaleToQuantiles(ctx.comparedScores)
        } else {
            emptyMap()
        }
    val minMean = ctx.comparedScores.values.minOfOrNull { it.mean } ?: 0.0
    val maxMean = ctx.comparedScores.values.maxOfOrNull { it.mean } ?: 0.0

    fun toComparedRanked(entry: CatalogEntryItem, rank: Int): RankedCatalogEntry {
        val score = ctx.comparedScores[entry.id] ?: EpRankingEngine.Score()
        return RankedCatalogEntry(
            entry = entry,
            rank = rank,
            mean = score.mean,
            variance = score.variance,
            scoreOutOfTen = EpRankingEngine.displayScoreOutOfTen(score.mean, minMean, maxMean),
            tier = quantiles[entry.id]?.let(EpRankingEngine::tierLabel),
        )
    }

    if (!includeNeighbors || sortedStubs.size < 2) {
        val domain = hydrateDomainEntriesFromDao(dao, listOf(raw)).single()
        return EntryPlacementWithNeighbors(toComparedRanked(domain, idx + 1), emptyList())
    }
    val start = (idx - 1).coerceAtLeast(0)
    val end = (idx + 1).coerceAtMost(sortedStubs.lastIndex)
    val windowStubs = sortedStubs.subList(start, end + 1)
    val rawEntries =
        dao.getEntriesByIds(windowStubs.map { it.id }.distinct()).filter {
            it.mergedIntoId.isNullOrBlank()
        }
    val domainById = hydrateDomainEntriesFromDao(dao, rawEntries).associateBy { it.id }
    val neighbors = windowStubs.mapIndexedNotNull { offset, stub ->
        domainById[stub.id]?.let { entry -> toComparedRanked(entry, start + offset + 1) }
    }
    val self =
        neighbors.firstOrNull { it.entry.id == raw.id }
            ?: toComparedRanked(hydrateDomainEntriesFromDao(dao, listOf(raw)).single(), idx + 1)
    return EntryPlacementWithNeighbors(self, neighbors)
}

internal suspend fun loadBandedRankPoolSnapshot(
    dao: RocheDao,
    source: BandedSourceAdapter,
    epScoreCache: EpScoreCache?,
    resolvedFocusId: String?,
    excludedSamplePadding: Int,
    recentConsumedIds: List<String>,
): RankCandidatePoolSnapshot {
    val scope = source.loadScopeSnapshot(epScoreCache)
    val comparedMemberIds = source.loadComparedMemberStubs(scope.comparedIds).map { it.id }
    val comparedSet = comparedMemberIds.toHashSet()
    val targetScores =
        if (comparedMemberIds.isEmpty() || scope.orderings.isEmpty()) {
            emptyMap()
        } else {
            epScoreCache?.resolveScoresForTargets(
                snapshot = scope,
                targetIds = comparedMemberIds,
                dao = dao,
                persistToSqlite = true,
            ) ?: EpRankingEngine.inferScores(comparedMemberIds, scope.orderings)
        }
    val isPriorityScope = source.descriptor.isPriorityScoped
    val recentUncomparedIds =
        if (resolvedFocusId == null && !isPriorityScope && recentConsumedIds.isNotEmpty()) {
            source
                .filterRecentMemberIds(recentConsumedIds.filter { it !in comparedSet })
                .take(RECENT_UNCOMPARED_LIMIT)
        } else {
            emptyList()
        }
    val sampleLimit = LARGE_RANK_UNCOMPARED_SAMPLE_SIZE + excludedSamplePadding.coerceAtLeast(0)
    val sampleIds = source.sampleRandomEntries(sampleLimit).map { it.id }
    val familiarLimit =
        if (resolvedFocusId != null && comparedMemberIds.size >= EpRankingEngine.MAX_K_DEFAULT) {
            0
        } else {
            sampleLimit
        }
    val familiarResult =
        if (isPriorityScope) {
            null
        } else {
            source.loadTopFamiliarUncompared(comparedSet, familiarLimit, epScoreCache?.writeLock)
        }
    val finalMemberIds =
        collectBandedPoolMemberIds(
            source = source,
            comparedMemberIds = comparedMemberIds,
            recentUncomparedIds = recentUncomparedIds,
            topFamiliarIds = familiarResult?.first.orEmpty(),
            sampleIds = sampleIds,
            resolvedFocusId = resolvedFocusId,
        )
    val familiaritySignals =
        familiarResult?.let { readFamiliaritySignalsForMembers(dao, finalMemberIds, it.second) }
            ?: emptyMap()
    return RankCandidatePoolSnapshot(
        memberIds = finalMemberIds,
        scores = targetScores,
        orderings = scope.orderings,
        isPriorityScope = isPriorityScope,
        recentUncomparedIds = recentUncomparedIds,
        resolvedFocusId = resolvedFocusId,
        familiaritySignals = familiaritySignals,
    )
}

private suspend fun collectBandedPoolMemberIds(
    source: BandedSourceAdapter,
    comparedMemberIds: List<String>,
    recentUncomparedIds: List<String>,
    topFamiliarIds: List<String>,
    sampleIds: List<String>,
    resolvedFocusId: String?,
): List<String> {
    val capHint =
        comparedMemberIds.size + recentUncomparedIds.size + topFamiliarIds.size + sampleIds.size + 1
    val memberIds = LinkedHashSet<String>(capHint)
    memberIds.addAll(comparedMemberIds)
    memberIds.addAll(recentUncomparedIds)
    memberIds.addAll(topFamiliarIds)
    memberIds.addAll(sampleIds)
    if (
        resolvedFocusId != null &&
            resolvedFocusId !in memberIds &&
            source.containsFocusEntry(resolvedFocusId)
    ) {
        memberIds.add(resolvedFocusId)
    }
    return memberIds.toList()
}
