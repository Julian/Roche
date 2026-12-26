package com.grayvines.roche.ui.boards

import com.grayvines.roche.core.DiscussionLink
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.isArxivPaperUrl
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.boards.BOARD_DEFAULT_PAGE_SIZE
import com.grayvines.roche.data.boards.BoardDedupKey
import com.grayvines.roche.data.boards.BoardDedupLookup
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardReaderContent
import com.grayvines.roche.data.boards.BoardSummary
import com.grayvines.roche.data.boards.HackerNewsSection
import com.grayvines.roche.data.boards.ProjectedBoardsSnapshot
import com.grayvines.roche.data.boards.loadScopedBoardDedupLookup
import com.grayvines.roche.data.boards.resolveBoardItemTier1Thumbnail
import com.grayvines.roche.data.boards.resolveLinkedEntryId
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.inferContentType
import com.grayvines.roche.ui.components.formatRelativeTimeAgo
import com.grayvines.roche.ui.shell.ModalUiState
import com.grayvines.roche.ui.shell.RocheNavKey
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.Serializable

@Serializable
enum class BoardStreamFilter(val label: String) {
    ACTIVE("Active"),
    DISMISSED("Dismissed"),
}

data class BoardPaginationState(
    val displayLimit: Int = BOARD_DEFAULT_PAGE_SIZE,
    val ephemeralItems: List<BoardItemView> = emptyList(),
    val nextLiveOffset: Int? = null,
    val liveExhausted: Boolean = false,
    val isLoadingMore: Boolean = false,
    val loadMoreError: String? = null,
)

data class BoardReaderUiState(
    val boardId: String,
    val externalId: String,
    val initialItem: BoardItemView? = null,
    val content: BoardReaderContent? = null,
    val isLoading: Boolean = true,
    val errorMessage: String? = null,
    val isPromoting: Boolean = false,
)

data class RetainedBoardReaderEntry(
    val key: RocheNavKey.BoardReader,
    val board: BoardSummary? = null,
    val item: BoardItemView? = null,
    val readerState: BoardReaderUiState,
)

data class BoardStoryContextTarget(
    val boardId: String,
    val externalId: String,
    val item: BoardItemView,
    val fromBoardReader: Boolean = false,
)

internal data class VisibleBoardStream(
    val items: List<BoardItemView>,
    val totalMatchingCount: Int,
    val activeCount: Int,
    val dismissedCount: Int,
    val hasMoreLocalBuffer: Boolean,
    val canLoadMoreLive: Boolean,
    val isLoadingMore: Boolean,
    val loadMoreError: String?,
)

internal fun boardCreationKey(adapterType: BoardAdapterType, sectionOrUrl: String): String {
    val resolvedKey =
        if (adapterType == BoardAdapterType.HACKER_NEWS) {
            HackerNewsSection.fromSectionOrUrl(sectionOrUrl)?.sourceKey
        } else {
            null
        }
    return "${adapterType.wireValue}:${resolvedKey ?: sectionOrUrl.trim().lowercase()}"
}

internal fun computeVisibleBoardStream(
    bufferedItems: List<BoardItemView>,
    pagination: BoardPaginationState,
    filter: BoardStreamFilter,
    filterQuery: String,
): VisibleBoardStream {
    val bufferedIds = bufferedItems.mapTo(HashSet(bufferedItems.size)) { it.externalId }
    val mergedAll =
        if (pagination.ephemeralItems.isEmpty()) {
            bufferedItems
        } else {
            bufferedItems + pagination.ephemeralItems.filter { it.externalId !in bufferedIds }
        }
    val activeAll = mergedAll.filter { !it.isDismissed }
    val dismissedAll = mergedAll.filter { it.isDismissed }
    val pool = if (filter == BoardStreamFilter.ACTIVE) activeAll else dismissedAll
    val cleanQuery = filterQuery.trim().lowercase()
    val filtered =
        if (cleanQuery.isEmpty()) {
            pool
        } else {
            pool.filter { item -> matchesBoardFilterQuery(item, cleanQuery) }
        }
    val isWindowedActive = filter == BoardStreamFilter.ACTIVE && cleanQuery.isEmpty()
    val visible =
        if (isWindowedActive) {
            filtered.take(pagination.displayLimit.coerceAtLeast(BOARD_DEFAULT_PAGE_SIZE))
        } else {
            filtered
        }
    val hasMoreLocal = isWindowedActive && filtered.size > visible.size
    val hasLiveCandidates = !pagination.liveExhausted && bufferedItems.isNotEmpty()
    val canLoadLive = isWindowedActive && !hasMoreLocal && hasLiveCandidates
    return VisibleBoardStream(
        items = visible,
        totalMatchingCount = filtered.size,
        activeCount = activeAll.size,
        dismissedCount = dismissedAll.size,
        hasMoreLocalBuffer = hasMoreLocal,
        canLoadMoreLive = canLoadLive,
        isLoadingMore = pagination.isLoadingMore,
        loadMoreError = pagination.loadMoreError,
    )
}

internal fun matchesBoardFilterQuery(item: BoardItemView, normalizedQuery: String): Boolean {
    if (normalizedQuery.isEmpty()) return true
    return stripInlineMathDelimiters(item.title).contains(normalizedQuery, ignoreCase = true) ||
        item.displayDomain.contains(normalizedQuery, ignoreCase = true) ||
        item.author
            ?.let(::stripInlineMathDelimiters)
            ?.contains(normalizedQuery, ignoreCase = true) == true ||
        item.summary
            ?.let(::stripInlineMathDelimiters)
            ?.contains(normalizedQuery, ignoreCase = true) == true ||
        item.linkedFeedTitle
            ?.let(::stripInlineMathDelimiters)
            ?.contains(normalizedQuery, ignoreCase = true) == true
}

internal suspend fun reconcileBoardPaginationFromDao(
    paginationByBoardId: Map<String, BoardPaginationState>,
    boardsSnapshot: ProjectedBoardsSnapshot,
    dao: RocheDao,
): Map<String, BoardPaginationState> {
    if (paginationByBoardId.isEmpty()) return paginationByBoardId
    if (paginationByBoardId.values.all { it.ephemeralItems.isEmpty() }) return paginationByBoardId
    val adapterByBoardId = boardsSnapshot.boards.associate { it.id to it.adapterType.wireValue }
    val keys = paginationByBoardId.flatMap { (boardId, pag) ->
        val adapterType = adapterByBoardId[boardId] ?: BoardAdapterType.HACKER_NEWS.wireValue
        pag.ephemeralItems.map { item ->
            BoardDedupKey(
                adapterType = adapterType,
                url = item.url,
                externalId = item.externalId,
            )
        }
    }
    val lookup = loadScopedBoardDedupLookup(dao, keys)
    var anyChanged = false
    val mapped = paginationByBoardId.mapValues { (boardId, pag) ->
        if (pag.ephemeralItems.isEmpty()) {
            pag
        } else {
            val adapterType = adapterByBoardId[boardId] ?: BoardAdapterType.HACKER_NEWS.wireValue
            val updated =
                reconcileEphemeralListFromLookup(
                    boardId = boardId,
                    adapterType = adapterType,
                    items = pag.ephemeralItems,
                    boardsSnapshot = boardsSnapshot,
                    lookup = lookup,
                )
            if (updated !== pag.ephemeralItems) {
                anyChanged = true
                pag.copy(ephemeralItems = updated)
            } else {
                pag
            }
        }
    }
    return if (anyChanged) mapped else paginationByBoardId
}

private fun reconcileEphemeralListFromLookup(
    boardId: String,
    adapterType: String,
    items: List<BoardItemView>,
    boardsSnapshot: ProjectedBoardsSnapshot,
    lookup: BoardDedupLookup,
): List<BoardItemView> {
    var anyItemChanged = false
    val mapped = items.map { item ->
        val updated =
            reconcileSingleEphemeralFromLookup(boardId, adapterType, item, boardsSnapshot, lookup)
        if (updated != item) {
            anyItemChanged = true
            updated
        } else {
            item
        }
    }
    return if (anyItemChanged) mapped else items
}

private fun reconcileSingleEphemeralFromLookup(
    boardId: String,
    adapterType: String,
    item: BoardItemView,
    boardsSnapshot: ProjectedBoardsSnapshot,
    lookup: BoardDedupLookup,
): BoardItemView {
    val state = boardsSnapshot.boardItemStates[boardId to item.externalId]
    val linkedId =
        item.linkedEntryId ?: lookup.resolveLinkedEntryId(adapterType, item.url, item.externalId)
    val isFinished = resolveLinkedFlag(linkedId, lookup.finishedEntryIds, item.isFinished)
    val resolvedThumb =
        resolveBoardItemTier1Thumbnail(
            url = item.url,
            linkedEntryThumbnailUrl = linkedId?.let { lookup.thumbnailUrlByEntryId[it] },
        ) ?: item.thumbnailUrl
    val withStatus =
        item.copy(
            thumbnailUrl = resolvedThumb,
            seenAt = state?.seenAt ?: item.seenAt,
            dismissedAt = if (state != null) state.dismissedAt else item.dismissedAt,
            linkedEntryId = linkedId,
            isStarred = resolveLinkedFlag(linkedId, lookup.starredEntryIds, item.isStarred),
            isInQueue = resolveLinkedFlag(linkedId, lookup.inQueueEntryIds, item.isInQueue),
            isFinished = isFinished,
        )
    return applyBoardFeedMetadata(withStatus, linkedId, lookup, isFinished)
}

private fun resolveLinkedFlag(
    linkedId: String?,
    set: Set<String>,
    fallback: Boolean,
): Boolean = if (linkedId != null) linkedId in set else fallback

private fun applyBoardFeedMetadata(
    item: BoardItemView,
    linkedId: String?,
    lookup: BoardDedupLookup,
    isFinished: Boolean,
): BoardItemView {
    val feedMeta = linkedId?.let { lookup.feedByEntryId[it] }
    val linkedInboxState = linkedId?.let { lookup.inboxStateByEntryId[it] } ?: item.linkedInboxState
    val linkedFeedId = feedMeta?.feedId ?: item.linkedFeedId
    val readProgress = linkedId?.let { lookup.readProgressByEntryId[it] } ?: item.linkedReadProgress
    val dismissedInFeed = isEphemeralDismissedInFeed(linkedFeedId, linkedInboxState, isFinished)
    return if (feedMeta == null) {
        item.copy(
            linkedInboxState = linkedInboxState,
            linkedReadProgress = readProgress,
            isDismissedInFeed = dismissedInFeed,
        )
    } else {
        item.copy(
            linkedFeedId = linkedFeedId,
            linkedFeedTitle = feedMeta.feedTitle,
            linkedFeedThumbnailUrl = feedMeta.feedThumbnailUrl,
            linkedFeedSiteUrl = feedMeta.feedSiteUrl,
            linkedFeedUrl = feedMeta.feedUrl,
            linkedFeedType = feedMeta.feedType,
            linkedInboxState = linkedInboxState,
            linkedReadProgress = readProgress,
            isDismissedInFeed = dismissedInFeed,
        )
    }
}

private fun isEphemeralDismissedInFeed(
    linkedFeedId: String?,
    linkedInboxState: String?,
    isFinished: Boolean,
): Boolean = !linkedFeedId.isNullOrBlank() && linkedInboxState == "dismissed" && !isFinished

internal fun resolveLiveBoardReaderItem(
    boardItemsByBoardId: Map<String, List<BoardItemView>>,
    paginationByBoardId: Map<String, BoardPaginationState>,
    boardId: String,
    externalId: String,
    boardReaderState: BoardReaderUiState? = null,
): BoardItemView? {
    val fromSnapshot = boardItemsByBoardId[boardId]?.firstOrNull { it.externalId == externalId }
    if (fromSnapshot != null) return fromSnapshot
    val fromEphemeral =
        paginationByBoardId[boardId]?.ephemeralItems?.firstOrNull { it.externalId == externalId }
    if (fromEphemeral != null) return fromEphemeral
    val reader = boardReaderState?.takeIf { it.boardId == boardId && it.externalId == externalId }
    return reader?.content?.item ?: reader?.initialItem
}

internal fun resolveLiveBoardReaderItem(
    state: BoardsUiState,
    boardId: String,
    externalId: String,
): BoardItemView? =
    resolveLiveBoardReaderItem(
        boardItemsByBoardId = state.boardItemsByBoardId,
        paginationByBoardId = state.paginationByBoardId,
        boardId = boardId,
        externalId = externalId,
        boardReaderState = state.readerState,
    )

internal fun resolveLiveBoardReaderItem(
    state: ModalUiState,
    boardId: String,
    externalId: String,
): BoardItemView? =
    resolveLiveBoardReaderItem(
        boardItemsByBoardId = state.boardItemsByBoardId,
        paginationByBoardId = state.boardPaginationByBoardId,
        boardId = boardId,
        externalId = externalId,
    )

internal fun resolveBoardStoryKindBadge(item: BoardItemView): String? =
    when {
        item.isSelfPost && item.title.startsWith("Ask HN", ignoreCase = true) -> "Ask HN"
        item.isSelfPost -> "Self"
        isArxivPaperUrl(item.url) -> "Paper"
        inferContentType(item.url) == ContentType.PDF -> "PDF"
        inferContentType(item.url) == ContentType.VIDEO -> "Video"
        else -> null
    }

internal fun formatBoardFreshnessLabel(
    board: BoardSummary,
    now: Instant = Instant.now(),
    zoneId: ZoneId = ZoneId.systemDefault(),
): String {
    if (board.isPaused) return "Paused"
    val raw = board.snapshotFetchedAt ?: board.lastPolledAt ?: return "Not polled yet"
    val relative =
        formatRelativeTimeAgo(
            isoTimestamp = raw,
            fallback = "recently",
            now = now,
            zoneId = zoneId,
        )
    return "Updated $relative"
}

internal fun formatBoardStoryMetadata(item: BoardItemView): String = buildList {
    resolveBoardStoryKindBadge(item)?.let(::add)
    if (!item.isSelfPost) {
        val rawDomain = item.domain?.takeIf { it.isNotBlank() } ?: item.displayDomain
        rawDomain.takeIf { it.isNotBlank() && !it.equals(HN_HOST, ignoreCase = true) }?.let(::add)
    }
    item.score?.let { pts -> add(if (pts == 1) "1 pt" else "$pts pts") }
    item.author
        ?.let(::stripInlineMathDelimiters)
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.let { add("by $it") }
    item.formattedPublishedLabel.takeIf { it.isNotBlank() }?.let(::add)
}
    .joinToString(" · ")

internal fun formatBoardCommentsLabel(commentCount: Int?): String =
    when {
        commentCount == null || commentCount <= 0 -> "Discuss ↗"
        commentCount == 1 -> "1 comment ↗"
        else -> "$commentCount comments ↗"
    }

internal fun formatBoardCompactComments(commentCount: Int?): String? =
    commentCount?.takeIf { it > 0 }?.toString()

internal fun visibleExternalDiscussions(entry: InboxEntry): List<DiscussionLink> {
    if (entry.discussions.isEmpty()) return emptyList()
    val entryCanon = canonicalizeSyncUrl(entry.url)
    if (entryCanon.isEmpty()) return entry.discussions
    return entry.discussions.filter { link -> canonicalizeSyncUrl(link.url) != entryCanon }
}

private const val HN_HOST = "news.ycombinator.com"
