package com.grayvines.roche.data.boards

import com.grayvines.roche.core.SCHEME_ARXIV
import com.grayvines.roche.core.SCHEME_HACKER_NEWS
import com.grayvines.roche.core.SORT_TITLE_COMPARATOR
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.canonicalizeUrlMatchKey
import com.grayvines.roche.core.canonicalizeUrlMatchKeysBatch
import com.grayvines.roche.core.extractArxivIdentifier
import com.grayvines.roche.core.extractHackerNewsItemId
import com.grayvines.roche.core.isUrlPlaceholderFeedTitle
import com.grayvines.roche.core.normalizeConsecutiveFailures
import com.grayvines.roche.core.youtubeThumbnailUrl
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.local.BoardItemStateEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.MergeRedirectIndex
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.BoardOrderMode
import com.grayvines.roche.model.FeedType

internal val BOARD_DEDUP_CONTAINER_KINDS =
    setOf("publication", "podcast", "channel", "collection", "artist")
private const val BOARD_DEDUP_CHUNK_SIZE = 450
private const val RANK_FEED_FINISHED = 0
private const val RANK_FINISHED = 1
private const val RANK_FEED_UNREAD = 2
private const val RANK_FEED_OTHER = 3
private const val RANK_OTHER = 4

internal fun entryDedupRank(inFeed: Boolean, isFinished: Boolean, isUnread: Boolean): Int =
    when {
        inFeed && isFinished -> RANK_FEED_FINISHED
        isFinished -> RANK_FINISHED
        inFeed && isUnread -> RANK_FEED_UNREAD
        inFeed -> RANK_FEED_OTHER
        else -> RANK_OTHER
    }

internal data class RawBoardTables(
    val boards: List<BoardEntity> = emptyList(),
    val boardItems: List<BoardItemEntity> = emptyList(),
    val boardItemStates: List<BoardItemStateEntity> = emptyList(),
)

internal data class ProjectedBoardsSnapshot(
    val boards: List<BoardSummary> = emptyList(),
    val boardItems: Map<String, List<BoardItemView>> = emptyMap(),
    val boardItemStates: Map<Pair<String, String>, BoardItemStateEntity> = emptyMap(),
)

internal data class BoardDedupKey(
    val adapterType: String,
    val url: String,
    val externalId: String,
    val urlMatchKey: String? = null,
)

private data class PreparedBoardDedupKeys(
    val matchKeys: List<String>,
    val arxivValues: List<String>,
    val urlValues: List<String>,
    val hnValues: List<String>,
    val matchKeyByUrl: Map<String, String?>,
    val arxivByUrl: Map<String, String?>,
    val canonUrlByUrl: Map<String, String>,
    val hnByExternalId: Map<String, String?>,
)

internal data class BoardLinkedFeedMeta(
    val feedId: String,
    val feedTitle: String,
    val feedThumbnailUrl: String? = null,
    val feedSiteUrl: String? = null,
    val feedUrl: String? = null,
    val feedType: FeedType? = null,
)

internal data class BoardDedupLookup(
    val entryIdByMatchKey: Map<String, String> = emptyMap(),
    val entryIdByUrl: Map<String, String> = emptyMap(),
    val entryIdByArxiv: Map<String, String> = emptyMap(),
    val entryIdByHn: Map<String, String> = emptyMap(),
    val inQueueEntryIds: Set<String> = emptySet(),
    val starredEntryIds: Set<String> = emptySet(),
    val finishedEntryIds: Set<String> = emptySet(),
    val feedByEntryId: Map<String, BoardLinkedFeedMeta> = emptyMap(),
    val thumbnailUrlByEntryId: Map<String, String?> = emptyMap(),
    val inboxStateByEntryId: Map<String, String> = emptyMap(),
    val readProgressByEntryId: Map<String, Double> = emptyMap(),
    val precomputedMatchKeyByUrl: Map<String, String?> = emptyMap(),
    val precomputedCanonUrlByUrl: Map<String, String> = emptyMap(),
    val precomputedArxivByUrl: Map<String, String?> = emptyMap(),
    val precomputedHnByExternalId: Map<String, String?> = emptyMap(),
)

private fun extractArxivIfCandidate(url: String): String? =
    if (url.contains("arxiv", ignoreCase = true)) extractArxivIdentifier(url) else null

internal fun BoardDedupLookup.resolveLinkedEntryId(
    adapterType: String,
    url: String,
    externalId: String,
    cachedUrlMatchKey: String? = null,
): String? {
    val candidates = ArrayList<String>()
    lookupMatchKeyCandidate(url, cachedUrlMatchKey)?.let(candidates::add)
    lookupArxivCandidate(url)?.let(candidates::add)
    lookupCanonUrlCandidate(url)?.let(candidates::add)
    lookupHnCandidate(adapterType, externalId)?.let(candidates::add)
    return when (candidates.size) {
        0 -> null
        1 -> candidates.first()
        else ->
            candidates.minWithOrNull(
                compareBy<String> {
                    entryDedupRank(
                        inFeed = it in feedByEntryId,
                        isFinished = it in finishedEntryIds,
                        isUnread = inboxStateByEntryId[it] == "unread",
                    )
                }
            )
    }
}

private fun BoardDedupLookup.lookupMatchKeyCandidate(
    url: String,
    cachedUrlMatchKey: String?,
): String? {
    if (entryIdByMatchKey.isEmpty()) return null
    val mk =
        cachedUrlMatchKey
            ?: if (url in precomputedMatchKeyByUrl) {
                precomputedMatchKeyByUrl[url]
            } else {
                canonicalizeUrlMatchKey(url)
            }
    return mk?.let(entryIdByMatchKey::get)
}

private fun BoardDedupLookup.lookupArxivCandidate(url: String): String? {
    if (entryIdByArxiv.isEmpty()) return null
    val aid =
        if (url in precomputedArxivByUrl) {
            precomputedArxivByUrl[url]
        } else {
            extractArxivIfCandidate(url)
        }
    return aid?.let(entryIdByArxiv::get)
}

private fun BoardDedupLookup.lookupCanonUrlCandidate(url: String): String? {
    if (entryIdByUrl.isEmpty()) return null
    val cu = precomputedCanonUrlByUrl[url] ?: canonicalizeSyncUrl(url)
    return cu.takeIf { it.isNotEmpty() }?.let(entryIdByUrl::get)
}

private fun BoardDedupLookup.lookupHnCandidate(adapterType: String, externalId: String): String? {
    if (adapterType != SCHEME_HACKER_NEWS || entryIdByHn.isEmpty()) return null
    val hn =
        if (externalId in precomputedHnByExternalId) {
            precomputedHnByExternalId[externalId]
        } else {
            extractHackerNewsItemId(externalId)
        }
    return hn?.let(entryIdByHn::get)
}

internal fun BoardDedupLookup.isDismissedInFeed(entryId: String?): Boolean {
    if (entryId == null) return false
    if (entryId !in feedByEntryId) return false
    if (entryId in finishedEntryIds) return false
    return inboxStateByEntryId[entryId] == "dismissed"
}

private data class ResolvedScopedEntries(
    val redirects: Map<String, String>,
    val kindById: Map<String, String>,
    val createdAtById: Map<String, String>,
    val thumbnailUrlById: Map<String, String?>,
)

private data class ScopedEntryStateMaps(
    val inboxStateByEntryId: Map<String, String>,
    val readProgressByEntryId: Map<String, Double>,
)

private data class IndexedScopedCandidates(
    val entryIdByUrl: Map<String, String>,
    val entryIdByArxiv: Map<String, String>,
    val entryIdByHn: Map<String, String>,
    val matchKeyCandidates: Map<String, List<String>>,
    val canonicalOwnerIds: Set<String>,
)

private fun indexScopedLookupCandidates(
    matchedIdents: List<EntryIdentifierEntity>,
    matchedByKeyEntries: List<EntryEntity>,
    scopedRedirects: MergeRedirectIndex,
    kindById: Map<String, String>,
): IndexedScopedCandidates {
    val entryIdByUrl = HashMap<String, String>()
    val entryIdByArxiv = HashMap<String, String>()
    val entryIdByHn = HashMap<String, String>()
    val matchKeyCandidates = HashMap<String, MutableList<String>>()
    val canonicalOwnerIds = HashSet<String>()

    for (ident in matchedIdents) {
        val owner = scopedRedirects.resolve(ident.entryId)
        val kind = kindById[owner]
        if (kind != null && kind !in BOARD_DEDUP_CONTAINER_KINDS) {
            canonicalOwnerIds.add(owner)
            when (ident.scheme) {
                "url" -> entryIdByUrl.putIfAbsent(ident.value, owner)
                SCHEME_ARXIV -> entryIdByArxiv.putIfAbsent(ident.value, owner)
                SCHEME_HACKER_NEWS -> entryIdByHn.putIfAbsent(ident.value, owner)
            }
        }
    }
    for (entry in matchedByKeyEntries) {
        val matchKey = entry.urlMatchKey ?: continue
        val owner = scopedRedirects.resolve(entry.id)
        val kind = kindById[owner]
        if (kind != null && kind !in BOARD_DEDUP_CONTAINER_KINDS) {
            canonicalOwnerIds.add(owner)
            val list = matchKeyCandidates.getOrPut(matchKey) { ArrayList() }
            if (owner !in list) list.add(owner)
        }
    }
    return IndexedScopedCandidates(
        entryIdByUrl = entryIdByUrl,
        entryIdByArxiv = entryIdByArxiv,
        entryIdByHn = entryIdByHn,
        matchKeyCandidates = matchKeyCandidates,
        canonicalOwnerIds = canonicalOwnerIds,
    )
}

/**
 * Loads deduplication links, feed ownership, reading progress, and library badges ONLY for the
 * provided active board [keys], using indexed `urlMatchKey` and PK `(scheme, value)` lookups
 * instead of scanning full catalog tables.
 */
internal suspend fun loadScopedBoardDedupLookup(
    dao: RocheDao,
    keys: List<BoardDedupKey>,
): BoardDedupLookup {
    if (keys.isEmpty()) return BoardDedupLookup()
    val prepared = prepareBoardDedupKeys(keys)
    val matchedIdents = queryScopedIdentifiers(dao, prepared)
    val matchedByKeyEntries = queryScopedMatchKeyEntries(dao, prepared.matchKeys)
    if (matchedIdents.isEmpty() && matchedByKeyEntries.isEmpty()) return BoardDedupLookup()

    val rawEntryIds = LinkedHashSet<String>(matchedIdents.size + matchedByKeyEntries.size)
    matchedIdents.mapTo(rawEntryIds) { it.entryId }
    matchedByKeyEntries.mapTo(rawEntryIds) { it.id }

    val resolved = resolveScopedEntryRedirects(dao, rawEntryIds)
    val scopedRedirects = MergeRedirectIndex(resolved.redirects)
    val indexed =
        indexScopedLookupCandidates(
            matchedIdents = matchedIdents,
            matchedByKeyEntries = matchedByKeyEntries,
            scopedRedirects = scopedRedirects,
            kindById = resolved.kindById,
        )
    if (indexed.canonicalOwnerIds.isEmpty()) return BoardDedupLookup()

    val allRedirects = scopedRedirects.mergedWith(MergeRedirectIndex.load(dao))
    val badgeQueryIds = collectBadgeQueryIds(rawEntryIds, indexed.canonicalOwnerIds, allRedirects)
    val inQueueIds = loadBadgeEntryIds(badgeQueryIds, allRedirects) { dao.getWantEntryIdsIn(it) }
    val starredIds = loadBadgeEntryIds(badgeQueryIds, allRedirects) { dao.getStarredEntryIdsIn(it) }
    val finishedIds =
        loadBadgeEntryIds(badgeQueryIds, allRedirects) { dao.getConsumedEntryIdsIn(it) }
    val stateMaps = loadScopedEntryStateMaps(dao, badgeQueryIds, allRedirects)
    val feedByEntryId = loadScopedFeedMetaMap(dao, badgeQueryIds, allRedirects)
    val entryIdByMatchKey =
        rankMatchKeyCandidates(
            matchKeyCandidates = indexed.matchKeyCandidates,
            feedByEntryId = feedByEntryId,
            finishedIds = finishedIds,
            inboxStateByEntryId = stateMaps.inboxStateByEntryId,
            createdAtById = resolved.createdAtById,
        )

    return BoardDedupLookup(
        entryIdByMatchKey = entryIdByMatchKey,
        entryIdByUrl = indexed.entryIdByUrl,
        entryIdByArxiv = indexed.entryIdByArxiv,
        entryIdByHn = indexed.entryIdByHn,
        inQueueEntryIds = inQueueIds,
        starredEntryIds = starredIds,
        finishedEntryIds = finishedIds,
        feedByEntryId = feedByEntryId,
        thumbnailUrlByEntryId = resolved.thumbnailUrlById,
        inboxStateByEntryId = stateMaps.inboxStateByEntryId,
        readProgressByEntryId = stateMaps.readProgressByEntryId,
        precomputedMatchKeyByUrl = prepared.matchKeyByUrl,
        precomputedCanonUrlByUrl = prepared.canonUrlByUrl,
        precomputedArxivByUrl = prepared.arxivByUrl,
        precomputedHnByExternalId = prepared.hnByExternalId,
    )
}

private fun prepareBoardDedupKeys(keys: List<BoardDedupKey>): PreparedBoardDedupKeys {
    val matchKeyByUrl = HashMap<String, String?>(keys.size)
    val missingMatchUrls = LinkedHashSet<String>()
    val distinctUrls = LinkedHashSet<String>(keys.size)
    val hnByExternalId = HashMap<String, String?>()

    for (key in keys) {
        distinctUrls.add(key.url)
        val cachedMk = key.urlMatchKey
        if (cachedMk != null) {
            matchKeyByUrl[key.url] = cachedMk
            missingMatchUrls.remove(key.url)
        } else if (key.url !in matchKeyByUrl) {
            missingMatchUrls.add(key.url)
        }
        if (key.adapterType == SCHEME_HACKER_NEWS && key.externalId !in hnByExternalId) {
            hnByExternalId[key.externalId] = extractHackerNewsItemId(key.externalId)
        }
    }
    if (missingMatchUrls.isNotEmpty()) {
        val urlList = missingMatchUrls.toList()
        val computed = canonicalizeUrlMatchKeysBatch(urlList)
        for (idx in urlList.indices) {
            matchKeyByUrl[urlList[idx]] = computed[idx]
        }
    }
    val arxivByUrl = HashMap<String, String?>(distinctUrls.size)
    val canonUrlByUrl = HashMap<String, String>(distinctUrls.size)
    for (url in distinctUrls) {
        arxivByUrl[url] = extractArxivIfCandidate(url)
        canonUrlByUrl[url] = canonicalizeSyncUrl(url)
    }
    return PreparedBoardDedupKeys(
        matchKeys = matchKeyByUrl.values.filterNotNull().distinct(),
        arxivValues = arxivByUrl.values.filterNotNull().distinct(),
        urlValues = canonUrlByUrl.values.filter { it.isNotEmpty() }.distinct(),
        hnValues = hnByExternalId.values.filterNotNull().distinct(),
        matchKeyByUrl = matchKeyByUrl,
        arxivByUrl = arxivByUrl,
        canonUrlByUrl = canonUrlByUrl,
        hnByExternalId = hnByExternalId,
    )
}

private suspend fun queryScopedMatchKeyEntries(
    dao: RocheDao,
    matchKeys: List<String>,
): List<EntryEntity> {
    if (matchKeys.isEmpty()) return emptyList()
    val matched = ArrayList<EntryEntity>()
    for (chunk in matchKeys.chunked(BOARD_DEDUP_CHUNK_SIZE)) {
        matched.addAll(dao.getEntriesByUrlMatchKeys(chunk))
    }
    return matched
}

private fun rankMatchKeyCandidates(
    matchKeyCandidates: Map<String, List<String>>,
    feedByEntryId: Map<String, BoardLinkedFeedMeta>,
    finishedIds: Set<String>,
    inboxStateByEntryId: Map<String, String>,
    createdAtById: Map<String, String>,
): Map<String, String> {
    val comparator =
        compareBy<String>(
            {
                entryDedupRank(
                    inFeed = it in feedByEntryId,
                    isFinished = it in finishedIds,
                    isUnread = inboxStateByEntryId[it] == "unread",
                )
            },
            { createdAtById[it].orEmpty() },
            { it },
        )
    return matchKeyCandidates
        .mapNotNull { (matchKey, candidates) ->
            val winner =
                if (candidates.size == 1) {
                    candidates.first()
                } else {
                    candidates.minWithOrNull(comparator)
                }
            winner?.let { matchKey to it }
        }
        .toMap()
}

private suspend fun loadScopedEntryStateMaps(
    dao: RocheDao,
    entryIds: List<String>,
    redirects: MergeRedirectIndex,
): ScopedEntryStateMaps {
    val inboxStateByEntryId = HashMap<String, String>()
    val readProgressByEntryId = HashMap<String, Double>()
    for (chunk in entryIds.chunked(BOARD_DEDUP_CHUNK_SIZE)) {
        for (state in dao.getEntryStatesByIds(chunk)) {
            val owner = redirects.resolve(state.entryId)
            val prevInbox = inboxStateByEntryId[owner]
            if (prevInbox == null || state.entryId == owner) {
                inboxStateByEntryId[owner] = state.inboxState
            }
            val prevProgress = readProgressByEntryId[owner] ?: 0.0
            readProgressByEntryId[owner] = maxOf(prevProgress, state.progress)
        }
    }
    return ScopedEntryStateMaps(
        inboxStateByEntryId = inboxStateByEntryId,
        readProgressByEntryId = readProgressByEntryId,
    )
}

private suspend fun loadScopedFeedMetaMap(
    dao: RocheDao,
    entryIds: List<String>,
    redirects: MergeRedirectIndex,
): Map<String, BoardLinkedFeedMeta> {
    val feedSources = dao.getAllFeedSources()
    if (feedSources.isEmpty()) return emptyMap()
    val feedSourcesById = feedSources.associateBy { it.collectionId }
    val entryTitlesById = loadMissingFeedEntryTitles(dao, feedSources)
    val bestMemberByOwner =
        resolveEarliestFeedMembershipByOwner(dao, entryIds, feedSourcesById, redirects)
    val matchedFeedIds = bestMemberByOwner.values.map { it.second }.distinct()
    val feedThumbnailsById = loadFeedThumbnailsById(dao, matchedFeedIds)
    return bestMemberByOwner.mapValues { (_, pair) ->
        val feedId = pair.second
        buildBoardLinkedFeedMeta(
            feedId = feedId,
            source = feedSourcesById[feedId],
            fallbackEntryTitle = entryTitlesById[feedId],
            thumbnailUrl = feedThumbnailsById[feedId],
        )
    }
}

private suspend fun loadMissingFeedEntryTitles(
    dao: RocheDao,
    feedSources: List<com.grayvines.roche.data.local.FeedSourceEntity>,
): Map<String, String> {
    val feedIdsNeedingTitle =
        feedSources
            .filter { source ->
                val raw = source.feedTitle?.trim()
                raw.isNullOrEmpty() || isUrlPlaceholderFeedTitle(raw, source.feedUrl)
            }
            .map { it.collectionId }
    if (feedIdsNeedingTitle.isEmpty()) return emptyMap()
    return feedIdsNeedingTitle
        .chunked(BOARD_DEDUP_CHUNK_SIZE)
        .flatMap { dao.getEntryTitlesByIds(it) }
        .associate { it.id to it.title }
}

private suspend fun resolveEarliestFeedMembershipByOwner(
    dao: RocheDao,
    entryIds: List<String>,
    feedSourcesById: Map<String, com.grayvines.roche.data.local.FeedSourceEntity>,
    redirects: MergeRedirectIndex,
): Map<String, Pair<String, String>> {
    val bestMemberByOwner = HashMap<String, Pair<String, String>>()
    for (chunk in entryIds.chunked(BOARD_DEDUP_CHUNK_SIZE)) {
        for (member in dao.getMembershipsByEntryIds(chunk)) {
            if (member.collectionId !in feedSourcesById) continue
            val owner = redirects.resolve(member.entryId)
            val key = "${member.addedAt}|${member.collectionId}"
            val prev = bestMemberByOwner[owner]
            if (prev == null || key < prev.first) {
                bestMemberByOwner[owner] = key to member.collectionId
            }
        }
    }
    return bestMemberByOwner
}

private suspend fun loadFeedThumbnailsById(
    dao: RocheDao,
    feedIds: List<String>,
): Map<String, String?> {
    if (feedIds.isEmpty()) return emptyMap()
    return feedIds
        .chunked(BOARD_DEDUP_CHUNK_SIZE)
        .flatMap { dao.getEntryThumbnailsByIds(it) }
        .associate { it.id to it.thumbnailUrl?.takeIf(String::isNotBlank) }
}

private fun buildBoardLinkedFeedMeta(
    feedId: String,
    source: com.grayvines.roche.data.local.FeedSourceEntity?,
    fallbackEntryTitle: String?,
    thumbnailUrl: String?,
): BoardLinkedFeedMeta {
    val cleanSourceTitle =
        source?.feedTitle?.trim()?.takeIf {
            it.isNotEmpty() && !isUrlPlaceholderFeedTitle(it, source.feedUrl)
        }
    val title =
        cleanSourceTitle
            ?: fallbackEntryTitle?.trim()?.takeIf { it.isNotEmpty() }
            ?: source?.feedUrl.orEmpty()
    return BoardLinkedFeedMeta(
        feedId = feedId,
        feedTitle = title,
        feedThumbnailUrl = thumbnailUrl,
        feedSiteUrl = source?.siteUrl?.takeIf(String::isNotBlank),
        feedUrl = source?.feedUrl?.takeIf(String::isNotBlank),
        feedType = source?.sourceType?.let(FeedType::fromWireValue),
    )
}

private suspend fun queryScopedIdentifiers(
    dao: RocheDao,
    prepared: PreparedBoardDedupKeys,
): List<EntryIdentifierEntity> {
    val matched = ArrayList<EntryIdentifierEntity>()
    querySchemeValuesChunked(dao, SCHEME_ARXIV, prepared.arxivValues, matched)
    querySchemeValuesChunked(dao, "url", prepared.urlValues, matched)
    querySchemeValuesChunked(dao, SCHEME_HACKER_NEWS, prepared.hnValues, matched)
    return matched
}

private suspend fun querySchemeValuesChunked(
    dao: RocheDao,
    scheme: String,
    values: List<String>,
    out: MutableList<EntryIdentifierEntity>,
) {
    if (values.isEmpty()) return
    for (chunk in values.chunked(BOARD_DEDUP_CHUNK_SIZE)) {
        out.addAll(dao.getIdentifiersBySchemeValues(scheme, chunk))
    }
}

private suspend fun resolveScopedEntryRedirects(
    dao: RocheDao,
    initialIds: Set<String>,
): ResolvedScopedEntries {
    val redirects = HashMap<String, String>()
    val kindById = HashMap<String, String>(initialIds.size)
    val createdAtById = HashMap<String, String>(initialIds.size)
    val thumbnailUrlById = HashMap<String, String?>(initialIds.size)
    val visited = HashSet<String>(initialIds.size)
    var frontier: List<String> = initialIds.toList()
    while (frontier.isNotEmpty()) {
        val toFetch = frontier.filter { visited.add(it) }
        if (toFetch.isEmpty()) break
        frontier =
            fetchRedirectFrontier(
                dao = dao,
                toFetch = toFetch,
                kindById = kindById,
                createdAtById = createdAtById,
                thumbnailUrlById = thumbnailUrlById,
                redirects = redirects,
                visited = visited,
            )
    }
    return ResolvedScopedEntries(
        redirects = redirects,
        kindById = kindById,
        createdAtById = createdAtById,
        thumbnailUrlById = thumbnailUrlById,
    )
}

private suspend fun fetchRedirectFrontier(
    dao: RocheDao,
    toFetch: List<String>,
    kindById: MutableMap<String, String>,
    createdAtById: MutableMap<String, String>,
    thumbnailUrlById: MutableMap<String, String?>,
    redirects: MutableMap<String, String>,
    visited: Set<String>,
): List<String> {
    val nextFrontier = ArrayList<String>()
    for (chunk in toFetch.chunked(BOARD_DEDUP_CHUNK_SIZE)) {
        for (entry in dao.getEntriesByIds(chunk)) {
            kindById[entry.id] = entry.kind
            createdAtById[entry.id] = entry.createdAt
            thumbnailUrlById[entry.id] = entry.thumbnailUrl
            val target = entry.mergedIntoId?.trim()?.takeIf { it.isNotEmpty() && it != entry.id }
            if (target != null) {
                redirects[entry.id] = target
                if (target !in visited) nextFrontier.add(target)
            }
        }
    }
    return nextFrontier
}

private fun collectBadgeQueryIds(
    rawEntryIds: Set<String>,
    canonicalOwnerIds: Set<String>,
    allRedirects: MergeRedirectIndex,
): List<String> {
    val ids = LinkedHashSet<String>(rawEntryIds.size + canonicalOwnerIds.size)
    ids.addAll(rawEntryIds)
    ids.addAll(canonicalOwnerIds)
    for (src in allRedirects.redirects.keys) {
        if (allRedirects.resolve(src) in canonicalOwnerIds) {
            ids.add(src)
        }
    }
    return ids.toList()
}

private suspend fun loadBadgeEntryIds(
    entryIds: List<String>,
    redirects: MergeRedirectIndex,
    query: suspend (List<String>) -> List<String>,
): Set<String> {
    val result = HashSet<String>()
    for (chunk in entryIds.chunked(BOARD_DEDUP_CHUNK_SIZE)) {
        for (id in query(chunk)) {
            result.add(redirects.resolve(id))
        }
    }
    return result
}

internal suspend fun projectBoardsSnapshot(
    dao: RocheDao,
    boardTables: RawBoardTables,
): ProjectedBoardsSnapshot {
    if (boardTables.boards.isEmpty()) {
        return ProjectedBoardsSnapshot()
    }
    val boardsById = boardTables.boards.associateBy { it.id }
    val keys =
        boardTables.boardItems.mapNotNull { item ->
            boardsById[item.boardId]?.let { board ->
                BoardDedupKey(
                    adapterType = board.adapterType,
                    url = item.url,
                    externalId = item.externalId,
                    urlMatchKey = item.urlMatchKey,
                )
            }
        }
    val dedup = loadScopedBoardDedupLookup(dao, keys)
    val statesByKey =
        boardTables.boardItemStates.associateBy { state -> state.boardId to state.externalId }
    val itemsByBoardId = boardTables.boardItems.groupBy { it.boardId }
    val projectedItemsByBoard = LinkedHashMap<String, List<BoardItemView>>(boardTables.boards.size)
    val summaries = ArrayList<BoardSummary>(boardTables.boards.size)
    val sortedBoards =
        boardTables.boards.sortedWith(
            compareBy<BoardEntity, String>(SORT_TITLE_COMPARATOR) { it.title }.thenBy { it.id }
        )
    for (board in sortedBoards) {
        val rawItems = itemsByBoardId[board.id].orEmpty().sortedBy { it.rank }
        val projectedItems = rawItems.map { item ->
            projectBoardItemView(
                board = board,
                item = item,
                state = statesByKey[board.id to item.externalId],
                dedup = dedup,
            )
        }
        projectedItemsByBoard[board.id] = projectedItems
        summaries.add(buildBoardSummary(board, projectedItems))
    }
    return ProjectedBoardsSnapshot(
        boards = summaries,
        boardItems = projectedItemsByBoard,
        boardItemStates = statesByKey,
    )
}

internal fun resolveBoardItemTier1Thumbnail(
    url: String,
    linkedEntryThumbnailUrl: String?,
): String? = validateUsablePreviewThumbnail(linkedEntryThumbnailUrl) ?: youtubeThumbnailUrl(url)

internal fun projectBoardItemView(
    board: BoardEntity,
    item: BoardItemEntity,
    state: BoardItemStateEntity?,
    dedup: BoardDedupLookup,
): BoardItemView {
    val linkedId =
        dedup.resolveLinkedEntryId(
            adapterType = board.adapterType,
            url = item.url,
            externalId = item.externalId,
            cachedUrlMatchKey = item.urlMatchKey,
        )
    val linkedFeed = linkedId?.let { dedup.feedByEntryId[it] }
    val thumbnailUrl =
        resolveBoardItemTier1Thumbnail(
            url = item.url,
            linkedEntryThumbnailUrl = linkedId?.let { dedup.thumbnailUrlByEntryId[it] },
        )
    return BoardItemView(
        boardId = item.boardId,
        externalId = item.externalId,
        rank = item.rank,
        title = item.title,
        url = item.url,
        discussionUrl = item.discussionUrl,
        author = item.author,
        domain = item.domain,
        publishedAt = item.publishedAt,
        score = item.score,
        commentCount = item.commentCount,
        summary = item.summary,
        selfTextHtml = item.selfTextHtml,
        thumbnailUrl = thumbnailUrl,
        metadataJson = item.metadataJson,
        fetchedAt = item.fetchedAt,
        seenAt = state?.seenAt,
        dismissedAt = state?.dismissedAt,
        linkedEntryId = linkedId,
        isInQueue = linkedId != null && linkedId in dedup.inQueueEntryIds,
        isStarred = linkedId != null && linkedId in dedup.starredEntryIds,
        isFinished = linkedId != null && linkedId in dedup.finishedEntryIds,
        linkedFeedId = linkedFeed?.feedId,
        linkedFeedTitle = linkedFeed?.feedTitle,
        linkedFeedThumbnailUrl = linkedFeed?.feedThumbnailUrl,
        linkedFeedSiteUrl = linkedFeed?.feedSiteUrl,
        linkedFeedUrl = linkedFeed?.feedUrl,
        linkedFeedType = linkedFeed?.feedType,
        linkedInboxState = linkedId?.let { dedup.inboxStateByEntryId[it] },
        linkedReadProgress = linkedId?.let { dedup.readProgressByEntryId[it] } ?: 0.0,
        isDismissedInFeed = dedup.isDismissedInFeed(linkedId),
        isEphemeralPageItem = false,
    )
}

internal fun projectBoardCandidateView(
    board: BoardEntity,
    candidate: BoardPollCandidate,
    fetchedAtIso: String,
    state: BoardItemStateEntity?,
    dedup: BoardDedupLookup,
    isEphemeralPageItem: Boolean = true,
): BoardItemView {
    val linkedId =
        dedup.resolveLinkedEntryId(board.adapterType, candidate.url, candidate.externalId)
    val linkedFeed = linkedId?.let { dedup.feedByEntryId[it] }
    val thumbnailUrl =
        resolveBoardItemTier1Thumbnail(
            url = candidate.url,
            linkedEntryThumbnailUrl = linkedId?.let { dedup.thumbnailUrlByEntryId[it] },
        )
    return BoardItemView(
        boardId = board.id,
        externalId = candidate.externalId,
        rank = candidate.rank,
        title = candidate.title,
        url = candidate.url,
        discussionUrl = candidate.discussionUrl,
        author = candidate.author,
        domain = candidate.domain,
        publishedAt = candidate.publishedAt,
        score = candidate.score,
        commentCount = candidate.commentCount,
        summary = candidate.summary,
        selfTextHtml = candidate.selfTextHtml,
        thumbnailUrl = thumbnailUrl,
        metadataJson = candidate.metadataJson,
        fetchedAt = fetchedAtIso,
        seenAt = state?.seenAt,
        dismissedAt = state?.dismissedAt,
        linkedEntryId = linkedId,
        isInQueue = linkedId != null && linkedId in dedup.inQueueEntryIds,
        isStarred = linkedId != null && linkedId in dedup.starredEntryIds,
        isFinished = linkedId != null && linkedId in dedup.finishedEntryIds,
        linkedFeedId = linkedFeed?.feedId,
        linkedFeedTitle = linkedFeed?.feedTitle,
        linkedFeedThumbnailUrl = linkedFeed?.feedThumbnailUrl,
        linkedFeedSiteUrl = linkedFeed?.feedSiteUrl,
        linkedFeedUrl = linkedFeed?.feedUrl,
        linkedFeedType = linkedFeed?.feedType,
        linkedInboxState = linkedId?.let { dedup.inboxStateByEntryId[it] },
        linkedReadProgress = linkedId?.let { dedup.readProgressByEntryId[it] } ?: 0.0,
        isDismissedInFeed = dedup.isDismissedInFeed(linkedId),
        isEphemeralPageItem = isEphemeralPageItem,
    )
}

internal fun buildBoardSummary(
    board: BoardEntity,
    projectedItems: List<BoardItemView>,
): BoardSummary {
    var visibleCount = 0
    var unseenCount = 0
    var dismissedCount = 0
    for (item in projectedItems) {
        if (item.isDismissed) {
            dismissedCount++
        } else {
            visibleCount++
            if (!item.isSeen) {
                unseenCount++
            }
        }
    }
    return BoardSummary(
        id = board.id,
        adapterType =
            BoardAdapterType.fromWireValue(board.adapterType) ?: BoardAdapterType.HACKER_NEWS,
        sourceKey = board.sourceKey,
        sourceUrl = board.sourceUrl,
        sourceConfigJson = board.sourceConfigJson,
        title = board.title,
        orderMode = BoardOrderMode.fromWireValue(board.orderMode),
        pollInterval = board.pollInterval,
        isActive = board.isActive,
        lastPolledAt = board.lastPolledAt,
        lastPolledBy = board.lastPolledBy,
        lastError = board.lastError,
        lastErrorBy = board.lastErrorBy,
        consecutiveFailures =
            normalizeConsecutiveFailures(board.lastError, board.consecutiveFailures),
        snapshotFetchedAt = board.snapshotFetchedAt,
        createdAt = board.createdAt,
        updatedAt = board.updatedAt,
        visibleItemCount = visibleCount,
        unseenItemCount = unseenCount,
        dismissedItemCount = dismissedCount,
        bufferedItemCount = projectedItems.size,
    )
}
