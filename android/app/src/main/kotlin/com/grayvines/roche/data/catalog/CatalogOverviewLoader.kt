package com.grayvines.roche.data.catalog

import com.grayvines.roche.core.SORT_TITLE_COMPARATOR
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.local.CatalogEntryDao
import com.grayvines.roche.data.local.CollectionAggregateRow
import com.grayvines.roche.data.local.CollectionGeneratorEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryThumbnailRow
import com.grayvines.roche.data.local.MergeRedirectIndex
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.isDynamic
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryIdentifierDto
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.ListStatusFilter
import com.grayvines.roche.ranking.EpRankingEngine

internal const val OVERVIEW_PREVIEW_THUMBNAIL_LIMIT = 4
internal const val HOME_WANT_TO_READ_PREVIEW_LIMIT = 10
internal const val ACTIVE_STARTED_OVERVIEW_LIMIT = 100
internal const val CATALOG_SQL_BIND_CHUNK_SIZE = 450

private class KindFallbackThumbsCache(private val dao: RocheDao) {
    private var engagedByKind: Map<EntryKind, List<EntryThumbnailRow>>? = null
    private var consumedByKind: Map<EntryKind, List<EntryThumbnailRow>>? = null

    suspend fun getForKind(kind: EntryKind, useEngaged: Boolean): List<EntryThumbnailRow> {
        val map =
            if (useEngaged) {
                engagedByKind
                    ?: groupThumbRowsByKind(
                            dao.getAllKindsEngagedThumbs(OVERVIEW_FALLBACK_THUMBNAIL_LIMIT_PER_KIND)
                        )
                        .also { engagedByKind = it }
            } else {
                consumedByKind
                    ?: groupThumbRowsByKind(
                            dao.getAllKindsConsumedThumbs(
                                OVERVIEW_FALLBACK_THUMBNAIL_LIMIT_PER_KIND
                            )
                        )
                        .also { consumedByKind = it }
            }
        return map[kind].orEmpty()
    }

    private fun groupThumbRowsByKind(
        rows: List<EntryThumbnailRow>
    ): Map<EntryKind, List<EntryThumbnailRow>> {
        val grouped = HashMap<EntryKind, MutableList<EntryThumbnailRow>>()
        for (row in rows) {
            grouped.getOrPut(EntryKind.fromWireValue(row.kind)) { ArrayList() }.add(row)
        }
        return grouped
    }
}

private data class OverviewLoadContext(
    val dao: RocheDao,
    val specs: List<CollectionSpecEntity>,
    val titlesByEntryId: Map<String, String>,
    val generatorsByCollection: Map<String, CollectionGeneratorEntity>,
    val mergeRedirects: MergeRedirectIndex,
    val globalEp: CachedEpScores,
    val globalComparedJson: String?,
    val consumedCountByKind: Map<EntryKind, Int>,
    val engagedCountByKind: Map<EntryKind, Int>,
    val comparedByKind: Map<EntryKind, List<String>>,
    val manualAggregatesByColId: Map<String, CollectionAggregateRow>,
    val epScoreCache: EpScoreCache?,
    val kindFallbackThumbs: KindFallbackThumbsCache = KindFallbackThumbsCache(dao),
)

private data class OverviewSpecBucketResult(
    val lists: List<CatalogListSummary>,
    val wantQueues: List<CatalogListSummary>,
    val activeWantScopeIds: Set<String>,
)

/**
 * Builds the lightweight [CatalogSnapshot] directly from indexed SQL aggregate queries and cached
 * EP scores, without loading full `entries`, `entry_identifiers`, `collection_entries`, or
 * `consumption_log` tables into memory.
 */
internal suspend fun loadCatalogOverviewSnapshot(
    dao: RocheDao,
    epScoreCache: EpScoreCache? = null,
): CatalogSnapshot {
    val ctx = loadOverviewContext(dao, epScoreCache)
    val globalTiers =
        computeGlobalTierIndex(
            consumedCountByKind = ctx.engagedCountByKind,
            comparedConsumedByKind = ctx.comparedByKind,
            globalScores = ctx.globalEp.scores,
            globalOrderings = ctx.globalEp.orderings,
        )
    val buckets = buildOverviewSummaries(ctx)
    epScoreCache?.evictUnusedScopes(buckets.activeWantScopeIds)

    val activeStartedEntries =
        dao.getActiveStartedEntries(limit = ACTIVE_STARTED_OVERVIEW_LIMIT).map {
            toDiaryEntryItem(it, globalTiers)
        }
    val totalDiaryCount = dao.countDiaryLogsNonSong()
    val diaryConsumedCount =
        ctx.consumedCountByKind.entries.sumOf { (kind, count) ->
            if (kind.isDiaryVisibleKind) count else 0
        }
    val starredEntryIds = dao.getAllStarredEntryIds().toHashSet()
    val wantEntryIds = dao.getAllWantEntryIds().toHashSet()
    val wantToReadEntryIds = dao.getActiveCollectionEntryIds(WANT_TO_READ_COLLECTION_ID).toHashSet()
    val wantToReadPreview = loadWantToReadHomePreview(ctx, wantToReadEntryIds)
    val generatorStates = buildOverviewGeneratorStates(ctx)

    return CatalogSnapshot(
        lists = sortListSummaries(buckets.lists),
        wantQueues = sortWantSummaries(buckets.wantQueues),
        recentDiaryEntries = emptyList(),
        activeStartedEntries = activeStartedEntries,
        totalDiaryCount = totalDiaryCount,
        consumedCount = diaryConsumedCount,
        globalTiers = globalTiers,
        generators = generatorStates,
        comparisonCount = dao.countComparisons(),
        wantToReadPreview = wantToReadPreview,
        wantToReadEntryIds = wantToReadEntryIds,
        starredEntryIds = starredEntryIds,
        wantEntryIds = wantEntryIds,
    )
}

private suspend fun loadOverviewContext(
    dao: RocheDao,
    epScoreCache: EpScoreCache?,
): OverviewLoadContext {
    val specs = dao.getAllCollectionSpecs()
    val generators = dao.getAllCollectionGenerators()
    val mergeRedirects = MergeRedirectIndex.load(dao)
    val specIds = specs.map { it.collectionId }.distinct()
    val titlesByEntryId = loadTitlesByIdsChunked(dao, specIds)
    val globalEp =
        epScoreCache?.resolveGlobalFromDao(dao, mergeRedirects, persistToSqlite = false)
            ?: computeEpScoresCold(dao.getGlobalComparisons(), mergeRedirects)
    val globalComparedJson = encodeOptionalSqlJsonArray(globalEp.scores.keys.toList())
    val consumedCountByKind = buildMap {
        for (row in dao.getConsumedEntryCountsByKind()) {
            val kind = EntryKind.fromWireValue(row.kind)
            put(kind, (this[kind] ?: 0) + row.count)
        }
    }
    val engagedCountByKind = buildMap {
        for (row in dao.getEngagedEntryCountsByKind(globalComparedJson)) {
            val kind = EntryKind.fromWireValue(row.kind)
            put(kind, (this[kind] ?: 0) + row.count)
        }
    }
    val comparedByKind = loadComparedEntriesByKind(dao, globalEp.scores.keys)
    val manualAggregates = dao.getManualCollectionAggregates().associateBy { it.collectionId }
    return OverviewLoadContext(
        dao = dao,
        specs = specs,
        titlesByEntryId = titlesByEntryId,
        generatorsByCollection = generators.associateBy { it.collectionId },
        mergeRedirects = mergeRedirects,
        globalEp = globalEp,
        globalComparedJson = globalComparedJson,
        consumedCountByKind = consumedCountByKind,
        engagedCountByKind = engagedCountByKind,
        comparedByKind = comparedByKind,
        manualAggregatesByColId = manualAggregates,
        epScoreCache = epScoreCache,
    )
}

internal suspend fun loadTitlesByIdsChunked(
    dao: RocheDao,
    ids: List<String>,
): Map<String, String> {
    if (ids.isEmpty()) return emptyMap()
    val titles = HashMap<String, String>(ids.size)
    for (chunk in ids.chunked(CATALOG_SQL_BIND_CHUNK_SIZE)) {
        for (row in dao.getEntryTitlesByIds(chunk)) {
            titles[row.id] = row.title
        }
    }
    return titles
}

internal suspend fun loadComparedEntriesByKind(
    dao: RocheDao,
    comparedIds: Set<String>,
): Map<EntryKind, List<String>> {
    if (comparedIds.isEmpty()) return emptyMap()
    val byKind = HashMap<EntryKind, MutableList<String>>()
    for (chunk in comparedIds.chunked(CATALOG_SQL_BIND_CHUNK_SIZE)) {
        for (row in dao.getActiveEntryKindsByIds(chunk)) {
            val kind = EntryKind.fromWireValue(row.kind)
            byKind.getOrPut(kind) { ArrayList() }.add(row.id)
        }
    }
    return byKind
}

private suspend fun buildOverviewSummaries(ctx: OverviewLoadContext): OverviewSpecBucketResult {
    val listSummaries = ArrayList<CatalogListSummary>()
    val wantSummaries = ArrayList<CatalogListSummary>()
    val activeWantScopeIds = hashSetOf(UP_NEXT_COLLECTION_ID)
    val positiveThumbsById = loadPositiveComparedThumbnails(ctx.dao, ctx.globalEp.scores)

    for (spec in ctx.specs) {
        val rawRole = CollectionRole.fromWireValue(spec.role)
        val role = if (spec.collectionId == STARRED_COLLECTION_ID) CollectionRole.LIST else rawRole
        if (role == CollectionRole.FEED || role == CollectionRole.TAG) continue
        val isWant = role == CollectionRole.WANT
        if (isWant) activeWantScopeIds.add(spec.collectionId)
        val effectiveGen =
            ctx.generatorsByCollection[spec.collectionId]?.takeIf { isGeneratorEligible(spec) }
        val summary =
            buildSingleOverviewSummary(
                ctx = ctx,
                spec = spec,
                role = role,
                isWant = isWant,
                genEntity = effectiveGen,
                positiveThumbsById = positiveThumbsById,
            )
        collectSummaryBucket(
            spec = spec,
            role = role,
            isWant = isWant,
            hasEntries = summary.entryCount > 0,
            summary = summary,
            wantSummaries = wantSummaries,
            listSummaries = listSummaries,
        )
    }
    return OverviewSpecBucketResult(listSummaries, wantSummaries, activeWantScopeIds)
}

private suspend fun loadPositiveComparedThumbnails(
    dao: RocheDao,
    globalScores: Map<String, EpRankingEngine.Score>,
): Map<String, EntryThumbnailRow> {
    val positiveIds =
        globalScores.entries
            .asSequence()
            .filter { it.value.mean > EpRankingEngine.MEAN_TIE_EPSILON }
            .map { it.key }
            .toList()
    if (positiveIds.isEmpty()) return emptyMap()
    val result = HashMap<String, EntryThumbnailRow>(positiveIds.size)
    for (chunk in positiveIds.chunked(CATALOG_SQL_BIND_CHUNK_SIZE)) {
        for (row in dao.getEntryThumbnailsByIds(chunk)) {
            if (!row.thumbnailUrl.isNullOrBlank()) {
                result[row.id] = row
            }
        }
    }
    return result
}

private suspend fun buildSingleOverviewSummary(
    ctx: OverviewLoadContext,
    spec: CollectionSpecEntity,
    role: CollectionRole,
    isWant: Boolean,
    genEntity: CollectionGeneratorEntity?,
    positiveThumbsById: Map<String, EntryThumbnailRow>,
): CatalogListSummary {
    val specTitle = resolveSpecTitle(spec, ctx.titlesByEntryId)
    if (!spec.isDynamic) {
        return buildManualOverviewSummary(ctx, spec, specTitle, role, isWant, genEntity)
    }
    val simpleAllKind = parseSimpleAllKindRule(spec.ruleJson)
    if (simpleAllKind != null) {
        return buildSimpleKindSummary(
            ctx = ctx,
            spec = spec,
            specTitle = specTitle,
            role = role,
            isWant = isWant,
            kind = simpleAllKind,
            useEngaged = true,
            positiveThumbsById = positiveThumbsById,
        )
    }
    val simpleConsumedKind = parseSimpleConsumedKindRule(spec.ruleJson)
    if (simpleConsumedKind != null) {
        return buildSimpleKindSummary(
            ctx = ctx,
            spec = spec,
            specTitle = specTitle,
            role = role,
            isWant = isWant,
            kind = simpleConsumedKind,
            useEngaged = false,
            positiveThumbsById = positiveThumbsById,
        )
    }
    return buildCustomDynamicSummary(ctx, spec, specTitle, role, isWant)
}

private suspend fun buildManualOverviewSummary(
    ctx: OverviewLoadContext,
    spec: CollectionSpecEntity,
    specTitle: String,
    role: CollectionRole,
    isWant: Boolean,
    genEntity: CollectionGeneratorEntity?,
): CatalogListSummary {
    val hasGenerator = genEntity != null
    val agg = ctx.manualAggregatesByColId[spec.collectionId]
    val poolTotal = agg?.totalCount ?: 0
    val poolCompleted =
        ((agg?.consumedCount ?: 0) + (agg?.abandonedCount ?: 0)).coerceAtMost(poolTotal)
    val entryCount =
        if (hasGenerator) {
            ctx.dao.countColMembersByStatus(
                collectionId = spec.collectionId,
                statusMode = ListStatusFilter.ENGAGED.wireValue,
                comparedJson = ctx.globalComparedJson,
            )
        } else {
            poolTotal
        }
    val previews =
        if (!isWant && entryCount > 0) {
            loadManualPreviewThumbnails(ctx, spec.collectionId, hasGenerator)
        } else {
            emptyList()
        }
    return CatalogListSummary(
        collectionId = spec.collectionId,
        slug = spec.slug ?: spec.collectionId,
        title = specTitle,
        isDynamic = false,
        role = role,
        entryCount = entryCount,
        isPriorityScoped = isWant,
        hasGenerator = hasGenerator,
        generatorEnabled = genEntity?.enabled == true,
        poolCompletedCount = poolCompleted,
        poolTotalCount = poolTotal,
        poolRemainingCount = (poolTotal - poolCompleted).coerceAtLeast(0),
        previewThumbnails = previews,
    )
}

private suspend fun buildSimpleKindSummary(
    ctx: OverviewLoadContext,
    spec: CollectionSpecEntity,
    specTitle: String,
    role: CollectionRole,
    isWant: Boolean,
    kind: EntryKind,
    useEngaged: Boolean,
    positiveThumbsById: Map<String, EntryThumbnailRow>,
): CatalogListSummary {
    val count =
        if (useEngaged) ctx.engagedCountByKind[kind] ?: 0 else ctx.consumedCountByKind[kind] ?: 0
    val previews =
        if (count > 0) {
            loadDynamicPreviewThumbnails(ctx, kind, positiveThumbsById, useEngaged)
        } else {
            emptyList()
        }
    return CatalogListSummary(
        collectionId = spec.collectionId,
        slug = spec.slug ?: spec.collectionId,
        title = specTitle,
        isDynamic = true,
        role = role,
        entryCount = count,
        isPriorityScoped = isWant,
        singleRuleKind = kind,
        previewThumbnails = previews,
    )
}

private suspend fun loadDynamicPreviewThumbnails(
    ctx: OverviewLoadContext,
    kind: EntryKind,
    positiveThumbsById: Map<String, EntryThumbnailRow>,
    useEngaged: Boolean,
): List<CatalogThumbnailPreview> {
    val chosen = ArrayList<CatalogThumbnailPreview>(OVERVIEW_PREVIEW_THUMBNAIL_LIMIT)
    val chosenIds = HashSet<String>(OVERVIEW_PREVIEW_THUMBNAIL_LIMIT)
    val candidateComparedIds =
        if (useEngaged) {
            ctx.comparedByKind[kind].orEmpty()
        } else {
            val ids = ctx.comparedByKind[kind].orEmpty()
            val consumedSet = loadConsumedIdsChunked(ctx.dao, ids)
            ids.filter { it in consumedSet }
        }
    val topRows =
        candidateComparedIds
            .asSequence()
            .mapNotNull { positiveThumbsById[it] }
            .sortedByDescending { ctx.globalEp.scores[it.id]?.mean ?: 0.0 }
            .take(OVERVIEW_PREVIEW_THUMBNAIL_LIMIT)
    appendUniquePreviewThumbnails(topRows, chosenIds, chosen)
    if (chosen.size < OVERVIEW_PREVIEW_THUMBNAIL_LIMIT) {
        val fallbackRows = ctx.kindFallbackThumbs.getForKind(kind, useEngaged)
        appendUniquePreviewThumbnails(fallbackRows.asSequence(), chosenIds, chosen)
    }
    return chosen
}

private fun appendUniquePreviewThumbnails(
    rows: Sequence<EntryThumbnailRow>,
    chosenIds: MutableSet<String>,
    out: MutableList<CatalogThumbnailPreview>,
) {
    val remaining = (OVERVIEW_PREVIEW_THUMBNAIL_LIMIT - out.size).coerceAtLeast(0)
    if (remaining == 0) return
    rows
        .filter { !it.thumbnailUrl.isNullOrBlank() && chosenIds.add(it.id) }
        .take(remaining)
        .forEach { row ->
            out.add(
                CatalogThumbnailPreview(
                    thumbnailUrl = row.thumbnailUrl.orEmpty(),
                    kind = EntryKind.fromWireValue(row.kind),
                )
            )
        }
}

private suspend fun loadManualPreviewThumbnails(
    ctx: OverviewLoadContext,
    collectionId: String,
    hasGenerator: Boolean,
): List<CatalogThumbnailPreview> {
    val rows =
        if (hasGenerator) {
            ctx.dao.getColEngagedThumbs(
                collectionId = collectionId,
                limit = OVERVIEW_PREVIEW_THUMBNAIL_LIMIT,
            )
        } else {
            ctx.dao.getCollectionThumbPreviews(
                collectionId = collectionId,
                limit = OVERVIEW_PREVIEW_THUMBNAIL_LIMIT,
                consumedOnly = false,
            )
        }
    return rows.mapNotNull { row ->
        row.thumbnailUrl
            ?.takeIf { it.isNotBlank() }
            ?.let { thumb ->
                CatalogThumbnailPreview(thumb, EntryKind.fromWireValue(row.kind))
            }
    }
}

private suspend fun buildCustomDynamicSummary(
    ctx: OverviewLoadContext,
    spec: CollectionSpecEntity,
    specTitle: String,
    role: CollectionRole,
    isWant: Boolean,
): CatalogListSummary {
    val members = loadCustomDynamicEntries(ctx.dao, spec)
    val ranked =
        rankEntriesByOrderings(
            entries = members,
            isPriorityScoped = isWant,
            orderings = ctx.globalEp.orderings,
            precomputedScores = ctx.globalEp.scores,
        )
    val previews =
        ranked
            .asSequence()
            .mapNotNull { item ->
                item.entry.thumbnailUrl
                    ?.takeIf { it.isNotBlank() }
                    ?.let { thumb ->
                        CatalogThumbnailPreview(thumb, item.entry.kind)
                    }
            }
            .take(OVERVIEW_PREVIEW_THUMBNAIL_LIMIT)
            .toList()
    return CatalogListSummary(
        collectionId = spec.collectionId,
        slug = spec.slug ?: spec.collectionId,
        title = specTitle,
        isDynamic = true,
        role = role,
        entryCount = ranked.size,
        isPriorityScoped = isWant,
        singleRuleKind = parseSingleKindFromRuleJson(spec.ruleJson),
        previewThumbnails = previews,
    )
}

private suspend fun loadWantToReadHomePreview(
    ctx: OverviewLoadContext,
    wantToReadEntryIds: Set<String>,
): List<RankedCatalogEntry> {
    if (wantToReadEntryIds.isEmpty()) return emptyList()
    val rawRows =
        ctx.dao.getEntriesPageByAddedAt(
            collectionId = WANT_TO_READ_COLLECTION_ID,
            limit = HOME_WANT_TO_READ_PREVIEW_LIMIT,
            offset = 0,
        )
    if (rawRows.isEmpty()) return emptyList()
    val addedAtByEntryId = rawRows.associate { it.entry.id to it.addedAt }
    val domainEntries = hydrateDomainEntriesFromDao(ctx.dao, rawRows.map { it.entry })
    val localEp =
        resolveScopedEpScores(
            ctx.dao,
            WANT_TO_READ_COLLECTION_ID,
            ctx.mergeRedirects,
            ctx.epScoreCache,
            persistToSqlite = false,
        )
    val rankedById =
        rankEntriesByOrderings(
                entries = domainEntries,
                isPriorityScoped = true,
                orderings = localEp.orderings,
                precomputedScores = localEp.scores,
                addedAtByEntryId = addedAtByEntryId,
            )
            .associateBy { it.entry.id }
    return rawRows.mapNotNull { row -> rankedById[row.entry.id] }
}

private suspend fun buildOverviewGeneratorStates(
    ctx: OverviewLoadContext
): List<CollectionGeneratorState> {
    val eligibleSpecs =
        ctx.specs
            .filter { spec ->
                isGeneratorEligible(spec) && spec.collectionId in ctx.generatorsByCollection
            }
            .sortedWith(
                compareBy(SORT_TITLE_COMPARATOR) { resolveSpecTitle(it, ctx.titlesByEntryId) }
            )
    if (eligibleSpecs.isEmpty()) return emptyList()
    return eligibleSpecs.map { spec ->
        val specTitle = resolveSpecTitle(spec, ctx.titlesByEntryId)
        val gen = checkNotNull(ctx.generatorsByCollection[spec.collectionId])
        val agg = ctx.manualAggregatesByColId[spec.collectionId]
        val totalCount = agg?.totalCount ?: 0
        val consumedCount = agg?.consumedCount ?: 0
        val abandonedCount = agg?.abandonedCount ?: 0
        val completedCount = consumedCount + abandonedCount
        val remainingCount = (totalCount - completedCount).coerceAtLeast(0)
        val drawSnapshot =
            loadActiveDrawSnapshot(
                dao = ctx.dao,
                spec = spec,
                specTitle = specTitle,
                gen = gen,
                mergeRedirects = ctx.mergeRedirects,
                drawNumber = (completedCount + 1).coerceAtLeast(1),
                totalCount = totalCount,
                remainingCount = remainingCount,
            )
        CollectionGeneratorState(
            collectionId = spec.collectionId,
            collectionSlug = spec.slug ?: spec.collectionId,
            collectionTitle = specTitle,
            enabled = gen.enabled,
            currentDraw = drawSnapshot,
            consumedCount = consumedCount,
            abandonedCount = abandonedCount,
            totalCount = totalCount,
        )
    }
}

internal suspend fun loadActiveDrawSnapshot(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    specTitle: String,
    gen: CollectionGeneratorEntity,
    mergeRedirects: MergeRedirectIndex,
    drawNumber: Int,
    totalCount: Int,
    remainingCount: Int,
): CollectionDrawSnapshot? {
    if (!gen.enabled) return null
    val rawEntryId = gen.currentEntryId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val entryId = mergeRedirects.resolve(rawEntryId)
    if (dao.countTerminalLogsForEntry(entryId) > 0) return null
    val raw: EntryEntity =
        dao.getEntryById(entryId)?.takeIf { it.mergedIntoId.isNullOrBlank() } ?: return null
    val idents = dao.getIdentifiersForEntry(raw.id).map { EntryIdentifierDto(it.scheme, it.value) }
    val domain = raw.toCatalogEntryItem(idents)
    return toCollectionDrawSnapshot(
        spec = spec,
        specTitle = specTitle,
        entry = domain,
        raw = raw,
        drawNumber = drawNumber,
        totalCount = totalCount,
        remainingCount = remainingCount,
    )
}

internal fun parseSimpleConsumedKindRule(rawJson: String?): EntryKind? {
    val rule = parseDynamicCollectionRule(rawJson) ?: return null
    val isSimple =
        !rule.kind.isNullOrBlank() &&
            rule.kinds.isEmpty() &&
            rule.consumed == true &&
            rule.status.isNullOrBlank() &&
            rule.releaseYear == null &&
            rule.creator.isNullOrBlank() &&
            rule.creatorContains.isNullOrBlank()
    return if (isSimple) EntryKind.fromWireValueOrNull(rule.kind) else null
}

internal suspend fun hydrateDomainEntriesFromDao(
    dao: CatalogEntryDao,
    rawEntries: List<EntryEntity>,
): List<CatalogEntryItem> {
    if (rawEntries.isEmpty()) return emptyList()
    val ids = rawEntries.map { it.id }
    val identsByEntryId = HashMap<String, MutableList<EntryIdentifierDto>>(ids.size)
    for (chunk in ids.chunked(CATALOG_SQL_BIND_CHUNK_SIZE)) {
        for (ident in dao.getIdentifiersForEntries(chunk)) {
            identsByEntryId
                .getOrPut(ident.entryId) { ArrayList() }
                .add(EntryIdentifierDto(ident.scheme, ident.value))
        }
    }
    return rawEntries.map { raw -> raw.toCatalogEntryItem(identsByEntryId[raw.id].orEmpty()) }
}

internal suspend fun resolveScopedEpScores(
    dao: RocheDao,
    collectionId: String,
    mergeRedirects: MergeRedirectIndex,
    epScoreCache: EpScoreCache?,
    persistToSqlite: Boolean = true,
): CachedEpScores =
    epScoreCache?.resolveLocalFromDao(dao, collectionId, mergeRedirects, persistToSqlite)
        ?: computeEpScoresCold(
            loadScopedComparisons(dao, collectionId, mergeRedirects),
            mergeRedirects,
        )

internal suspend fun loadCustomDynamicEntries(
    dao: RocheDao,
    spec: CollectionSpecEntity,
): List<CatalogEntryItem> {
    val rule = parseDynamicCollectionRule(spec.ruleJson) ?: return emptyList()
    val targetKinds = extractRuleTargetKinds(rule) ?: return emptyList()
    val candidates =
        if (targetKinds.isNotEmpty()) {
            targetKinds.flatMap { dao.getActiveEntriesByKind(it.wireValue) }
        } else {
            dao.getAllEntries().filter { it.mergedIntoId.isNullOrBlank() }
        }
    if (candidates.isEmpty()) return emptyList()
    val candidateIds = candidates.map { it.id }
    val needsAllStatuses = !rule.status.isNullOrBlank()
    val statusesByEntryId =
        if (needsAllStatuses) loadStatusesByEntryIds(dao, candidateIds) else emptyMap()
    val consumedIds =
        if (needsAllStatuses) emptySet() else loadConsumedIdsChunked(dao, candidateIds)
    val matchedRaw =
        candidates
            .filter { raw ->
                val statuses =
                    if (needsAllStatuses) {
                        statusesByEntryId[raw.id].orEmpty()
                    } else if (raw.id in consumedIds) {
                        setOf(ConsumptionStatus.CONSUMED)
                    } else {
                        emptySet()
                    }
                matchesDynamicCollectionRule(
                    rule = rule,
                    kind = EntryKind.fromWireValue(raw.kind),
                    creators = com.grayvines.roche.core.decodeCreatorsJson(raw.creatorsJson),
                    releaseYear = raw.releaseYear,
                    statuses = statuses,
                )
            }
            .sortedWith(
                compareBy<EntryEntity, String>(SORT_TITLE_COMPARATOR) {
                        stripInlineMathDelimiters(it.title)
                    }
                    .thenBy { it.id }
            )
    return hydrateDomainEntriesFromDao(dao, matchedRaw)
}

private suspend fun loadStatusesByEntryIds(
    dao: RocheDao,
    entryIds: List<String>,
): Map<String, Set<ConsumptionStatus>> {
    if (entryIds.isEmpty()) return emptyMap()
    val map = HashMap<String, MutableSet<ConsumptionStatus>>(entryIds.size)
    for (chunk in entryIds.chunked(CATALOG_SQL_BIND_CHUNK_SIZE)) {
        for (row in dao.getEntryStatusesByIds(chunk)) {
            map.getOrPut(row.entryId) { HashSet() }.add(ConsumptionStatus.fromWireValue(row.status))
        }
    }
    return map
}

internal suspend fun loadConsumedIdsChunked(
    dao: RocheDao,
    entryIds: List<String>,
): Set<String> {
    if (entryIds.isEmpty()) return emptySet()
    val result = HashSet<String>()
    for (chunk in entryIds.chunked(CATALOG_SQL_BIND_CHUNK_SIZE)) {
        result.addAll(dao.getConsumedEntryIdsIn(chunk))
    }
    return result
}

private const val OVERVIEW_FALLBACK_THUMBNAIL_LIMIT_PER_KIND = OVERVIEW_PREVIEW_THUMBNAIL_LIMIT * 2
