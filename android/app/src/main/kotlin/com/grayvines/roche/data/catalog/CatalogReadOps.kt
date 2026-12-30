package com.grayvines.roche.data.catalog

import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.WANT_SLUG_PREFIX
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_SLUG
import com.grayvines.roche.core.isLegacyWantCollectionId
import com.grayvines.roche.core.legacyWantSlugForCollectionId
import com.grayvines.roche.core.legacyWantSlugs
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.followMergedIdInDao
import com.grayvines.roche.data.local.isDynamic
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.ListStatusFilter
import com.grayvines.roche.ranking.EpRankingEngine
import com.grayvines.roche.ranking.RankClusterCandidate
import java.util.Locale
import kotlin.random.Random

internal const val DEFAULT_DIARY_PAGE_SIZE = 100
internal const val DEFAULT_ENTRY_DETAIL_LOGS_LIMIT = 50
internal const val RECENT_DIARY_PREVIEW_LIMIT = 12
private const val MAX_ISO_TS_BOUND = "\uFFFF"
private const val MIN_DIARY_YEAR = 1
private const val MAX_DIARY_YEAR = 9_998
private val CANONICAL_QUEUE_ALIASES: Set<String> = setOf("queue", "read", WANT_TO_READ_SLUG)
private val LEGACY_VERB_WANT_SUFFIXES: Set<String> =
    setOf("read", "queue", "watch", "listen", "play")

internal fun isCanonicalQueueAlias(raw: String): Boolean {
    val clean = raw.trim()
    if (clean.isEmpty()) return false
    if (clean == WANT_TO_READ_COLLECTION_ID || isLegacyWantCollectionId(clean)) return true
    val norm = clean.lowercase(Locale.ROOT).replace('-', '_')
    if (norm in CANONICAL_QUEUE_ALIASES) return true
    if (!norm.startsWith(WANT_SLUG_PREFIX)) return false
    val suffix = norm.removePrefix(WANT_SLUG_PREFIX)
    return norm in legacyWantSlugs() ||
        suffix in LEGACY_VERB_WANT_SUFFIXES ||
        suffix == "read_books" ||
        EntryKind.fromFlexibleAlias(suffix)?.takeIf { it != EntryKind.COLLECTION } != null
}

internal fun resolveImplicitWantKindFilter(idOrSlug: String): EntryKind? {
    val clean = idOrSlug.trim()
    if (clean.isEmpty() || clean == WANT_TO_READ_COLLECTION_ID) return null
    val slug =
        legacyWantSlugForCollectionId(clean) ?: clean.lowercase(Locale.ROOT).replace('-', '_')
    if (!slug.startsWith(WANT_SLUG_PREFIX)) return null
    val suffix = slug.removePrefix(WANT_SLUG_PREFIX)
    return when {
        suffix in LEGACY_VERB_WANT_SUFFIXES -> null
        suffix == "read_books" -> EntryKind.BOOK
        else -> EntryKind.fromFlexibleAlias(suffix)?.takeIf { it != EntryKind.COLLECTION }
    }
}

internal fun formatKindFilteredCollectionTitle(
    baseTitle: String,
    kindFilter: EntryKind?,
): String {
    if (kindFilter == null) return baseTitle
    val kindTitle = kindFilter.systemListTitle
    return if (baseTitle.equals(kindTitle, ignoreCase = true)) {
        baseTitle
    } else {
        "$baseTitle · $kindTitle"
    }
}

internal suspend fun resolveCollectionSpecInDao(
    dao: RocheDao,
    idOrSlug: String,
): CollectionSpecEntity? {
    val clean = idOrSlug.trim()
    if (clean.isEmpty()) return null
    val direct = dao.getCollectionSpecById(clean) ?: dao.getCollectionSpecBySlug(clean)
    if (direct != null) return direct
    if (isCanonicalQueueAlias(clean)) {
        return dao.getCollectionSpecById(WANT_TO_READ_COLLECTION_ID)
    }
    val normalizedSlug = EntryKind.fromFlexibleAlias(clean)?.systemListSlug
    return normalizedSlug?.let { dao.getCollectionSpecBySlug(it) }
}

internal suspend fun lookupSpecTitleInDao(dao: RocheDao, spec: CollectionSpecEntity): String =
    dao.getEntryById(spec.collectionId)?.title?.takeIf { it.isNotBlank() }
        ?: spec.slug
        ?: spec.collectionId

internal suspend fun loadDiaryPageInStoreDao(
    dao: RocheDao,
    status: ConsumptionStatus?,
    year: String?,
    kindFilter: DiaryKindFilter,
    limit: Int,
    offset: Int,
    tiers: GlobalTierIndex,
): DiaryPageResult = dao.executeInReadTransaction {
    loadDiaryPageFromDao(
        dao = dao,
        status = status,
        year = year,
        kindFilter = kindFilter,
        limit = limit.coerceAtLeast(1),
        offset = offset.coerceAtLeast(0),
        tiers = tiers,
    )
}

internal suspend fun loadDiaryLogSliceInStoreDao(
    dao: RocheDao,
    status: ConsumptionStatus?,
    year: String?,
    kindFilter: DiaryKindFilter,
    limit: Int,
    offset: Int,
    tiers: GlobalTierIndex,
): List<DiaryEntryItem> =
    loadDiaryLogSliceFromDao(
        dao = dao,
        status = status,
        year = year,
        kindFilter = kindFilter,
        limit = limit.coerceAtLeast(1),
        offset = offset.coerceAtLeast(0),
        tiers = tiers,
    )

internal suspend fun loadEntryDiaryLogsInDao(
    dao: RocheDao,
    entryId: String,
    limit: Int,
    offset: Int,
    resolveTiers: suspend () -> GlobalTierIndex,
): EntryDiaryLogsResult {
    val resolvedId = followMergedIdInDao(dao, entryId) ?: entryId.trim()
    if (resolvedId.isEmpty()) {
        return EntryDiaryLogsResult(entryId = resolvedId)
    }
    val tiers = resolveTiers()
    val safeLimit = limit.coerceAtLeast(1)
    val safeOffset = offset.coerceAtLeast(0)
    return dao.executeInReadTransaction {
        val totalCount = dao.countDiaryLogsForEntry(resolvedId)
        val rows = dao.getDiaryLogsForEntry(resolvedId, safeLimit, safeOffset)
        EntryDiaryLogsResult(
            entryId = resolvedId,
            logs = rows.map { toDiaryEntryItem(it, tiers) },
            totalCount = totalCount,
            hasMore = safeOffset + rows.size < totalCount,
        )
    }
}

internal suspend fun loadCollectionPageInStoreDao(
    dao: RocheDao,
    epScoreCache: EpScoreCache,
    collectionIdOrSlug: String,
    statusFilter: ListStatusFilter?,
    tierFilter: Char?,
    kindFilter: EntryKind?,
    kindFilters: Set<EntryKind>,
    limit: Int,
    offset: Int,
): CatalogCollectionPageResult {
    val spec =
        resolveCollectionSpecInDao(dao, collectionIdOrSlug)
            ?: return CatalogCollectionPageResult(collectionId = collectionIdOrSlug)
    return loadCollectionPageFromDao(
        dao = dao,
        spec = spec,
        epScoreCache = epScoreCache,
        statusFilter = statusFilter,
        tierFilter = tierFilter,
        kindFilter = kindFilter,
        kindFilters = kindFilters,
        limit = limit,
        offset = offset,
    )
}

internal suspend fun isEntryStarredInDao(dao: RocheDao, entryId: String): Boolean {
    val resolved = followMergedIdInDao(dao, entryId) ?: entryId.trim()
    return resolved.isNotEmpty() && dao.hasCollectionMembership(STARRED_COLLECTION_ID, resolved) > 0
}

internal suspend fun findWantCollectionsForEntryInDao(
    dao: RocheDao,
    entryId: String,
): List<String> {
    val resolved = followMergedIdInDao(dao, entryId) ?: entryId.trim()
    val memberCols =
        if (resolved.isEmpty()) {
            emptyList()
        } else {
            dao.getCollectionEntriesForEntry(resolved).map { it.collectionId }.distinct()
        }
    if (memberCols.isEmpty()) {
        return emptyList()
    }
    val specsById = dao.getAllCollectionSpecs().associateBy { it.collectionId }
    return memberCols.filter { colId ->
        colId == WANT_TO_READ_COLLECTION_ID ||
            CollectionRole.fromWireValue(specsById[colId]?.role) == CollectionRole.WANT
    }
}

internal suspend fun findMemberCollectionIdsInDao(dao: RocheDao, entryId: String): Set<String> {
    val resolved = followMergedIdInDao(dao, entryId) ?: entryId.trim()
    return if (resolved.isEmpty()) {
        emptySet()
    } else {
        dao.getCollectionEntriesForEntry(resolved).mapTo(HashSet()) { it.collectionId }
    }
}

internal suspend fun resolveProvisionalFocusRankInStoreDao(
    dao: RocheDao,
    epScoreCache: EpScoreCache,
    collectionIdOrSlug: String,
    focusEntryId: String,
    kindFilter: EntryKind? = null,
): ProvisionalFocusRank? =
    resolveEntrySettlementInStoreDao(
            dao = dao,
            epScoreCache = epScoreCache,
            entryId = focusEntryId,
            preferredCollectionIdOrSlug = collectionIdOrSlug,
            includeNeighbors = false,
            kindFilter = kindFilter,
        )
        ?.takeIf { it.isCompared }
        ?.let {
            ProvisionalFocusRank(
                rank = it.rank,
                totalCount = it.totalCount,
                tier = it.tier,
                comparedCount = it.comparedCount,
                isCompared = it.isCompared,
            )
        }

internal suspend fun loadRankCandidatePoolSnapshotInStoreDao(
    dao: RocheDao,
    epScoreCache: EpScoreCache,
    collectionIdOrSlug: String,
    focusEntryId: String?,
    excludedSamplePadding: Int,
    kindFilter: EntryKind? = null,
): RankCandidatePoolSnapshot? =
    resolveCollectionSpecInDao(dao, collectionIdOrSlug)?.let { spec ->
        loadRankCandidatePoolSnapshot(
            dao = dao,
            spec = spec,
            epScoreCache = epScoreCache,
            focusEntryId = focusEntryId,
            excludedSamplePadding = excludedSamplePadding,
            kindFilter = kindFilter,
        )
    }

internal suspend fun selectNextRankClusterInStoreDao(
    dao: RocheDao,
    epScoreCache: EpScoreCache,
    collectionIdOrSlug: String,
    query: RankClusterQuery,
    random: Random,
): RankClusterSelection {
    val spec =
        resolveCollectionSpecInDao(dao, collectionIdOrSlug)
            ?: return RankClusterSelection(emptyList(), null)
    return selectNextRankClusterFromDao(
        dao = dao,
        spec = spec,
        epScoreCache = epScoreCache,
        query = query,
        random = random,
    )
}

internal suspend fun resolveCollectionRankMetaInDao(
    dao: RocheDao,
    epScoreCache: EpScoreCache,
    collectionIdOrSlug: String,
    includeMemberCount: Boolean,
    kindFilter: EntryKind? = null,
): CollectionRankMeta? =
    resolveCollectionSpecInDao(dao, collectionIdOrSlug)?.let { spec ->
        val role = CollectionRole.fromWireValue(spec.role)
        val isPriorityScoped =
            role == CollectionRole.WANT || spec.collectionId == UP_NEXT_COLLECTION_ID
        val isMixedKindManualList =
            !spec.isDynamic &&
                !isPriorityScoped &&
                isMixedKindManualCollection(dao, spec, epScoreCache)
        val memberCount =
            if (includeMemberCount) {
                resolveCollectionMemberCount(dao, spec, epScoreCache, kindFilter)
            } else {
                0
            }
        CollectionRankMeta(
            collectionId = spec.collectionId,
            slug = spec.slug ?: spec.collectionId,
            title = lookupSpecTitleInDao(dao, spec),
            scopeCollectionId = spec.collectionId.takeIf { isPriorityScoped },
            memberCount = memberCount,
            isMixedKindManualList = isMixedKindManualList,
        )
    }

internal suspend fun resolveEntryKindInDao(dao: RocheDao, entryId: String): EntryKind? {
    val resolved = followMergedIdInDao(dao, entryId) ?: entryId.trim()
    return dao.getEntryById(resolved)?.let { EntryKind.fromWireValue(it.kind) }
}

internal suspend fun resolveEntrySystemListSlugInDao(dao: RocheDao, entryId: String): String? {
    val resolved = followMergedIdInDao(dao, entryId) ?: entryId.trim()
    return dao.getEntryById(resolved)?.let { EntryKind.fromWireValue(it.kind).systemListSlug }
}

internal suspend fun resolveEntrySettlementInStoreDao(
    dao: RocheDao,
    epScoreCache: EpScoreCache,
    entryId: String,
    preferredCollectionIdOrSlug: String?,
    includeNeighbors: Boolean,
    kindFilter: EntryKind? = null,
): RankSettlementSummary? {
    val resolved = followMergedIdInDao(dao, entryId) ?: entryId
    val preferredSpec = preferredCollectionIdOrSlug?.let { resolveCollectionSpecInDao(dao, it) }
    val rawEntry = dao.getEntryById(resolved)
    val fallbackSpec = rawEntry?.let {
        dao.getCollectionSpecBySlug(EntryKind.fromWireValue(it.kind).systemListSlug)
    }
    val targetSpec = preferredSpec ?: fallbackSpec
    return targetSpec?.let { spec ->
        val specTitle =
            formatKindFilteredCollectionTitle(lookupSpecTitleInDao(dao, spec), kindFilter)
        resolveEntrySettlementFromDao(
            dao = dao,
            entryId = resolved,
            targetSpec = spec,
            specTitle = specTitle,
            epScoreCache = epScoreCache,
            includeNeighbors = includeNeighbors,
            kindFilter = kindFilter,
        )
    }
}

internal fun resolveDiaryYearBounds(year: String?): Pair<String, String> {
    val yr = year?.trim()?.toIntOrNull()?.takeIf { it in MIN_DIARY_YEAR..MAX_DIARY_YEAR }
    return if (yr != null) {
        val next = yr + 1
        "${"%04d".format(Locale.US, yr)}-01-01" to "${"%04d".format(Locale.US, next)}-01-01"
    } else {
        "" to MAX_ISO_TS_BOUND
    }
}

internal fun CatalogEntryItem.toRankCandidate(
    score: EpRankingEngine.Score,
    selectionPriority: Int = 0,
): RankClusterCandidate =
    RankClusterCandidate(
        entryId = id,
        title = title,
        subtitle = subtitleLine,
        thumbnailUrl = thumbnailUrl,
        mean = score.mean,
        variance = score.variance,
        selectionPriority = selectionPriority,
        musicLaunchSnapshot =
            takeIf { kind == EntryKind.ALBUM || kind == EntryKind.SONG }?.toMusicLaunchSnapshot(),
        url = url,
        kind = kind,
        summary = summary?.trim()?.takeIf { it.isNotEmpty() },
    )

internal fun RankedCatalogEntry.toRankCandidate(selectionPriority: Int = 0): RankClusterCandidate =
    entry.toRankCandidate(
        score = EpRankingEngine.Score(mean = mean, variance = variance),
        selectionPriority = selectionPriority,
    )
