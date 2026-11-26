@file:Suppress("TooManyFunctions")

package com.grayvines.roche.data.catalog

import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.data.local.CatalogEntryDao
import com.grayvines.roche.data.local.CollectionDao
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.KindCountRow
import com.grayvines.roche.data.local.MergeRedirectIndex
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ranking.EpRankingEngine
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

internal data class BandedSourceDescriptor(
    val collectionId: String,
    val totalCount: Int,
    val kindCounts: List<Pair<EntryKind, Int>>,
    val isPriorityScoped: Boolean,
)

internal interface BandedSourceAdapter {
    val descriptor: BandedSourceDescriptor

    suspend fun loadEpScores(
        mergeRedirects: MergeRedirectIndex,
        epScoreCache: EpScoreCache?,
    ): CachedEpScores

    suspend fun loadComparedRawEntries(candidateIds: Set<String>): List<EntryEntity>

    suspend fun containsEntry(raw: EntryEntity): Boolean

    suspend fun countZeroBand(kindFilters: Set<EntryKind>, excludeIds: List<String>): Int

    suspend fun fetchZeroBandSlice(
        kindFilters: Set<EntryKind>,
        excludeIds: List<String>,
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

    suspend fun loadRankExtraEntries(
        comparedIds: Set<String>,
        focusEntryId: String?,
        alreadyLoadedIds: Set<String>,
    ): List<EntryEntity>
}

internal class DynamicKindBandedSource(
    private val dao: RocheDao,
    collectionId: String,
    private val kind: EntryKind,
    private val totalCount: Int,
) : BandedSourceAdapter {
    override val descriptor: BandedSourceDescriptor =
        BandedSourceDescriptor(
            collectionId = collectionId,
            totalCount = totalCount,
            kindCounts = if (totalCount > 0) listOf(kind to totalCount) else emptyList(),
            isPriorityScoped = false,
        )

    override suspend fun loadEpScores(
        mergeRedirects: MergeRedirectIndex,
        epScoreCache: EpScoreCache?,
    ): CachedEpScores = resolveGlobalEpScores(dao, mergeRedirects, epScoreCache)

    override suspend fun loadComparedRawEntries(candidateIds: Set<String>): List<EntryEntity> {
        val comparedIds = loadComparedConsumedIds(candidateIds)
        return loadEntriesByIdsChunked(comparedIds).filter {
            it.mergedIntoId.isNullOrBlank() && it.kind == kind.wireValue
        }
    }

    override suspend fun containsEntry(raw: EntryEntity): Boolean =
        EntryKind.fromWireValue(raw.kind) == kind && dao.hasConsumedLogForEntry(raw.id)

    override suspend fun countZeroBand(kindFilters: Set<EntryKind>, excludeIds: List<String>): Int =
        if (kindFilters.isNotEmpty() && kind !in kindFilters) {
            0
        } else {
            (totalCount - excludeIds.size).coerceAtLeast(0)
        }

    override suspend fun fetchZeroBandSlice(
        kindFilters: Set<EntryKind>,
        excludeIds: List<String>,
        offset: Int,
        limit: Int,
    ): List<EntryEntity> {
        if (kindFilters.isNotEmpty() && kind !in kindFilters) return emptyList()
        return dao.getConsumedKindEntriesPage(
            kind = kind.wireValue,
            excludedJson = encodeOptionalSqlJsonArray(excludeIds),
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
            dao.getConsumedKindNext(kind.wireValue, raw.title, raw.id, excludedJson)
        } else {
            dao.getConsumedKindPrev(kind.wireValue, raw.title, raw.id, excludedJson)
        }
    }

    override suspend fun countZeroBandBefore(raw: EntryEntity, excludeIds: List<String>): Int =
        dao.countConsumedKindBefore(
            kind = kind.wireValue,
            title = raw.title,
            id = raw.id,
            excludedJson = encodeOptionalSqlJsonArray(excludeIds),
        )

    override suspend fun sampleRandomEntries(limit: Int): List<EntryEntity> =
        dao.getRandomConsumedKindEntries(kind.wireValue, limit)

    override suspend fun loadRankExtraEntries(
        comparedIds: Set<String>,
        focusEntryId: String?,
        alreadyLoadedIds: Set<String>,
    ): List<EntryEntity> {
        val kindCompared = loadComparedConsumedIds(comparedIds)
        val missingIds = LinkedHashSet<String>()
        for (id in kindCompared) {
            if (id !in alreadyLoadedIds) missingIds.add(id)
        }
        if (
            focusEntryId != null &&
                focusEntryId !in alreadyLoadedIds &&
                dao.hasConsumedLogForEntry(focusEntryId)
        ) {
            missingIds.add(focusEntryId)
        }
        return loadEntriesByIdsChunked(missingIds.toList()).filter {
            it.mergedIntoId.isNullOrBlank() && it.kind == kind.wireValue
        }
    }

    private suspend fun loadComparedConsumedIds(comparedIds: Set<String>): List<String> {
        if (comparedIds.isEmpty()) return emptyList()
        val result = ArrayList<String>()
        for (chunk in comparedIds.chunked(CATALOG_SQL_BIND_CHUNK_SIZE)) {
            for (row in dao.getConsumedEntryKindsByIds(chunk)) {
                if (row.kind == kind.wireValue) {
                    result.add(row.id)
                }
            }
        }
        return result
    }

    private suspend fun loadEntriesByIdsChunked(ids: List<String>): List<EntryEntity> {
        if (ids.isEmpty()) return emptyList()
        val result = ArrayList<EntryEntity>(ids.size)
        for (chunk in ids.chunked(CATALOG_SQL_BIND_CHUNK_SIZE)) {
            result.addAll(dao.getEntriesByIds(chunk))
        }
        return result
    }
}

internal class ManualCollectionBandedSource(
    private val dao: RocheDao,
    spec: CollectionSpecEntity,
    private val hasGenerator: Boolean,
    private val totalCount: Int,
    kindCounts: List<Pair<EntryKind, Int>>,
) : BandedSourceAdapter {
    private val collectionId: String = spec.collectionId
    private val isPriorityScoped: Boolean =
        CollectionRole.fromWireValue(spec.role) == CollectionRole.WANT ||
            spec.collectionId == UP_NEXT_COLLECTION_ID

    override val descriptor: BandedSourceDescriptor =
        BandedSourceDescriptor(
            collectionId = collectionId,
            totalCount = totalCount,
            kindCounts = kindCounts,
            isPriorityScoped = isPriorityScoped,
        )

    override suspend fun loadEpScores(
        mergeRedirects: MergeRedirectIndex,
        epScoreCache: EpScoreCache?,
    ): CachedEpScores =
        if (isPriorityScoped) {
            resolveScopedEpScores(dao, collectionId, mergeRedirects, epScoreCache)
        } else {
            resolveGlobalEpScores(dao, mergeRedirects, epScoreCache)
        }

    override suspend fun loadComparedRawEntries(candidateIds: Set<String>): List<EntryEntity> =
        loadMembersInChunked(candidateIds)

    override suspend fun containsEntry(raw: EntryEntity): Boolean {
        if (dao.hasCollectionMembership(collectionId, raw.id) <= 0) return false
        return !hasGenerator || dao.hasConsumedLogForEntry(raw.id)
    }

    override suspend fun countZeroBand(kindFilters: Set<EntryKind>, excludeIds: List<String>): Int {
        if (kindFilters.isEmpty()) {
            return (totalCount - excludeIds.size).coerceAtLeast(0)
        }
        return dao.countCollectionEntriesByKinds(
            collectionId = collectionId,
            consumedOnly = hasGenerator,
            kindsJson = encodeSqlStringJsonArray(kindFilters.map { it.wireValue }),
            excludedJson = encodeOptionalSqlJsonArray(excludeIds),
        )
    }

    override suspend fun fetchZeroBandSlice(
        kindFilters: Set<EntryKind>,
        excludeIds: List<String>,
        offset: Int,
        limit: Int,
    ): List<EntryEntity> {
        val kindsJson =
            if (kindFilters.isEmpty()) {
                null
            } else {
                encodeSqlStringJsonArray(kindFilters.map { it.wireValue })
            }
        return dao.getCollectionEntriesPage(
            collectionId = collectionId,
            consumedOnly = hasGenerator,
            kindsJson = kindsJson,
            excludedJson = encodeOptionalSqlJsonArray(excludeIds),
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
            dao.getCollectionEntryNext(collectionId, raw.title, raw.id, hasGenerator, excludedJson)
        } else {
            dao.getCollectionEntryPrev(collectionId, raw.title, raw.id, hasGenerator, excludedJson)
        }
    }

    override suspend fun countZeroBandBefore(raw: EntryEntity, excludeIds: List<String>): Int =
        dao.countCollectionEntriesBefore(
            collectionId = collectionId,
            title = raw.title,
            id = raw.id,
            consumedOnly = hasGenerator,
            excludedJson = encodeOptionalSqlJsonArray(excludeIds),
        )

    override suspend fun sampleRandomEntries(limit: Int): List<EntryEntity> =
        dao.getRandomCollectionEntries(collectionId, limit, consumedOnly = hasGenerator)

    override suspend fun loadRankExtraEntries(
        comparedIds: Set<String>,
        focusEntryId: String?,
        alreadyLoadedIds: Set<String>,
    ): List<EntryEntity> {
        val missingIds = LinkedHashSet<String>()
        for (id in comparedIds) {
            if (id !in alreadyLoadedIds) missingIds.add(id)
        }
        if (focusEntryId != null && focusEntryId !in alreadyLoadedIds) {
            missingIds.add(focusEntryId)
        }
        return loadMembersInChunked(missingIds)
    }

    private suspend fun loadMembersInChunked(candidateIds: Collection<String>): List<EntryEntity> {
        if (candidateIds.isEmpty()) return emptyList()
        val result = ArrayList<EntryEntity>()
        for (chunk in candidateIds.chunked(CATALOG_SQL_BIND_CHUNK_SIZE)) {
            result.addAll(
                dao.getCollectionMembersIn(collectionId, chunk, consumedOnly = hasGenerator)
            )
        }
        return result
    }
}

@Suppress("DataClassContainsFunctions")
private data class BandedRankingContext(
    val collectionId: String,
    val totalCount: Int,
    val kindCounts: List<Pair<EntryKind, Int>>,
    val comparedScores: Map<String, EpRankingEngine.Score>,
    val bands: ComparedBands,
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

    fun matchesFilters(
        entry: CatalogEntryItem,
        tierFilter: Char?,
        kindFilters: Set<EntryKind>,
    ): Boolean {
        val kindOk = kindFilters.isEmpty() || entry.kind in kindFilters
        val tierOk = tierFilter == null || tierFor(entry.id) == tierFilter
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
    private val dao: CatalogEntryDao,
    private val source: BandedSourceAdapter,
    private val epScoreCache: EpScoreCache?,
) {
    suspend fun loadPage(
        tierFilter: Char?,
        kindFilters: Set<EntryKind>,
        limit: Int,
        offset: Int,
    ): CatalogCollectionPageResult {
        val ctx = buildContext()
        if (kindFilters.isNotEmpty() && ctx.kindCounts.none { it.first in kindFilters }) {
            return CatalogCollectionPageResult(
                collectionId = ctx.collectionId,
                entries = emptyList(),
                totalCount = ctx.totalCount,
                filteredTotalCount = 0,
                tierCounts = ctx.tierCounts,
                kindCounts = ctx.kindCounts,
                hasMore = false,
            )
        }
        if (tierFilter != null && tierFilter != ctx.defaultTier) {
            return buildTierOnlyPage(ctx, tierFilter, kindFilters, limit, offset)
        }
        return loadZeroBandPage(ctx, tierFilter, kindFilters, limit, offset)
    }

    suspend fun resolveSettlement(
        entryId: String,
        specTitle: String,
        includeNeighbors: Boolean,
    ): RankSettlementSummary? {
        val raw =
            dao.getEntryById(entryId)?.takeIf { it.mergedIntoId.isNullOrBlank() } ?: return null
        if (!source.containsEntry(raw)) return null
        val ctx = buildContext()
        val placement = resolvePlacement(raw, ctx, includeNeighbors)
        val entry = placement.ranked.entry
        return RankSettlementSummary(
            entryId = entryId,
            title = entry.title,
            collectionTitle = specTitle,
            rank = placement.ranked.rank,
            totalCount = ctx.totalCount,
            tier = placement.ranked.tier,
            subtitle = entry.subtitleLine,
            thumbnailUrl = entry.thumbnailUrl,
            neighbors = placement.neighbors,
        )
    }

    suspend fun loadRankCandidates(
        focusEntryId: String?,
        excludedOpponentIds: Set<String>,
    ): List<RankedCatalogEntry> {
        val mergeRedirects = MergeRedirectIndex.load(dao)
        val ep = source.loadEpScores(mergeRedirects, epScoreCache)
        val sampleLimit = LARGE_RANK_UNCOMPARED_SAMPLE_SIZE + excludedOpponentIds.size
        val sampleRaw = source.sampleRandomEntries(sampleLimit)
        val rawById = LinkedHashMap<String, EntryEntity>(sampleRaw.size + ep.scores.size + 1)
        for (row in sampleRaw) {
            if (row.id !in excludedOpponentIds) rawById[row.id] = row
        }
        val extraRows = source.loadRankExtraEntries(ep.scores.keys, focusEntryId, rawById.keys)
        for (row in extraRows) {
            rawById[row.id] = row
        }
        val domainEntries = hydrateDomainEntriesFromDao(dao, rawById.values.toList())
        return domainEntries.mapIndexed { idx, entry ->
            val score = ep.scores[entry.id] ?: EpRankingEngine.Score()
            RankedCatalogEntry(
                entry = entry,
                rank = idx + 1,
                mean = score.mean,
                variance = score.variance,
                scoreOutOfTen = 5.0,
                tier = null,
            )
        }
    }

    private suspend fun buildContext(): BandedRankingContext {
        val desc = source.descriptor
        val mergeRedirects = MergeRedirectIndex.load(dao)
        val ep = source.loadEpScores(mergeRedirects, epScoreCache)
        val comparedRaw = source.loadComparedRawEntries(ep.scores.keys)
        val comparedEntries = hydrateDomainEntriesFromDao(dao, comparedRaw)
        val comparedScores = comparedEntries.associate {
            it.id to (ep.scores[it.id] ?: EpRankingEngine.Score())
        }
        val uncomparedCount = (desc.totalCount - comparedEntries.size).coerceAtLeast(0)
        val bands = splitComparedBands(comparedEntries, comparedScores, uncomparedCount > 0)
        val orderedIds = ep.orderings.asSequence().flatten().flatten().toHashSet()
        val hasTierComparisons =
            !desc.isPriorityScoped && comparedEntries.any { it.id in orderedIds }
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
            comparedScores = comparedScores,
            bands = bands,
            quantiles = quantiles,
            hasTierComparisons = hasTierComparisons,
            minMean = minMean,
            maxMean = maxMean,
        )
    }

    private fun buildTierOnlyPage(
        ctx: BandedRankingContext,
        tierFilter: Char,
        kindFilters: Set<EntryKind>,
        limit: Int,
        offset: Int,
    ): CatalogCollectionPageResult {
        val matched =
            (ctx.bands.bandAbove + ctx.bands.bandZeroCompared + ctx.bands.bandBelow).filter { entry
                ->
                ctx.matchesFilters(entry, tierFilter, kindFilters)
            }
        val ranked = matched.mapIndexed { idx, entry -> ctx.toRanked(entry, idx + 1) }
        val slice =
            if (offset >= ranked.size) {
                emptyList()
            } else {
                ranked.subList(offset, offset + minOf(limit, ranked.size - offset))
            }
        return CatalogCollectionPageResult(
            collectionId = ctx.collectionId,
            entries = slice,
            totalCount = ctx.totalCount,
            filteredTotalCount = ranked.size,
            tierCounts = ctx.tierCounts,
            kindCounts = ctx.kindCounts,
            hasMore = offset + slice.size < ranked.size,
        )
    }

    private suspend fun loadZeroBandPage(
        ctx: BandedRankingContext,
        tierFilter: Char?,
        kindFilters: Set<EntryKind>,
        limit: Int,
        offset: Int,
    ): CatalogCollectionPageResult {
        val isFiltered = tierFilter != null || kindFilters.isNotEmpty()
        val aboveRanked =
            filterBandWithIndices(ctx, ctx.bands.bandAbove, tierFilter, kindFilters).mapIndexed {
                ordinalIdx,
                (globalIdx, entry) ->
                ctx.toRanked(entry, if (isFiltered) ordinalIdx + 1 else globalIdx + 1)
            }
        val excludeIds = buildZeroBandExclusions(ctx, tierFilter)
        val zeroTotal = source.countZeroBand(kindFilters, excludeIds)
        val belowBaseGlobal = ctx.totalCount - ctx.bands.bandBelow.size + 1
        val belowRanked =
            filterBandWithIndices(ctx, ctx.bands.bandBelow, tierFilter, kindFilters).mapIndexed {
                ordinalIdx,
                (globalIdx, entry) ->
                val rank =
                    if (isFiltered) {
                        aboveRanked.size + zeroTotal + ordinalIdx + 1
                    } else {
                        belowBaseGlobal + globalIdx
                    }
                ctx.toRanked(entry, rank)
            }
        val filteredTotal = aboveRanked.size + zeroTotal + belowRanked.size
        val pageEntries =
            assembleBandedSlice(
                ctx = ctx,
                kindFilters = kindFilters,
                isFiltered = isFiltered,
                aboveRanked = aboveRanked,
                belowRanked = belowRanked,
                excludeIds = excludeIds,
                zeroTotal = zeroTotal,
                limit = limit,
                offset = offset,
            )
        return CatalogCollectionPageResult(
            collectionId = ctx.collectionId,
            entries = pageEntries,
            totalCount = ctx.totalCount,
            filteredTotalCount = filteredTotal,
            tierCounts = ctx.tierCounts,
            kindCounts = ctx.kindCounts,
            hasMore = offset + pageEntries.size < filteredTotal,
        )
    }

    @Suppress("LongParameterList")
    private suspend fun assembleBandedSlice(
        ctx: BandedRankingContext,
        kindFilters: Set<EntryKind>,
        isFiltered: Boolean,
        aboveRanked: List<RankedCatalogEntry>,
        belowRanked: List<RankedCatalogEntry>,
        excludeIds: List<String>,
        zeroTotal: Int,
        limit: Int,
        offset: Int,
    ): List<RankedCatalogEntry> {
        val filteredTotal = aboveRanked.size + zeroTotal + belowRanked.size
        val initCap = minOf(limit, (filteredTotal - offset).coerceAtLeast(0), MAX_SLICE_INIT_CAP)
        val result = ArrayList<RankedCatalogEntry>(initCap)
        var cursor = offset
        var remaining = limit

        if (remaining > 0 && cursor < aboveRanked.size) {
            val takeCount = minOf(remaining, aboveRanked.size - cursor)
            result.addAll(aboveRanked.subList(cursor, cursor + takeCount))
            remaining -= takeCount
            cursor += takeCount
        }
        val zeroStartOffset = (cursor - aboveRanked.size).coerceAtLeast(0)
        if (remaining > 0 && zeroStartOffset < zeroTotal) {
            val zeroRaw =
                source.fetchZeroBandSlice(kindFilters, excludeIds, zeroStartOffset, remaining)
            val zeroDomain = hydrateDomainEntriesFromDao(dao, zeroRaw)
            val rankBase =
                if (isFiltered) {
                    aboveRanked.size + zeroStartOffset + 1
                } else {
                    ctx.bands.bandAbove.size + zeroStartOffset + 1
                }
            zeroDomain.forEachIndexed { idx, entry ->
                result.add(ctx.toRanked(entry, rankBase + idx))
            }
            remaining -= zeroDomain.size
            cursor += zeroDomain.size
        }
        val belowStartOffset = (cursor - aboveRanked.size - zeroTotal).coerceAtLeast(0)
        if (remaining > 0 && belowStartOffset < belowRanked.size) {
            val takeCount = minOf(remaining, belowRanked.size - belowStartOffset)
            result.addAll(belowRanked.subList(belowStartOffset, belowStartOffset + takeCount))
        }
        return result
    }

    private suspend fun resolvePlacement(
        raw: EntryEntity,
        ctx: BandedRankingContext,
        includeNeighbors: Boolean,
    ): EntryPlacementWithNeighbors {
        val aboveIdx = ctx.bands.bandAbove.indexOfFirst { it.id == raw.id }
        if (aboveIdx >= 0) {
            val ranked = ctx.toRanked(ctx.bands.bandAbove[aboveIdx], aboveIdx + 1)
            val neighbors =
                if (includeNeighbors) buildAboveNeighbors(ctx, aboveIdx, ranked) else emptyList()
            return EntryPlacementWithNeighbors(ranked, neighbors)
        }
        val belowIdx = ctx.bands.bandBelow.indexOfFirst { it.id == raw.id }
        if (belowIdx >= 0) {
            val rank = ctx.totalCount - ctx.bands.bandBelow.size + belowIdx + 1
            val ranked = ctx.toRanked(ctx.bands.bandBelow[belowIdx], rank)
            val neighbors =
                if (includeNeighbors) buildBelowNeighbors(ctx, belowIdx, ranked) else emptyList()
            return EntryPlacementWithNeighbors(ranked, neighbors)
        }
        val zeroPos = source.countZeroBandBefore(raw, ctx.nonZeroBandIds)
        val rank = ctx.bands.bandAbove.size + zeroPos + 1
        val domain = hydrateDomainEntriesFromDao(dao, listOf(raw)).single()
        val ranked = ctx.toRanked(domain, rank)
        val neighbors = if (includeNeighbors) buildZeroNeighbors(ctx, raw, ranked) else emptyList()
        return EntryPlacementWithNeighbors(ranked, neighbors)
    }

    private suspend fun buildAboveNeighbors(
        ctx: BandedRankingContext,
        aboveIdx: Int,
        self: RankedCatalogEntry,
    ): List<RankedCatalogEntry> = buildList {
        if (aboveIdx > 0) add(ctx.toRanked(ctx.bands.bandAbove[aboveIdx - 1], aboveIdx))
        add(self)
        when {
            aboveIdx + 1 < ctx.bands.bandAbove.size ->
                add(ctx.toRanked(ctx.bands.bandAbove[aboveIdx + 1], aboveIdx + 2))
            ctx.zeroBandTotalCount > 0 ->
                source
                    .fetchZeroBandSlice(emptySet(), ctx.nonZeroBandIds, 0, 1)
                    .firstOrNull()
                    ?.let { nextRaw ->
                        val nextDomain = hydrateDomainEntriesFromDao(dao, listOf(nextRaw)).single()
                        add(ctx.toRanked(nextDomain, self.rank + 1))
                    }
            ctx.bands.bandBelow.isNotEmpty() ->
                add(ctx.toRanked(ctx.bands.bandBelow.first(), self.rank + 1))
        }
    }

    private suspend fun buildBelowNeighbors(
        ctx: BandedRankingContext,
        belowIdx: Int,
        self: RankedCatalogEntry,
    ): List<RankedCatalogEntry> = buildList {
        when {
            belowIdx > 0 -> add(ctx.toRanked(ctx.bands.bandBelow[belowIdx - 1], self.rank - 1))
            ctx.zeroBandTotalCount > 0 ->
                source
                    .fetchZeroBandSlice(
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
                add(ctx.toRanked(ctx.bands.bandAbove.last(), self.rank - 1))
        }
        add(self)
        if (belowIdx + 1 < ctx.bands.bandBelow.size) {
            add(ctx.toRanked(ctx.bands.bandBelow[belowIdx + 1], self.rank + 1))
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
            add(ctx.toRanked(ctx.bands.bandAbove.last(), self.rank - 1))
        }
        add(self)
        val nextRaw = source.findZeroBandNeighbor(raw, ctx.nonZeroBandIds, forward = true)
        if (nextRaw != null) {
            val nextDomain = hydrateDomainEntriesFromDao(dao, listOf(nextRaw)).single()
            add(ctx.toRanked(nextDomain, self.rank + 1))
        } else if (ctx.bands.bandBelow.isNotEmpty()) {
            add(ctx.toRanked(ctx.bands.bandBelow.first(), self.rank + 1))
        }
    }

    private fun filterBandWithIndices(
        ctx: BandedRankingContext,
        entries: List<CatalogEntryItem>,
        tierFilter: Char?,
        kindFilters: Set<EntryKind>,
    ): List<Pair<Int, CatalogEntryItem>> = entries.mapIndexedNotNull { idx, entry ->
        if (ctx.matchesFilters(entry, tierFilter, kindFilters)) idx to entry else null
    }

    private fun buildZeroBandExclusions(
        ctx: BandedRankingContext,
        tierFilter: Char?,
    ): List<String> {
        if (tierFilter == null) return ctx.nonZeroBandIds
        val extra =
            ctx.bands.bandZeroCompared.filter { ctx.tierFor(it.id) != tierFilter }.map { it.id }
        return if (extra.isEmpty()) ctx.nonZeroBandIds else ctx.nonZeroBandIds + extra
    }
}

internal suspend fun loadManualKindCounts(
    dao: CollectionDao,
    collectionId: String,
    hasGenerator: Boolean,
): List<Pair<EntryKind, Int>> =
    coalesceKindCounts(dao.getCollectionKindCounts(collectionId, consumedOnly = hasGenerator))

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
