package com.grayvines.roche.data.boards

import com.grayvines.roche.core.DiscussionLink
import com.grayvines.roche.core.SCHEME_HACKER_NEWS
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.externalIdentifierLabel
import com.grayvines.roche.core.extractArxivIdentifier
import com.grayvines.roche.core.extractDiscussionsForEntry
import com.grayvines.roche.core.extractHackerNewsItemId
import com.grayvines.roche.core.extractPlainTextFromHtml
import com.grayvines.roche.core.hasFullPaperReaderHtml
import com.grayvines.roche.core.isAbstractOnlyPaperHtml
import com.grayvines.roche.core.isArxivPaperUrl
import com.grayvines.roche.core.isHttpOrHttpsUrl
import com.grayvines.roche.core.mergeDiscussionLinkLists
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.core.sanitizeHttpUrl
import com.grayvines.roche.core.youtubeThumbnailUrl
import com.grayvines.roche.data.feeds.ExtractedWebPageSnapshot
import com.grayvines.roche.data.feeds.extractWebPageSnapshot
import com.grayvines.roche.data.feeds.fetchArxivPaperSnapshotForBoard
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemStateEntity
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.DbWritePriority
import com.grayvines.roche.data.local.MAX_SQLITE_TEXT_CHARS
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.saveFetchedArticleInTx
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.inferContentType
import java.net.URI
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val BOARD_READER_LRU_CAPACITY = 32
private const val LRU_LOAD_FACTOR = 0.75f

/** Bounded in-memory LRU cache of extracted article snapshots for on-demand board reading. */
internal class BoardReaderHtmlCache(private val maxEntries: Int = BOARD_READER_LRU_CAPACITY) {
    private val map =
        object :
            LinkedHashMap<String, ExtractedWebPageSnapshot>(maxEntries, LRU_LOAD_FACTOR, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, ExtractedWebPageSnapshot>?
            ): Boolean = size > maxEntries
        }

    @Synchronized
    fun get(url: String): ExtractedWebPageSnapshot? {
        val key = canonicalizeSyncUrl(url)
        return if (key.isEmpty()) null else map[key]
    }

    @Synchronized
    fun put(url: String, snapshot: ExtractedWebPageSnapshot) {
        val key = canonicalizeSyncUrl(url)
        if (key.isNotEmpty()) {
            map[key] = snapshot
        }
    }

    @Synchronized
    fun remove(url: String) {
        val key = canonicalizeSyncUrl(url)
        if (key.isNotEmpty()) {
            map.remove(key)
        }
    }

    @Synchronized
    fun clear() {
        map.clear()
    }
}

internal fun isExtractableBoardHtmlUrl(url: String): Boolean {
    if (!isHttpOrHttpsUrl(url)) return false
    val path = runCatching {
        URI(url.trim().replace(" ", "%20")).rawPath.orEmpty().lowercase(Locale.ROOT)
    }
        .getOrDefault("")
    val isDirectBinaryPdf = path.endsWith(".pdf") || path.startsWith("/pdf/")
    val contentType = inferContentType(url)
    return when {
        contentType == ContentType.VIDEO || contentType == ContentType.AUDIO -> false
        isDirectBinaryPdf -> false
        contentType == ContentType.ARTICLE -> true
        else -> isArxivPaperUrl(url) && path.startsWith("/abs/")
    }
}

internal suspend fun resolveBoardItemForAction(
    dao: RocheDao,
    adapterRegistry: BoardAdapterRegistry,
    board: BoardEntity,
    externalId: String,
    fallbackItem: BoardItemView?,
): BoardItemView? {
    val state = dao.getBoardItemState(board.id, externalId)
    val dbItem = dao.getBoardItem(board.id, externalId)
    if (dbItem != null) {
        val dedup =
            loadScopedBoardDedupLookup(
                dao,
                listOf(BoardDedupKey(board.adapterType, dbItem.url, dbItem.externalId)),
            )
        return projectBoardItemView(board = board, item = dbItem, state = state, dedup = dedup)
    }
    if (fallbackItem != null) {
        val dedup =
            loadScopedBoardDedupLookup(
                dao,
                listOf(BoardDedupKey(board.adapterType, fallbackItem.url, fallbackItem.externalId)),
            )
        return hydrateBoardItemView(board, fallbackItem, state, dedup)
    }
    val adapter = adapterRegistry.resolve(board.adapterType) ?: return null
    val candidate =
        adapter.fetchSingleItem(board.sourceKey, board.sourceConfigJson, externalId).getOrNull()
            ?: return null
    val dedup =
        loadScopedBoardDedupLookup(
            dao,
            listOf(BoardDedupKey(board.adapterType, candidate.url, candidate.externalId)),
        )
    return projectBoardCandidateView(
        board = board,
        candidate = candidate,
        fetchedAtIso = nowUtcIso(),
        state = state,
        dedup = dedup,
    )
}

private fun hydrateBoardItemView(
    board: BoardEntity,
    item: BoardItemView,
    state: BoardItemStateEntity?,
    dedup: BoardDedupLookup,
): BoardItemView {
    val linkedId = dedup.resolveLinkedEntryId(board.adapterType, item.url, item.externalId)
    val linkedFeed = linkedId?.let { dedup.feedByEntryId[it] }
    val resolvedThumb =
        resolveBoardItemTier1Thumbnail(
            url = item.url,
            linkedEntryThumbnailUrl = linkedId?.let { dedup.thumbnailUrlByEntryId[it] },
        ) ?: item.thumbnailUrl
    return item.copy(
        boardId = board.id,
        thumbnailUrl = resolvedThumb,
        seenAt = if (state != null) state.seenAt else item.seenAt,
        dismissedAt = if (state != null) state.dismissedAt else item.dismissedAt,
        linkedEntryId = linkedId,
        isInQueue = linkedId != null && linkedId in dedup.inQueueEntryIds,
        isStarred = linkedId != null && linkedId in dedup.starredEntryIds,
        isFinished = linkedId != null && linkedId in dedup.finishedEntryIds,
        linkedFeedId = linkedFeed?.feedId,
        linkedFeedTitle = linkedFeed?.feedTitle,
        linkedInboxState = linkedId?.let { dedup.inboxStateByEntryId[it] },
        linkedReadProgress = linkedId?.let { dedup.readProgressByEntryId[it] } ?: 0.0,
        isDismissedInFeed = dedup.isDismissedInFeed(linkedId),
    )
}

private data class BoardHtmlFetchResult(
    val snapshot: ExtractedWebPageSnapshot? = null,
    val fetchError: String? = null,
)

@Suppress("LongParameterList")
internal suspend fun loadBoardItemReaderContent(
    dao: RocheDao,
    publicWebFetcher: PublicWebFetcher,
    adapterRegistry: BoardAdapterRegistry,
    readerCache: BoardReaderHtmlCache,
    board: BoardEntity,
    externalId: String,
    fallbackItem: BoardItemView?,
    forceRefresh: Boolean = false,
    writeLock: DbWriteLock? = null,
): BoardReaderContent? {
    val item =
        resolveBoardItemForAction(dao, adapterRegistry, board, externalId, fallbackItem)
            ?: return null
    val discussions = resolveBoardItemDiscussions(dao, board, item)
    if (item.isSelfPost) {
        return buildSelfPostBoardReaderContent(board.id, item, discussions)
    }
    val linkedEntryId = item.linkedEntryId
    val linkedEntry = linkedEntryId?.let { dao.getEntryById(it) }
    val linkedContent = linkedEntryId?.let { dao.getEntryContentById(it) }
    val rawLinkedHtml = linkedContent?.contentHtml?.takeIf { it.isNotBlank() }
    val isPaper =
        isArxivPaperUrl(item.url) ||
            linkedEntry?.kind.equals(EntryKind.PAPER.wireValue, ignoreCase = true)
    val demotedLinkedAbstract =
        extractDemotedPaperAbstract(rawLinkedHtml, isPaper, linkedEntry?.summary)
    val linkedHtml = if (demotedLinkedAbstract != null) null else rawLinkedHtml
    if (linkedEntryId != null && linkedHtml != null) {
        return buildLinkedBoardReaderContent(
            dao = dao,
            boardId = board.id,
            item = item,
            linkedEntryId = linkedEntryId,
            linkedHtml = linkedHtml,
            linkedContentText = linkedContent?.contentText,
            isPaper = isPaper,
            discussions = discussions,
        )
    }
    return buildFetchedBoardReaderContent(
        dao = dao,
        writeLock = writeLock,
        publicWebFetcher = publicWebFetcher,
        readerCache = readerCache,
        boardId = board.id,
        item = item,
        isPaper = isPaper,
        discussions = discussions,
        forceRefresh = forceRefresh,
        fallbackSummary = pickRicherAbstractSummary(demotedLinkedAbstract, linkedEntry?.summary),
    )
}

private fun extractDemotedPaperAbstract(
    rawHtml: String?,
    isPaper: Boolean,
    summary: String?,
): String? =
    if (rawHtml != null && isPaper && isAbstractOnlyPaperHtml(rawHtml, summary)) {
        extractPlainTextFromHtml(rawHtml).takeIf { it.isNotBlank() }
    } else {
        null
    }

private fun pickRicherAbstractSummary(demotedAbstract: String?, existingSummary: String?): String? =
    if (demotedAbstract != null && demotedAbstract.length > existingSummary.orEmpty().length) {
        demotedAbstract
    } else {
        existingSummary ?: demotedAbstract
    }

private fun buildSelfPostBoardReaderContent(
    boardId: String,
    item: BoardItemView,
    discussions: List<DiscussionLink>,
): BoardReaderContent {
    val html = item.selfTextHtml?.takeIf { it.isNotBlank() }
    return BoardReaderContent(
        boardId = boardId,
        externalId = item.externalId,
        item = item,
        contentHtml = html,
        contentText = item.summary,
        isSelfPost = true,
        extractionFailed = html.isNullOrBlank(),
        linkedEntryId = item.linkedEntryId,
        discussions = discussions,
    )
}

@Suppress("LongParameterList")
private suspend fun buildLinkedBoardReaderContent(
    dao: RocheDao,
    boardId: String,
    item: BoardItemView,
    linkedEntryId: String,
    linkedHtml: String,
    linkedContentText: String?,
    isPaper: Boolean,
    discussions: List<DiscussionLink>,
): BoardReaderContent {
    val linkedThumb =
        resolveBoardItemTier1Thumbnail(
            url = item.url,
            linkedEntryThumbnailUrl = dao.getEntryById(linkedEntryId)?.thumbnailUrl,
        ) ?: item.thumbnailUrl
    return BoardReaderContent(
        boardId = boardId,
        externalId = item.externalId,
        item = item,
        contentHtml = linkedHtml,
        contentText = linkedContentText,
        extractedThumbnailUrl = linkedThumb,
        isSelfPost = false,
        isPaper = isPaper,
        extractionFailed = false,
        linkedEntryId = linkedEntryId,
        discussions = discussions,
    )
}

@Suppress("LongParameterList")
private suspend fun buildFetchedBoardReaderContent(
    dao: RocheDao,
    writeLock: DbWriteLock?,
    publicWebFetcher: PublicWebFetcher,
    readerCache: BoardReaderHtmlCache,
    boardId: String,
    item: BoardItemView,
    isPaper: Boolean,
    discussions: List<DiscussionLink>,
    forceRefresh: Boolean,
    fallbackSummary: String? = null,
): BoardReaderContent {
    val fetchResult =
        fetchOrGetCachedSnapshot(
            publicWebFetcher = publicWebFetcher,
            readerCache = readerCache,
            url = item.url,
            isPaper = isPaper,
            forceRefresh = forceRefresh,
        )
    val extracted = fetchResult.snapshot
    val linkedEntryId = item.linkedEntryId
    val healedHtml = extracted?.contentHtml?.takeIf { it.isNotBlank() }
    if (isPaper && linkedEntryId != null && healedHtml != null) {
        healLinkedPaperStubBestEffort(
            dao = dao,
            writeLock = writeLock,
            entryId = linkedEntryId,
            snapshot = extracted,
            bodyHtml = healedHtml,
        )
    }
    val resolvedThumb =
        validateUsablePreviewThumbnail(extracted?.thumbnailUrl)
            ?: validateUsablePreviewThumbnail(item.thumbnailUrl)
            ?: youtubeThumbnailUrl(item.url)
    return BoardReaderContent(
        boardId = boardId,
        externalId = item.externalId,
        item = item,
        contentHtml = healedHtml,
        contentText = null,
        extractedSummary = extracted?.summary ?: fallbackSummary,
        extractedThumbnailUrl = resolvedThumb,
        isSelfPost = false,
        isPaper = isPaper,
        extractionFailed = healedHtml.isNullOrBlank(),
        fetchError = fetchResult.fetchError,
        linkedEntryId = linkedEntryId,
        discussions = discussions,
    )
}

private suspend fun healLinkedPaperStubBestEffort(
    dao: RocheDao,
    writeLock: DbWriteLock?,
    entryId: String,
    snapshot: ExtractedWebPageSnapshot,
    bodyHtml: String,
) {
    val plainText =
        withContext(Dispatchers.Default) {
            extractPlainTextFromHtml(bodyHtml)
                .takeIf { it.isNotEmpty() }
                ?.take(MAX_SQLITE_TEXT_CHARS)
        }
    val applyHeal: suspend () -> Unit = {
        val latest = dao.getItemById(entryId)
        if (latest != null && !hasFullPaperReaderHtml(latest.contentHtml, latest.summary)) {
            dao.saveFetchedArticleInTx(
                entryId = entryId,
                bodyHtml = bodyHtml,
                extractedText = plainText,
                title = snapshot.title,
                author = snapshot.author,
                summary = snapshot.summary,
                thumbnailUrl = snapshot.thumbnailUrl,
                overwriteText = true,
                markDirty = false,
            )
        }
    }
    runSuspendCatching {
        if (writeLock != null) {
            writeLock.withWriteTx(dao, DbWritePriority.BACKGROUND) { applyHeal() }
        } else {
            applyHeal()
        }
    }
}

private suspend fun fetchOrGetCachedSnapshot(
    publicWebFetcher: PublicWebFetcher,
    readerCache: BoardReaderHtmlCache,
    url: String,
    isPaper: Boolean,
    forceRefresh: Boolean,
): BoardHtmlFetchResult {
    if (forceRefresh) {
        readerCache.remove(url)
    }
    val extractable = isExtractableBoardHtmlUrl(url) || extractArxivIdentifier(url) != null
    val cached =
        if (extractable) {
            readerCache.get(url)?.takeUnless {
                isPaper && isAbstractOnlyPaperHtml(it.contentHtml, it.summary)
            }
        } else {
            null
        }
    return when {
        !extractable -> BoardHtmlFetchResult()
        cached != null -> BoardHtmlFetchResult(snapshot = cached)
        else -> fetchAndExtractBoardHtml(publicWebFetcher, readerCache, url, isPaper)
    }
}

private suspend fun fetchAndExtractBoardHtml(
    publicWebFetcher: PublicWebFetcher,
    readerCache: BoardReaderHtmlCache,
    url: String,
    isPaper: Boolean,
): BoardHtmlFetchResult {
    val arxivId = extractArxivIdentifier(url)
    if (arxivId != null) {
        val outcome = fetchArxivPaperSnapshotForBoard(publicWebFetcher, arxivId)
        val snap = outcome.snapshot
        if (snap != null && !snap.contentHtml.isNullOrBlank()) {
            readerCache.put(url, snap)
        }
        val errMsg =
            outcome.fetchError?.let {
                formatBoardFetchError(
                    error = it,
                    defaultMessage = "Network error while loading paper",
                )
            }
        return BoardHtmlFetchResult(snapshot = snap, fetchError = errMsg)
    }
    val fetchResult = publicWebFetcher.fetchHtml(url)
    val failure = fetchResult.exceptionOrNull()
    if (failure != null) {
        return BoardHtmlFetchResult(
            fetchError =
                formatBoardFetchError(
                    error = failure,
                    defaultMessage = "Network error while loading article",
                )
        )
    }
    val rawHtml = fetchResult.getOrNull().orEmpty()
    val snapshot = withContext(Dispatchers.Default) { extractWebPageSnapshot(rawHtml, url) }
    val isAbstractStub = isPaper && isAbstractOnlyPaperHtml(snapshot.contentHtml, snapshot.summary)
    if (isAbstractStub) {
        return BoardHtmlFetchResult(snapshot = snapshot.copy(contentHtml = null))
    }
    if (!snapshot.contentHtml.isNullOrBlank()) {
        readerCache.put(url, snapshot)
    }
    return BoardHtmlFetchResult(snapshot = snapshot)
}

private suspend fun resolveBoardItemDiscussions(
    dao: RocheDao,
    board: BoardEntity,
    item: BoardItemView,
): List<DiscussionLink> {
    val itemDiscussion =
        item.discussionUrl?.let(::sanitizeHttpUrl)?.let { cleanUrl ->
            val extId =
                if (board.adapterType == SCHEME_HACKER_NEWS) {
                    extractHackerNewsItemId(item.externalId) ?: item.externalId
                } else {
                    item.externalId
                }
            DiscussionLink(
                source = board.adapterType,
                url = cleanUrl,
                externalId = extId,
                label = externalIdentifierLabel(board.adapterType),
            )
        }
    val linkedDiscussions =
        item.linkedEntryId?.let { entryId ->
            val entry = dao.getEntryById(entryId)
            val hnIdent =
                dao.getIdentifiersForEntry(entryId)
                    .firstOrNull { it.scheme == SCHEME_HACKER_NEWS }
                    ?.value
            extractDiscussionsForEntry(entry?.metadataJson, hnIdent)
        } ?: emptyList()
    return mergeDiscussionLinkLists(linkedDiscussions, listOfNotNull(itemDiscussion))
}
