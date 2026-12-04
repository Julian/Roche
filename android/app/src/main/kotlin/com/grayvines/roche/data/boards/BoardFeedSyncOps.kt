package com.grayvines.roche.data.boards

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.DiscussionLink
import com.grayvines.roche.core.SCHEME_HACKER_NEWS
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.canonicalizeUrlMatchKey
import com.grayvines.roche.core.extractHackerNewsItemId
import com.grayvines.roche.core.isSyncableItemUrl
import com.grayvines.roche.core.mergeDiscussionLinkLists
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.local.BoardItemStateEntity
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.InboxEntry

private const val INBOX_STATE_UNREAD = "unread"
private const val INBOX_STATE_DISMISSED = "dismissed"

internal data class LinkedFeedEntryInfo(
    val entryId: String,
    val inboxState: String,
    val progress: Double,
    val isFinished: Boolean,
)

internal suspend fun RocheDao.resolveBoardLinkedFeedsInTx(
    boardId: String,
    externalId: String,
    fallbackUrl: String? = null,
): List<LinkedFeedEntryInfo> {
    val board = getBoardById(boardId) ?: return emptyList()
    val effectiveUrl =
        getBoardItem(boardId, externalId)?.url
            ?: fallbackUrl?.trim()?.takeIf { it.isNotEmpty() }.orEmpty()
    val hnDigits =
        if (board.adapterType == SCHEME_HACKER_NEWS) {
            extractHackerNewsItemId(externalId)
        } else {
            null
        }
    val candidateIds = collectDedupEntryIdsInDao(this, effectiveUrl, hnDigits)
    if (candidateIds.isEmpty()) return emptyList()

    // Never couple feed inbox dismissal if any matching entry (feed or standalone) is finished.
    if (getConsumedLogsForEntries(candidateIds).isNotEmpty()) return emptyList()

    val feedIds = getAllFeedSources().mapTo(HashSet()) { it.collectionId }
    val feedEntryIds =
        getMembershipsByEntryIds(candidateIds)
            .filter { it.collectionId in feedIds }
            .mapTo(HashSet()) { it.entryId }
    if (feedEntryIds.isEmpty()) return emptyList()

    val statesById = getEntryStatesByIds(feedEntryIds.toList()).associateBy { it.entryId }
    return candidateIds
        .filter { it in feedEntryIds }
        .mapNotNull { id ->
            statesById[id]?.let { state ->
                LinkedFeedEntryInfo(
                    entryId = id,
                    inboxState = state.inboxState,
                    progress = state.progress,
                    isFinished = false,
                )
            }
        }
}

internal suspend fun RocheDao.syncFeedDismissalFromBoardInTx(
    linkedFeeds: List<LinkedFeedEntryInfo>,
    dismissed: Boolean,
    nowIso: String,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
): Boolean {
    var updatedAny = false
    for (linkedFeed in linkedFeeds) {
        if (syncOneLinkedFeedDismissal(linkedFeed, dismissed, nowIso, nodeId)) {
            updatedAny = true
        }
    }
    return updatedAny
}

private suspend fun RocheDao.syncOneLinkedFeedDismissal(
    linkedFeed: LinkedFeedEntryInfo,
    dismissed: Boolean,
    nowIso: String,
    nodeId: String,
): Boolean {
    if (linkedFeed.isFinished) return false
    val shouldUpdate =
        if (dismissed) {
            linkedFeed.inboxState.equals(INBOX_STATE_UNREAD, ignoreCase = true)
        } else {
            linkedFeed.inboxState.equals(INBOX_STATE_DISMISSED, ignoreCase = true)
        }
    if (!shouldUpdate) return false

    val existingState = getEntryStateById(linkedFeed.entryId) ?: return false
    val isSyncable = getEntryById(linkedFeed.entryId)?.url?.let(::isSyncableItemUrl) != false
    val hlc = PersistedHlcClock.tickInTx(this, nodeId)
    upsertEntryState(
        existingState.copy(
            inboxState = if (dismissed) INBOX_STATE_DISMISSED else INBOX_STATE_UNREAD,
            readAt = null,
            interactionUpdatedAt = nowIso,
            updatedAt = nowIso,
            hlc = hlc,
            isLocalDirty = isSyncable || existingState.isLocalDirty,
        )
    )
    return true
}

internal suspend fun RocheDao.clearBoardDismissalsInTx(
    entryId: String,
    nowIso: String,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
) {
    val entry = getEntryById(entryId) ?: return
    val matchKey = entry.urlMatchKey ?: entry.url?.let(::canonicalizeUrlMatchKey)
    val hnIds =
        getIdentifiersForEntry(entryId)
            .filter { it.scheme == SCHEME_HACKER_NEWS }
            .mapNotNull { extractHackerNewsItemId(it.value) }
            .distinct()

    val statesByKey = LinkedHashMap<Pair<String, String>, BoardItemStateEntity>()
    if (!matchKey.isNullOrBlank()) {
        for (state in getDismissedBoardStatesByUrlMatchKey(matchKey)) {
            statesByKey[state.boardId to state.externalId] = state
        }
    }
    if (hnIds.isNotEmpty()) {
        for (state in getDismissedHnBoardStatesByExternalIds(hnIds)) {
            statesByKey[state.boardId to state.externalId] = state
        }
    }
    for (state in statesByKey.values) {
        val hlc = PersistedHlcClock.tickInTx(this, nodeId)
        upsertBoardItemState(
            state.copy(
                dismissedAt = null,
                updatedAt = nowIso,
                hlc = hlc,
                isLocalDirty = true,
            )
        )
    }
}

internal fun formatLiveDiscussionLabel(
    adapterType: BoardAdapterType,
    commentCount: Int?,
): String {
    val base = adapterType.displayLabel
    return when {
        commentCount == 1 -> "$base (1 comment)"
        commentCount != null && commentCount > 1 -> "$base ($commentCount comments)"
        else -> base
    }
}

private data class RankedLiveDiscussion(
    val commentCount: Int,
    val rank: Int,
    val externalId: String,
    val link: DiscussionLink,
)

internal fun liveBoardDiscussionsByEntry(
    boardsProjection: ProjectedBoardsSnapshot
): Map<String, List<DiscussionLink>> {
    if (boardsProjection.boards.isEmpty() || boardsProjection.boardItems.isEmpty()) {
        return emptyMap()
    }
    val activeBoardsById = boardsProjection.boards.filter { it.isActive }.associateBy { it.id }
    if (activeBoardsById.isEmpty()) return emptyMap()

    val grouped = HashMap<String, MutableList<RankedLiveDiscussion>>()
    for ((boardId, items) in boardsProjection.boardItems) {
        val board = activeBoardsById[boardId] ?: continue
        for (item in items) {
            val pair = toEntryRankedDiscussion(board.adapterType, item)
            if (pair != null) {
                grouped.getOrPut(pair.first) { ArrayList() }.add(pair.second)
            }
        }
    }
    return grouped.mapValues { (_, list) -> sortAndDedupeLiveDiscussions(list) }
}

private fun toEntryRankedDiscussion(
    adapterType: BoardAdapterType,
    item: BoardItemView,
): Pair<String, RankedLiveDiscussion>? {
    val entryId = item.linkedEntryId ?: return null
    val discUrl =
        resolveLiveDiscussionUrl(adapterType, item.discussionUrl, item.externalId) ?: return null
    val link =
        DiscussionLink(
            source = adapterType.wireValue,
            url = discUrl,
            externalId = item.externalId,
            label = formatLiveDiscussionLabel(adapterType, item.commentCount),
        )
    return entryId to
        RankedLiveDiscussion(
            commentCount = item.commentCount ?: -1,
            rank = item.rank,
            externalId = item.externalId,
            link = link,
        )
}

internal fun mergeLiveBoardDiscussions(
    entries: List<InboxEntry>,
    boardsProjection: ProjectedBoardsSnapshot,
): List<InboxEntry> {
    val liveByEntryId = liveBoardDiscussionsByEntry(boardsProjection)
    if (liveByEntryId.isEmpty()) return entries
    return entries.map { entry ->
        val liveLinks = liveByEntryId[entry.id]
        if (liveLinks.isNullOrEmpty()) {
            entry
        } else {
            entry.copy(discussions = mergeDiscussionLinkLists(liveLinks, entry.discussions))
        }
    }
}

internal suspend fun findLiveBoardDiscussions(
    dao: RocheDao,
    entryId: String,
    entryUrl: String?,
): List<DiscussionLink> {
    val activeBoardsById = dao.getActiveBoards().associateBy { it.id }
    if (activeBoardsById.isEmpty()) return emptyList()
    val matchKey =
        dao.getEntryById(entryId)?.urlMatchKey ?: entryUrl?.let(::canonicalizeUrlMatchKey)
    val hnIds =
        dao.getIdentifiersForEntry(entryId)
            .filter { it.scheme == SCHEME_HACKER_NEWS }
            .mapNotNull { extractHackerNewsItemId(it.value) }
            .distinct()
    if (matchKey.isNullOrBlank() && hnIds.isEmpty()) return emptyList()

    val matchedByKey = LinkedHashMap<Pair<String, String>, BoardItemEntity>()
    if (!matchKey.isNullOrBlank()) {
        for (item in dao.getBoardItemsByUrlMatchKeys(listOf(matchKey))) {
            matchedByKey[item.boardId to item.externalId] = item
        }
    }
    if (hnIds.isNotEmpty()) {
        for (item in dao.getActiveHnBoardItemsByIds(hnIds)) {
            matchedByKey[item.boardId to item.externalId] = item
        }
    }
    if (matchedByKey.isEmpty()) return emptyList()

    val ranked =
        matchedByKey.values.mapNotNull { item -> toRankedLiveDiscussion(activeBoardsById, item) }
    return sortAndDedupeLiveDiscussions(ranked)
}

private fun toRankedLiveDiscussion(
    activeBoardsById: Map<String, BoardEntity>,
    item: BoardItemEntity,
): RankedLiveDiscussion? {
    val board = activeBoardsById[item.boardId] ?: return null
    val adapter = BoardAdapterType.fromWireValue(board.adapterType) ?: BoardAdapterType.HACKER_NEWS
    val discUrl =
        resolveLiveDiscussionUrl(adapter, item.discussionUrl, item.externalId) ?: return null
    return RankedLiveDiscussion(
        commentCount = item.commentCount ?: -1,
        rank = item.rank,
        externalId = item.externalId,
        link =
            DiscussionLink(
                source = adapter.wireValue,
                url = discUrl,
                externalId = item.externalId,
                label = formatLiveDiscussionLabel(adapter, item.commentCount),
            ),
    )
}

private fun resolveLiveDiscussionUrl(
    adapterType: BoardAdapterType,
    rawDiscussionUrl: String?,
    externalId: String,
): String? =
    rawDiscussionUrl?.trim()?.takeIf { it.isNotEmpty() }
        ?: if (adapterType == BoardAdapterType.HACKER_NEWS) {
            extractHackerNewsItemId(externalId)?.let(::buildHackerNewsDiscussionUrl)
        } else {
            null
        }

private fun sortAndDedupeLiveDiscussions(items: List<RankedLiveDiscussion>): List<DiscussionLink> {
    val sorted =
        items.sortedWith(
            compareByDescending<RankedLiveDiscussion> { it.commentCount }
                .thenBy { it.rank }
                .thenBy { it.externalId }
        )
    val seen = HashSet<String>(sorted.size)
    val out = ArrayList<DiscussionLink>(sorted.size)
    for (entry in sorted) {
        val canon = canonicalizeSyncUrl(entry.link.url)
        if (canon.isNotEmpty() && seen.add(canon)) {
            out.add(entry.link)
        }
    }
    return out
}
