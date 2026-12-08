@file:Suppress("TooManyFunctions")

package com.grayvines.roche.data.catalog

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
import com.grayvines.roche.ranking.EpRankingEngine
import com.grayvines.roche.ranking.RankClusterCandidate
import java.util.Locale
import kotlin.random.Random

internal const val DEFAULT_COLLECTION_PAGE_SIZE = 100
internal const val SMALL_COLLECTION_IN_MEMORY_LIMIT = 500
internal const val LARGE_RANK_UNCOMPARED_SAMPLE_SIZE = 64

@Suppress("LongParameterList")
internal suspend fun loadCollectionPageFromDao(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    epScoreCache: EpScoreCache?,
    tierFilter: Char? = null,
    kindFilter: EntryKind? = null,
    kindFilters: Set<EntryKind> = emptySet(),
    limit: Int = DEFAULT_COLLECTION_PAGE_SIZE,
    offset: Int = 0,
): CatalogCollectionPageResult {
    val safeLimit = limit.coerceAtLeast(1)
    val safeOffset = offset.coerceAtLeast(0)
    val effectiveKinds = kindFilters.ifEmpty { kindFilter?.let(::setOf) ?: emptySet() }
    val largeSource = if (isWantQueueCollection(spec)) null else resolveLargeBandedSource(dao, spec)
    return largeSource?.let { source ->
        BandedRankingEngine(dao, source, epScoreCache)
            .loadPage(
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
            tierFilter = tierFilter,
            kindFilters = effectiveKinds,
            limit = safeLimit,
            offset = safeOffset,
        )
}

private suspend fun resolveLargeBandedSource(
    dao: RocheDao,
    spec: CollectionSpecEntity,
): BandedSourceAdapter? {
    val simpleKind = if (spec.isDynamic) parseSimpleConsumedKindRule(spec.ruleJson) else null
    return when {
        simpleKind != null -> {
            val totalCount = dao.countConsumedEntriesForKind(simpleKind.wireValue)
            if (totalCount > SMALL_COLLECTION_IN_MEMORY_LIMIT) {
                DynamicKindBandedSource(dao, spec.collectionId, simpleKind, totalCount)
            } else {
                null
            }
        }
        !spec.isDynamic -> {
            val hasGenerator =
                isGeneratorEligible(spec) && dao.getCollectionGenerator(spec.collectionId) != null
            val kindCounts = loadManualKindCounts(dao, spec.collectionId, hasGenerator)
            val totalCount = kindCounts.sumOf { it.second }
            if (totalCount > SMALL_COLLECTION_IN_MEMORY_LIMIT) {
                ManualCollectionBandedSource(dao, spec, hasGenerator, totalCount, kindCounts)
            } else {
                null
            }
        }
        else -> {
            null
        }
    }
}

@Suppress("LongParameterList")
private suspend fun loadSmallCollectionPage(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    epScoreCache: EpScoreCache?,
    tierFilter: Char?,
    kindFilters: Set<EntryKind>,
    limit: Int,
    offset: Int,
): CatalogCollectionPageResult {
    val isWantQueue = isWantQueueCollection(spec)
    val rankedByPriority = loadSmallCollectionRanked(dao, spec, epScoreCache)
    val allEntries =
        if (isWantQueue) {
            rankedByPriority.sortedWith(WANT_ADDED_AT_DESC_COMPARATOR)
        } else {
            rankedByPriority
        }
    val tierCounts = computeRankedTierCounts(allEntries)
    val kindCounts = computeRankedKindCounts(allEntries)
    val isFiltered = tierFilter != null || kindFilters.isNotEmpty()
    val filtered =
        if (!isFiltered) {
            allEntries
        } else {
            val matched = allEntries.filter { item ->
                (tierFilter == null || item.tier == tierFilter) &&
                    (kindFilters.isEmpty() || item.entry.kind in kindFilters)
            }
            if (isWantQueue) {
                matched
            } else {
                matched.mapIndexed { idx, item -> item.copy(rank = idx + 1) }
            }
        }
    val page =
        if (offset >= filtered.size) {
            emptyList()
        } else {
            filtered.subList(offset, offset + minOf(limit, filtered.size - offset))
        }
    return CatalogCollectionPageResult(
        collectionId = spec.collectionId,
        entries = page,
        totalCount = allEntries.size,
        filteredTotalCount = filtered.size,
        tierCounts = tierCounts,
        kindCounts = kindCounts,
        hasMore = offset + page.size < filtered.size,
    )
}

internal suspend fun loadSmallCollectionRanked(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    epScoreCache: EpScoreCache?,
): List<RankedCatalogEntry> {
    val isPriorityScoped = isPriorityScopedCollection(spec)
    val hasGenerator =
        isGeneratorEligible(spec) && dao.getCollectionGenerator(spec.collectionId) != null
    val (memberEntries, addedAtByEntryId) = loadMembersWithAddedAt(dao, spec, hasGenerator)
    if (memberEntries.isEmpty()) return emptyList()
    val memberIds = memberEntries.map { it.id }
    val ep =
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
    return rankEntriesByOrderings(
        entries = memberEntries,
        isPriorityScoped = isPriorityScoped,
        orderings = ep.orderings,
        precomputedScores = ep.scores,
        addedAtByEntryId = addedAtByEntryId,
    )
}

private suspend fun loadMembersWithAddedAt(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    hasGenerator: Boolean,
): Pair<List<CatalogEntryItem>, Map<String, String>> {
    if (!spec.isDynamic) {
        val raw =
            dao.getActiveEntriesWithAddedAt(
                collectionId = spec.collectionId,
                consumedOnly = hasGenerator,
            )
        val addedAtByEntryId = raw.associate { it.entry.id to it.addedAt }
        return hydrateDomainEntriesFromDao(dao, raw.map { it.entry }) to addedAtByEntryId
    }
    val simpleKind = parseSimpleConsumedKindRule(spec.ruleJson)
    val entries =
        if (simpleKind != null) {
            hydrateDomainEntriesFromDao(
                dao,
                dao.getActiveConsumedEntriesByKind(simpleKind.wireValue),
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

@Suppress("LongParameterList")
internal suspend fun selectNextRankClusterFromDao(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    epScoreCache: EpScoreCache?,
    focusEntryId: String?,
    roundIndex: Int,
    forceRandomNext: Boolean,
    maxK: Int,
    excludedOpponentIds: Set<String>,
    random: Random,
    minConfusability: Double = EpRankingEngine.MIN_CONFUSABILITY,
    unrestrictedRandomSeed: Boolean = false,
): List<RankClusterCandidate> {
    val resolvedFocus = focusEntryId?.let { followMergedIdInDao(dao, it) ?: it }
    val largeSource = if (isWantQueueCollection(spec)) null else resolveLargeBandedSource(dao, spec)
    val candidates =
        largeSource?.let { source ->
            BandedRankingEngine(dao, source, epScoreCache)
                .loadRankCandidates(resolvedFocus, excludedOpponentIds)
        } ?: loadSmallCollectionRanked(dao, spec, epScoreCache)
    if (candidates.size < EpRankingEngine.MIN_K) return emptyList()
    return pickClusterCandidates(
        members = candidates,
        resolvedFocus = resolvedFocus,
        roundIndex = roundIndex,
        forceRandomNext = forceRandomNext,
        maxK = maxK,
        excludedOpponentIds = excludedOpponentIds,
        random = random,
        minConfusability = minConfusability,
        unrestrictedRandomSeed = unrestrictedRandomSeed,
    )
}

@Suppress("LongParameterList")
private fun pickClusterCandidates(
    members: List<RankedCatalogEntry>,
    resolvedFocus: String?,
    roundIndex: Int,
    forceRandomNext: Boolean,
    maxK: Int,
    excludedOpponentIds: Set<String>,
    random: Random,
    minConfusability: Double = EpRankingEngine.MIN_CONFUSABILITY,
    unrestrictedRandomSeed: Boolean = false,
): List<RankClusterCandidate> {
    val filteredMembers =
        if (excludedOpponentIds.isEmpty()) {
            members
        } else {
            val reduced = members.filter { ranked ->
                ranked.entry.id == resolvedFocus || ranked.entry.id !in excludedOpponentIds
            }
            if (reduced.size < EpRankingEngine.MIN_K) return emptyList()
            reduced
        }
    val memberIds = filteredMembers.map { it.entry.id }
    val scores = filteredMembers.associate { ranked ->
        ranked.entry.id to EpRankingEngine.Score(ranked.mean, ranked.variance)
    }
    val seedPool = resolvedFocus?.takeIf { it in scores }?.let(::listOf)
    val forceRandom =
        forceRandomNext ||
            seedPool == null &&
                roundIndex > 0 &&
                roundIndex % EpRankingEngine.RANDOM_SEED_EVERY == 0
    val selected =
        EpRankingEngine.selectClusterPrioritized(
            scores = scores,
            itemIds = memberIds,
            maxK = maxK,
            forceRandomSeed = forceRandom,
            seedPool = seedPool,
            random = random,
            minConfusability = minConfusability,
            unrestrictedRandomSeed = unrestrictedRandomSeed,
        )
    if (selected.orderedIds.size < EpRankingEngine.MIN_K) return emptyList()
    val priorityById = selected.priorityIds.withIndex().associate { (idx, id) -> id to idx }
    val byId = filteredMembers.associateBy { it.entry.id }
    return selected.orderedIds.mapIndexedNotNull { idx, id ->
        byId[id]?.toRankCandidate(selectionPriority = priorityById[id] ?: idx)
    }
}

internal suspend fun resolveCollectionMemberCount(
    dao: RocheDao,
    spec: CollectionSpecEntity,
): Int {
    if (!spec.isDynamic) {
        val hasGen =
            isGeneratorEligible(spec) && dao.getCollectionGenerator(spec.collectionId) != null
        return dao.countManualCollectionMembers(spec.collectionId, consumedOnly = hasGen)
    }
    val simpleKind = parseSimpleConsumedKindRule(spec.ruleJson)
    if (simpleKind != null) {
        return dao.countConsumedEntriesForKind(simpleKind.wireValue)
    }
    return loadCustomDynamicEntries(dao, spec).size
}

@Suppress("LongParameterList")
internal suspend fun resolveEntrySettlementFromDao(
    dao: RocheDao,
    entryId: String,
    targetSpec: CollectionSpecEntity,
    specTitle: String,
    epScoreCache: EpScoreCache?,
    includeNeighbors: Boolean = true,
): RankSettlementSummary? {
    val largeSource = resolveLargeBandedSource(dao, targetSpec)
    if (largeSource != null) {
        return BandedRankingEngine(dao, largeSource, epScoreCache)
            .resolveSettlement(
                entryId = entryId,
                specTitle = specTitle,
                includeNeighbors = includeNeighbors,
            )
    }
    return resolveSmallListSettlement(
        dao = dao,
        entryId = entryId,
        targetSpec = targetSpec,
        specTitle = specTitle,
        epScoreCache = epScoreCache,
        includeNeighbors = includeNeighbors,
    )
}

@Suppress("LongParameterList")
private suspend fun resolveSmallListSettlement(
    dao: RocheDao,
    entryId: String,
    targetSpec: CollectionSpecEntity,
    specTitle: String,
    epScoreCache: EpScoreCache?,
    includeNeighbors: Boolean,
): RankSettlementSummary? {
    val rankedList = loadSmallCollectionRanked(dao, targetSpec, epScoreCache)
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
        totalCount = rankedList.size,
        tier = match.tier,
        scoreOutOfTen = match.scoreOutOfTen,
        subtitle = match.entry.subtitleLine,
        thumbnailUrl = match.entry.thumbnailUrl,
        neighbors = neighbors,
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

@Suppress("LongParameterList")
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
    val previousEntryTitle =
        previousEntryId
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { prevId ->
                val resolvedPrev = followMergedIdInDao(dao, prevId) ?: prevId
                dao.getEntryById(resolvedPrev)?.title
            }
    return CatalogEntryDetailResult(
        entry = entry,
        appearances = appearances,
        matchingArtistId = matchingArtistId,
        artistLibraryAlbums = artistLibraryAlbums,
        isStarred = isStarred,
        isInWantQueue = isInWantQueue,
        previousEntryTitle = previousEntryTitle,
    )
}

@Suppress("LongParameterList")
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
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.title }
        )

@Suppress("LongParameterList")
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
            val isMember = spec.collectionId in memberColIds
            val hasGen =
                isGeneratorEligible(spec) && dao.getCollectionGenerator(spec.collectionId) != null
            isMember && (!hasGen || ConsumptionStatus.CONSUMED in statuses)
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
        ) ?: return null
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
    val consumedIds = loadConsumedIdsChunked(dao, hydrated.map { it.id })
    return hydrated
        .sortedWith(
            compareByDescending<CatalogEntryItem> { it.releaseYear ?: Int.MIN_VALUE }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.title }
        )
        .map { album ->
            val tier =
                if (album.id in consumedIds) {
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
    val consumedIds = loadConsumedIdsChunked(dao, domainEntries.map { it.id })
    val tierById =
        domainEntries
            .mapNotNull { entry ->
                if (entry.id in consumedIds) {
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
            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.title }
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

internal suspend fun resolveGlobalEpScores(
    dao: RocheDao,
    mergeRedirects: MergeRedirectIndex,
    epScoreCache: EpScoreCache?,
    persistToSqlite: Boolean = true,
): CachedEpScores =
    epScoreCache?.resolveGlobalFromDao(dao, mergeRedirects, persistToSqlite)
        ?: computeEpScoresCold(dao.getGlobalComparisons(), mergeRedirects)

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
