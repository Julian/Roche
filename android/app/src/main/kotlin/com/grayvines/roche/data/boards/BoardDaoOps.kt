@file:Suppress("TooManyFunctions")

package com.grayvines.roche.data.boards

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.DiscussionLink
import com.grayvines.roche.core.SCHEME_ARXIV
import com.grayvines.roche.core.SCHEME_HACKER_NEWS
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ITEM
import com.grayvines.roche.core.TOMBSTONE_TYPE_BOARD
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.boardNaturalKey
import com.grayvines.roche.core.canonicalArxivAbstractUrl
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.canonicalizeUrlMatchKey
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.decodeCreatorsJson
import com.grayvines.roche.core.deterministicBoardId
import com.grayvines.roche.core.deterministicItemId
import com.grayvines.roche.core.encodeCreatorsJson
import com.grayvines.roche.core.externalIdentifierLabel
import com.grayvines.roche.core.extractArxivIdentifier
import com.grayvines.roche.core.extractHackerNewsItemId
import com.grayvines.roche.core.extractYearPrefix
import com.grayvines.roche.core.extractYoutubeVideoId
import com.grayvines.roche.core.inferContentTypeWireValue
import com.grayvines.roche.core.isArxivPaperUrl
import com.grayvines.roche.core.isEntryUserEdited
import com.grayvines.roche.core.isSyncableItemUrl
import com.grayvines.roche.core.itemNaturalKey
import com.grayvines.roche.core.mergeDiscussionIntoMetadata
import com.grayvines.roche.core.newerIsoTimestamp
import com.grayvines.roche.core.normalizeTagName
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.core.resolveArticleDuration
import com.grayvines.roche.core.sanitizeHttpUrl
import com.grayvines.roche.data.catalog.addCollectionMemberInDao
import com.grayvines.roche.data.catalog.appendConsumptionInDao
import com.grayvines.roche.data.catalog.ensureWantCollectionInDao
import com.grayvines.roche.data.catalog.logFeedItemConsumedInDao
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemStateEntity
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.LIST_PREVIEW_HTML_CHARS
import com.grayvines.roche.data.local.LIST_PREVIEW_SUMMARY_CHARS
import com.grayvines.roche.data.local.MAX_SQLITE_HTML_CHARS
import com.grayvines.roche.data.local.MAX_SQLITE_SUMMARY_CHARS
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.local.attachTagsLocally
import com.grayvines.roche.data.local.deleteMemberWithTombstoneInTx
import com.grayvines.roche.data.local.ensureStarredSpecExists
import com.grayvines.roche.data.local.ensureWantToReadSpecExists
import com.grayvines.roche.data.local.followMergedIdInDao
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.BoardOrderMode
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Locale

private const val SCHEME_URL = "url"
private const val EMPTY_CREATORS_JSON = "[]"
private const val INBOX_STATE_NONE = "none"
private const val INBOX_STATE_UNREAD = "unread"
private const val INBOX_STATE_DISMISSED = "dismissed"

internal data class BoardPromoteCommitResult(
    val result: BoardPromoteResult,
    val needsHtmlEnrichment: Boolean,
)

@Suppress("LongParameterList")
internal data class BoardPromoteParams(
    val board: BoardEntity,
    val item: BoardItemView,
    val action: BoardPromoteAction,
    val extractedHtml: String? = null,
    val extractedSummary: String? = null,
    val extractedAuthors: List<String> = emptyList(),
    val extractedPublishedAt: String? = null,
    val extractedReleaseYear: Int? = null,
    val extractedThumbnailUrl: String? = null,
    val notes: String? = null,
    val tagName: String? = null,
    val listId: String? = null,
    val nodeId: String = DEFAULT_LOCAL_HLC_NODE,
)

@Suppress("LongParameterList")
internal suspend fun RocheDao.createOrReactivateBoardInTx(
    adapterType: BoardAdapterType,
    sourceKey: String,
    sourceUrl: String,
    sourceConfigJson: String,
    title: String?,
    defaultTitle: String,
    orderMode: String,
    pollInterval: Int,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
): BoardEntity {
    require(pollInterval > 0) { "Poll interval must be positive" }
    val explicitTitle = title?.trim()?.takeIf { it.isNotEmpty() }
    val normAdapter = adapterType.wireValue
    val normSourceKey = sourceKey.trim().lowercase()
    val natKey = boardNaturalKey(normAdapter, normSourceKey)
    val detId = deterministicBoardId(normAdapter, normSourceKey)
    val nowIso = nowUtcIso()
    val hlc = PersistedHlcClock.tickInTx(this, nodeId)
    val existing = getBoardBySourceKey(normAdapter, normSourceKey) ?: getBoardById(detId)
    val resolvedTitle =
        explicitTitle ?: existing?.title?.takeIf { it.isNotBlank() } ?: defaultTitle.trim()
    require(resolvedTitle.isNotEmpty()) { "Board title cannot be empty" }
    val targetId = existing?.id ?: detId
    deleteTombstone(TOMBSTONE_TYPE_BOARD, natKey)
    deleteTombstone(TOMBSTONE_TYPE_BOARD, targetId)
    val entity =
        buildBoardEntityForCreate(
            existing = existing,
            targetId = targetId,
            adapterType = normAdapter,
            sourceKey = normSourceKey,
            sourceUrl = sourceUrl,
            sourceConfigJson = sourceConfigJson,
            title = resolvedTitle,
            orderMode = orderMode,
            pollInterval = pollInterval,
            nowIso = nowIso,
            hlc = hlc,
        )
    upsertBoard(entity)
    return entity
}

@Suppress("LongParameterList")
private fun buildBoardEntityForCreate(
    existing: BoardEntity?,
    targetId: String,
    adapterType: String,
    sourceKey: String,
    sourceUrl: String,
    sourceConfigJson: String,
    title: String,
    orderMode: String,
    pollInterval: Int,
    nowIso: String,
    hlc: String,
): BoardEntity =
    if (existing != null) {
        existing.copy(
            sourceUrl = sourceUrl,
            sourceConfigJson = sourceConfigJson,
            title = title,
            orderMode = orderMode,
            pollInterval = pollInterval,
            isActive = true,
            lastError = null,
            lastErrorBy = null,
            consecutiveFailures = 0,
            updatedAt = nowIso,
            hlc = hlc,
            isLocalDirty = true,
        )
    } else {
        BoardEntity(
            id = targetId,
            adapterType = adapterType,
            sourceKey = sourceKey,
            sourceUrl = sourceUrl,
            sourceConfigJson = sourceConfigJson,
            title = title,
            orderMode = orderMode,
            pollInterval = pollInterval,
            isActive = true,
            createdAt = nowIso,
            updatedAt = nowIso,
            hlc = hlc,
            isLocalDirty = true,
        )
    }

@Suppress("LongParameterList")
internal suspend fun RocheDao.updateBoardConfigInTx(
    boardId: String,
    title: String? = null,
    pollInterval: Int? = null,
    isActive: Boolean? = null,
    orderMode: BoardOrderMode? = null,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
): BoardEntity {
    val existing = getBoardById(boardId) ?: error("Board not found: $boardId")
    val nextTitle = title?.trim()?.takeIf { it.isNotEmpty() } ?: existing.title
    val nextInterval = pollInterval ?: existing.pollInterval
    require(nextInterval > 0) { "Poll interval must be positive" }
    val nextActive = isActive ?: existing.isActive
    val reactivating = !existing.isActive && nextActive
    val nowIso = nowUtcIso()
    val hlc = PersistedHlcClock.tickInTx(this, nodeId)
    val updated =
        existing.copy(
            title = nextTitle,
            orderMode = orderMode?.wireValue ?: existing.orderMode,
            pollInterval = nextInterval,
            isActive = nextActive,
            lastError = if (reactivating) null else existing.lastError,
            lastErrorBy = if (reactivating) null else existing.lastErrorBy,
            consecutiveFailures = if (reactivating) 0 else existing.consecutiveFailures,
            updatedAt = nowIso,
            hlc = hlc,
            isLocalDirty = true,
        )
    upsertBoard(updated)
    return updated
}

internal suspend fun RocheDao.deleteBoardWithTombstonesInTx(
    boardId: String,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
): String? {
    val existing = getBoardById(boardId) ?: return null
    val nowIso = nowUtcIso()
    val hlc = PersistedHlcClock.tickInTx(this, nodeId)
    val natKey = boardNaturalKey(existing.adapterType, existing.sourceKey)
    upsertTombstone(
        TombstoneEntity(
            entityType = TOMBSTONE_TYPE_BOARD,
            naturalKey = natKey,
            deletedAt = nowIso,
            hlc = hlc,
            isLocalDirty = true,
        )
    )
    upsertTombstone(
        TombstoneEntity(
            entityType = TOMBSTONE_TYPE_BOARD,
            naturalKey = existing.id,
            deletedAt = nowIso,
            hlc = hlc,
            isLocalDirty = true,
        )
    )
    deleteBoardById(existing.id)
    return existing.title
}

internal suspend fun RocheDao.markBoardItemSeenInTx(
    boardId: String,
    externalId: String,
    itemFetchedAt: String? = null,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
): Boolean {
    if (getBoardById(boardId) == null) return false
    val existing = getBoardItemState(boardId, externalId)
    if (!existing?.seenAt.isNullOrBlank()) return false
    val nowIso = nowUtcIso()
    val hlc = PersistedHlcClock.tickInTx(this, nodeId)
    val dbItemFetchedAt = itemFetchedAt ?: getBoardItem(boardId, externalId)?.fetchedAt
    val lastSeen =
        newerIsoTimestamp(existing?.lastSeenInSnapshotAt, dbItemFetchedAt)
            ?: existing?.lastSeenInSnapshotAt
            ?: nowIso
    upsertBoardItemState(
        BoardItemStateEntity(
            boardId = boardId,
            externalId = externalId,
            seenAt = nowIso,
            dismissedAt = existing?.dismissedAt,
            lastSeenInSnapshotAt = lastSeen,
            updatedAt = nowIso,
            hlc = hlc,
            isLocalDirty = true,
        )
    )
    return true
}

@Suppress("LongParameterList")
internal suspend fun RocheDao.setBoardItemDismissedInTx(
    boardId: String,
    externalId: String,
    dismissed: Boolean,
    itemFetchedAt: String? = null,
    fallbackUrl: String? = null,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
): Boolean {
    if (getBoardById(boardId) == null) return false
    val existing = getBoardItemState(boardId, externalId)
    val linkedFeeds = resolveBoardLinkedFeedsInTx(boardId, externalId, fallbackUrl)
    val hasUnreadFeed = linkedFeeds.any {
        it.inboxState.equals(INBOX_STATE_UNREAD, ignoreCase = true)
    }
    val dismissedInFeed =
        !hasUnreadFeed &&
            linkedFeeds.any {
                it.inboxState.equals(INBOX_STATE_DISMISSED, ignoreCase = true) && !it.isFinished
            }
    val currentlyDismissed = !existing?.dismissedAt.isNullOrBlank() || dismissedInFeed
    if (currentlyDismissed == dismissed) return false
    val nowIso = nowUtcIso()
    val hlc = PersistedHlcClock.tickInTx(this, nodeId)
    val dbItemFetchedAt = itemFetchedAt ?: getBoardItem(boardId, externalId)?.fetchedAt
    val lastSeen =
        newerIsoTimestamp(existing?.lastSeenInSnapshotAt, dbItemFetchedAt)
            ?: existing?.lastSeenInSnapshotAt
            ?: nowIso
    upsertBoardItemState(
        BoardItemStateEntity(
            boardId = boardId,
            externalId = externalId,
            seenAt = if (dismissed) existing?.seenAt ?: nowIso else existing?.seenAt,
            dismissedAt = if (dismissed) nowIso else null,
            lastSeenInSnapshotAt = lastSeen,
            updatedAt = nowIso,
            hlc = hlc,
            isLocalDirty = true,
        )
    )
    syncFeedDismissalFromBoardInTx(
        linkedFeeds = linkedFeeds,
        dismissed = dismissed,
        nowIso = nowIso,
        nodeId = nodeId,
    )
    return true
}

internal suspend fun pruneExpiredBoardStatesInDao(
    dao: RocheDao,
    nowInstant: Instant = Instant.now(),
): Int {
    val cutoffIso = nowInstant.minus(BOARD_STATE_GRACE_HOURS, ChronoUnit.HOURS).toString()
    return dao.pruneExpiredBoardItemStates(cutoffIso)
}

internal suspend fun collectDedupEntryIdsInDao(
    dao: RocheDao,
    url: String,
    hackerNewsExternalId: String? = null,
): List<String> {
    val cleanUrl = url.trim()
    val targetUrl = canonicalArxivAbstractUrl(cleanUrl) ?: cleanUrl
    val arxivId = targetUrl.takeIf { it.isNotEmpty() }?.let(::extractArxivIdentifier)
    val canonUrl = canonicalizeSyncUrl(targetUrl)
    val hnDigits = hackerNewsExternalId?.let(::extractHackerNewsItemId)
    val matchKey = canonicalizeUrlMatchKey(targetUrl)

    val candidateIds = LinkedHashSet<String>()
    lookupActiveByIdent(dao, SCHEME_ARXIV, arxivId)?.let(candidateIds::add)
    lookupActiveByIdent(dao, SCHEME_URL, canonUrl)?.let(candidateIds::add)
    lookupActiveByIdent(dao, SCHEME_HACKER_NEWS, hnDigits)?.let(candidateIds::add)
    if (canonUrl.isNotEmpty()) {
        resolveActiveEntryId(dao, deterministicItemId(null, targetUrl))?.let(candidateIds::add)
    }
    if (!matchKey.isNullOrBlank()) {
        for (entry in dao.getEntriesByUrlMatchKeys(listOf(matchKey))) {
            if (entry.mergedIntoId.isNullOrBlank() && entry.kind !in BOARD_DEDUP_CONTAINER_KINDS) {
                candidateIds.add(entry.id)
            }
        }
    }
    return candidateIds.toList()
}

internal suspend fun resolveDedupEntryIdInDao(
    dao: RocheDao,
    url: String,
    hackerNewsExternalId: String? = null,
): String? {
    val candidateIds = collectDedupEntryIdsInDao(dao, url, hackerNewsExternalId)
    return pickBestDedupEntryInDao(dao, candidateIds)
}

internal suspend fun findBestEntryByMatchKeyInDao(
    dao: RocheDao,
    matchKey: String,
): String? {
    if (matchKey.isBlank()) return null
    val ids =
        dao.getEntriesByUrlMatchKeys(listOf(matchKey))
            .filter { it.mergedIntoId.isNullOrBlank() && it.kind !in BOARD_DEDUP_CONTAINER_KINDS }
            .map { it.id }
    return pickBestDedupEntryInDao(dao, ids)
}

internal suspend fun pickBestDedupEntryInDao(
    dao: RocheDao,
    candidateIds: List<String>,
): String? {
    if (candidateIds.isEmpty()) return null
    val candidates =
        dao.getEntriesByIds(candidateIds).filter {
            it.mergedIntoId.isNullOrBlank() && it.kind !in BOARD_DEDUP_CONTAINER_KINDS
        }
    if (candidates.isEmpty()) return null
    if (candidates.size == 1) return candidates.first().id
    val ids = candidates.map { it.id }
    val feedIds = dao.getAllFeedSources().mapTo(HashSet()) { it.collectionId }
    val feedEntryIds =
        dao.getMembershipsByEntryIds(ids)
            .filter { it.collectionId in feedIds }
            .mapTo(HashSet()) { it.entryId }
    val consumedEntryIds = dao.getConsumedLogsForEntries(ids).mapTo(HashSet()) { it.entryId }
    val unreadEntryIds =
        dao.getEntryStatesByIds(ids)
            .filter { it.inboxState == INBOX_STATE_UNREAD }
            .mapTo(HashSet()) { it.entryId }
    return candidates
        .minWithOrNull(
            compareBy<EntryEntity>(
                {
                    entryDedupRank(
                        inFeed = it.id in feedEntryIds,
                        isFinished = it.id in consumedEntryIds,
                        isUnread = it.id in unreadEntryIds,
                    )
                },
                { it.createdAt },
                { it.id },
            )
        )
        ?.id
}

private suspend fun lookupActiveByIdent(
    dao: RocheDao,
    scheme: String,
    value: String?,
): String? =
    value
        ?.takeIf { it.isNotEmpty() }
        ?.let { resolveActiveEntryId(dao, dao.getEntryIdByIdentifier(scheme, it)) }

private suspend fun resolveActiveEntryId(
    dao: RocheDao,
    candidateId: String?,
): String? {
    val raw = candidateId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val resolvedId = followMergedIdInDao(dao, raw) ?: return null
    val entry = dao.getEntryById(resolvedId) ?: return null
    return resolvedId.takeIf { entry.kind !in BOARD_DEDUP_CONTAINER_KINDS }
}

internal suspend fun RocheDao.promoteBoardItemInTx(
    params: BoardPromoteParams
): BoardPromoteCommitResult {
    val item = params.item
    val board = params.board
    val nowIso = nowUtcIso()
    val hlc = PersistedHlcClock.tickInTx(this, params.nodeId)
    val isSyncable = isSyncableItemUrl(item.url)
    val hnDigits =
        item.externalId
            .takeIf { board.adapterType == SCHEME_HACKER_NEWS }
            ?.let(::extractHackerNewsItemId)
    val discussionLink = buildBoardDiscussionLink(board.adapterType, item, hnDigits)
    val existingEntry = resolveDedupEntryIdInDao(this, item.url, hnDigits)?.let { getEntryById(it) }

    val (entryId, entryTitle, needsEnrichment) =
        if (existingEntry != null) {
            updatePromotedEntryInTx(
                existingEntry,
                params,
                discussionLink,
                hnDigits,
                nowIso,
                hlc,
                isSyncable,
            )
        } else {
            createNewPromotedEntryInTx(
                params,
                discussionLink,
                hnDigits,
                nowIso,
                hlc,
                isSyncable,
            )
        }

    val queueTitle =
        applyBoardPromoteActionInTx(
            entryId = entryId,
            params = params,
            nowIso = nowIso,
            hlc = hlc,
            isSyncable = isSyncable,
        )
    markBoardItemSeenInTx(
        boardId = board.id,
        externalId = item.externalId,
        itemFetchedAt = item.fetchedAt.takeIf { it.isNotBlank() },
        nodeId = params.nodeId,
    )
    return BoardPromoteCommitResult(
        result =
            BoardPromoteResult(
                entryId = entryId,
                action = params.action,
                title = entryTitle,
                wasExistingEntry = existingEntry != null,
                queueTitle = queueTitle,
            ),
        needsHtmlEnrichment = needsEnrichment,
    )
}

private fun buildBoardDiscussionLink(
    adapterType: String,
    item: BoardItemView,
    hnDigits: String?,
): DiscussionLink? {
    val discussionUrl = item.discussionUrl?.trim()?.let(::sanitizeHttpUrl) ?: return null
    return DiscussionLink(
        source = adapterType,
        url = discussionUrl,
        externalId = hnDigits ?: item.externalId.trim().takeIf { it.isNotEmpty() },
        label = externalIdentifierLabel(adapterType),
    )
}

@Suppress("LongParameterList")
private suspend fun RocheDao.updatePromotedEntryInTx(
    existing: EntryEntity,
    params: BoardPromoteParams,
    discussionLink: DiscussionLink?,
    hnDigits: String?,
    nowIso: String,
    hlc: String,
    isSyncable: Boolean,
): Triple<String, String, Boolean> {
    val targetUrl = canonicalArxivAbstractUrl(params.item.url) ?: params.item.url
    val updated =
        mergePromotedEntryMetadata(
            existing = existing,
            params = params,
            discussionLink = discussionLink,
            nowIso = nowIso,
            hlc = hlc,
            isSyncable = isSyncable,
        )
    deleteTombstone(TOMBSTONE_ENTITY_ENTRY, existing.id)
    upsertEntry(updated)
    attachPromotedIdentsInTx(existing.id, targetUrl, hnDigits)
    val htmlCandidate =
        (params.extractedHtml ?: params.item.selfTextHtml)
            ?.takeIf { it.isNotBlank() }
            ?.take(MAX_SQLITE_HTML_CHARS)
    val existingContent = getEntryContentById(existing.id)
    val needsEnrichment =
        upsertPromotedContentInTx(
            entryId = existing.id,
            existingContent = existingContent,
            params = params,
            targetUrl = targetUrl,
            htmlCandidate = htmlCandidate,
            entry = updated,
        )
    return Triple(existing.id, updated.title, needsEnrichment)
}

@Suppress("LongParameterList")
private fun mergePromotedEntryMetadata(
    existing: EntryEntity,
    params: BoardPromoteParams,
    discussionLink: DiscussionLink?,
    nowIso: String,
    hlc: String,
    isSyncable: Boolean,
): EntryEntity {
    val mergedMetadata =
        if (discussionLink != null) {
            mergeDiscussionIntoMetadata(existing.metadataJson, discussionLink)
        } else {
            existing.metadataJson
        }
    val nextCreators = resolvePromotedCreatorsJson(existing, params)
    val extractedPub = params.extractedPublishedAt?.trim()?.takeIf { it.isNotEmpty() }
    val nextPublishedAt =
        existing.publishedAt?.takeIf { it.isNotBlank() }
            ?: extractedPub
            ?: params.item.publishedAt?.takeIf { params.item.isSelfPost && it.isNotBlank() }
    val nextReleaseYear =
        existing.releaseYear ?: params.extractedReleaseYear ?: extractYearPrefix(nextPublishedAt)
    val nextSummary =
        existing.summary?.takeIf { it.isNotBlank() }
            ?: (params.extractedSummary ?: params.item.summary)?.take(MAX_SQLITE_SUMMARY_CHARS)
    val nextThumb =
        existing.thumbnailUrl?.takeIf { it.isNotBlank() }
            ?: sanitizeHttpUrl(params.extractedThumbnailUrl)
    return existing.copy(
        creatorsJson = nextCreators,
        publishedAt = nextPublishedAt,
        releaseYear = nextReleaseYear,
        summary = nextSummary,
        thumbnailUrl = nextThumb,
        metadataJson = mergedMetadata,
        updatedAt = nowIso,
        hlc = hlc,
        isLocalDirty = isSyncable || existing.isLocalDirty,
    )
}

private fun resolvePromotedCreatorsJson(existing: EntryEntity, params: BoardPromoteParams): String {
    val cleanAuthors = normalizeExtractedAuthors(params.extractedAuthors)
    val scrubPolluted =
        !params.item.isSelfPost &&
            !isEntryUserEdited(existing.metadataJson) &&
            isSubmitterPollutedCreators(existing.creatorsJson, params.item.author)
    val isMissingCreators =
        existing.creatorsJson == EMPTY_CREATORS_JSON || existing.creatorsJson.isBlank()
    return when {
        scrubPolluted -> encodeCreatorsJson(cleanAuthors)
        isMissingCreators && cleanAuthors.isNotEmpty() -> encodeCreatorsJson(cleanAuthors)
        else -> existing.creatorsJson
    }
}

private fun normalizeExtractedAuthors(rawAuthors: List<String>): List<String> =
    rawAuthors.map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase(Locale.ROOT) }

private fun isSubmitterPollutedCreators(creatorsJson: String, submitter: String?): Boolean {
    val target = submitter?.trim().orEmpty()
    if (target.isEmpty() || creatorsJson.isBlank() || creatorsJson == EMPTY_CREATORS_JSON) {
        return false
    }
    val existing = decodeCreatorsJson(creatorsJson)
    return existing.size == 1 && existing.first().trim().equals(target, ignoreCase = true)
}

@Suppress("LongParameterList")
private suspend fun RocheDao.createNewPromotedEntryInTx(
    params: BoardPromoteParams,
    discussionLink: DiscussionLink?,
    hnDigits: String?,
    nowIso: String,
    hlc: String,
    isSyncable: Boolean,
): Triple<String, String, Boolean> {
    val item = params.item
    val targetUrl = canonicalArxivAbstractUrl(item.url) ?: item.url
    val entry = buildNewPromotedEntry(params, targetUrl, discussionLink, nowIso, hlc, isSyncable)
    deleteTombstone(TOMBSTONE_ENTITY_ITEM, itemNaturalKey(null, targetUrl))
    if (targetUrl != item.url) {
        deleteTombstone(TOMBSTONE_ENTITY_ITEM, itemNaturalKey(null, item.url))
    }
    deleteTombstone(TOMBSTONE_ENTITY_ENTRY, entry.id)
    upsertEntry(entry)
    attachPromotedIdentsInTx(entry.id, targetUrl, hnDigits)
    val htmlCandidate =
        (params.extractedHtml ?: item.selfTextHtml)
            ?.takeIf { it.isNotBlank() }
            ?.take(MAX_SQLITE_HTML_CHARS)
    val needsEnrichment =
        upsertPromotedContentInTx(
            entryId = entry.id,
            existingContent = null,
            params = params,
            targetUrl = targetUrl,
            htmlCandidate = htmlCandidate,
            entry = entry,
        )
    // Promoted board items NEVER enter Feed Inbox (`inboxState = "none"`).
    val isFinish = params.action == BoardPromoteAction.FINISH
    upsertEntryState(
        EntryStateEntity(
            entryId = entry.id,
            inboxState = INBOX_STATE_NONE,
            readAt = if (isFinish) nowIso else null,
            progress = if (isFinish) 1.0 else 0.0,
            interactionUpdatedAt = nowIso,
            updatedAt = nowIso,
            isCachedOffline = false,
            hlc = hlc,
            isLocalDirty = isSyncable,
        )
    )
    return Triple(entry.id, entry.title, needsEnrichment)
}

@Suppress("LongParameterList")
private fun buildNewPromotedEntry(
    params: BoardPromoteParams,
    targetUrl: String,
    discussionLink: DiscussionLink?,
    nowIso: String,
    hlc: String,
    isSyncable: Boolean,
): EntryEntity {
    val item = params.item
    val entryKind = classifyBoardItemEntryKind(targetUrl)
    val creators = normalizeExtractedAuthors(params.extractedAuthors)
    val entryId = deterministicItemId(null, targetUrl)
    val metadataJson =
        if (discussionLink != null) mergeDiscussionIntoMetadata("{}", discussionLink) else "{}"
    val summary =
        (params.extractedSummary ?: item.summary)
            ?.takeIf { it.isNotBlank() }
            ?.take(MAX_SQLITE_SUMMARY_CHARS)
    val extractedPub = params.extractedPublishedAt?.trim()?.takeIf { it.isNotEmpty() }
    val publishedAt =
        extractedPub ?: item.publishedAt?.takeIf { item.isSelfPost && it.isNotBlank() }
    val releaseYear = params.extractedReleaseYear ?: extractYearPrefix(publishedAt)
    return EntryEntity(
        id = entryId,
        kind = entryKind.wireValue,
        title = item.title.trim().ifEmpty { targetUrl },
        creatorsJson = encodeCreatorsJson(creators),
        url = targetUrl,
        publishedAt = publishedAt,
        releaseYear = releaseYear,
        summary = summary,
        thumbnailUrl = sanitizeHttpUrl(params.extractedThumbnailUrl),
        metadataJson = metadataJson,
        mergedIntoId = null,
        createdAt = nowIso,
        updatedAt = nowIso,
        hlc = hlc,
        isLocalDirty = isSyncable,
    )
}

private suspend fun RocheDao.attachPromotedIdentsInTx(
    entryId: String,
    url: String,
    hnDigits: String?,
) {
    val rows = buildList {
        val canonUrl = canonicalizeSyncUrl(url)
        if (canonUrl.isNotEmpty()) {
            add(EntryIdentifierEntity(SCHEME_URL, canonUrl, entryId))
        }
        extractArxivIdentifier(url)?.let { arxiv ->
            add(EntryIdentifierEntity(SCHEME_ARXIV, arxiv, entryId))
        }
        if (hnDigits != null) {
            add(EntryIdentifierEntity(SCHEME_HACKER_NEWS, hnDigits, entryId))
        }
    }
    if (rows.isNotEmpty()) {
        insertEntryIdentifiersIgnore(rows)
    }
}

@Suppress("LongParameterList")
private suspend fun RocheDao.upsertPromotedContentInTx(
    entryId: String,
    existingContent: EntryContentEntity?,
    params: BoardPromoteParams,
    targetUrl: String,
    htmlCandidate: String?,
    entry: EntryEntity,
): Boolean {
    val contentType = existingContent?.contentType ?: inferContentTypeWireValue(targetUrl)
    val resolvedType = ContentType.fromWireValue(contentType)
    val effectiveHtml = existingContent?.contentHtml?.takeIf { it.isNotBlank() } ?: htmlCandidate
    val summary = entry.summary
    val duration =
        resolveArticleDuration(
            existingDuration = existingContent?.duration,
            isArticle = resolvedType == ContentType.ARTICLE,
            hasExtendedContent =
                effectiveHtml.orEmpty().length > LIST_PREVIEW_HTML_CHARS ||
                    summary.orEmpty().length > LIST_PREVIEW_SUMMARY_CHARS,
            fallbackTextSource = existingContent?.contentText ?: effectiveHtml ?: summary.orEmpty(),
        )
    val fallbackTitle =
        existingContent?.fallbackFeedTitle
            ?: params.item.domain?.takeIf { it.isNotBlank() }
            ?: params.board.title
    if (existingContent == null || effectiveHtml != existingContent.contentHtml) {
        upsertEntryContent(
            EntryContentEntity(
                entryId = entryId,
                contentType = contentType,
                contentText = existingContent?.contentText,
                contentHtml = effectiveHtml,
                audioUrl = existingContent?.audioUrl,
                duration = duration,
                thumbnailMediaId = existingContent?.thumbnailMediaId,
                fallbackFeedTitle = fallbackTitle,
            )
        )
    }
    return needsPromotedContentEnrichment(
        isSelfPost = params.item.isSelfPost,
        resolvedType = resolvedType,
        targetUrl = targetUrl,
        effectiveHtml = effectiveHtml,
        entry = entry,
    )
}

private fun needsPromotedContentEnrichment(
    isSelfPost: Boolean,
    resolvedType: ContentType,
    targetUrl: String,
    effectiveHtml: String?,
    entry: EntryEntity,
): Boolean {
    if (isSelfPost) return false
    val needsVideoMetadata =
        resolvedType == ContentType.VIDEO &&
            (entry.creatorsJson == EMPTY_CREATORS_JSON ||
                entry.creatorsJson.isBlank() ||
                entry.publishedAt.isNullOrBlank())
    return needsVideoMetadata ||
        effectiveHtml.isNullOrBlank() &&
            (isExtractableBoardHtmlUrl(targetUrl) || resolvedType == ContentType.PDF)
}

@Suppress("LongParameterList")
private suspend fun RocheDao.applyBoardPromoteActionInTx(
    entryId: String,
    params: BoardPromoteParams,
    nowIso: String,
    hlc: String,
    isSyncable: Boolean,
): String? =
    when (params.action) {
        BoardPromoteAction.QUEUE -> {
            val isVideo =
                classifyBoardItemEntryKind(params.item.url) == EntryKind.VIDEO ||
                    getEntryById(entryId)?.kind.equals(EntryKind.VIDEO.wireValue, ignoreCase = true)
            val (targetColId, targetTitle) =
                if (isVideo) {
                    val spec =
                        ensureWantCollectionInDao(
                            this,
                            EntryKind.VIDEO,
                            null,
                            nowIso,
                            params.nodeId,
                        )
                    spec.collectionId to (getEntryById(spec.collectionId)?.title ?: "Want: Videos")
                } else {
                    ensureWantToReadSpecExists(markDirty = isSyncable, nodeId = params.nodeId)
                    WANT_TO_READ_COLLECTION_ID to null
                }
            addBoardSystemCollectionInTx(targetColId, entryId, nowIso, hlc, isSyncable)
            targetTitle
        }
        BoardPromoteAction.STAR -> {
            ensureStarredSpecExists()
            addBoardSystemCollectionInTx(STARRED_COLLECTION_ID, entryId, nowIso, hlc, isSyncable)
            null
        }
        BoardPromoteAction.FINISH -> {
            finishBoardPromotedEntryInTx(entryId, params, nowIso, hlc, isSyncable)
            null
        }
        BoardPromoteAction.TAG -> {
            val cleanTag = normalizeTagName(params.tagName.orEmpty())
            require(cleanTag.isNotEmpty()) { "Tag name cannot be empty" }
            attachTagsLocally(this, entryId, listOf(cleanTag), isSyncable, params.nodeId)
            null
        }
        BoardPromoteAction.LIST -> {
            addBoardPromotedToListInTx(entryId, params, nowIso, isSyncable)
            null
        }
    }

private suspend fun RocheDao.addBoardSystemCollectionInTx(
    collectionId: String,
    entryId: String,
    nowIso: String,
    hlc: String,
    isSyncable: Boolean,
) {
    deleteTombstone(
        TOMBSTONE_ENTITY_COLLECTION_ENTRY,
        collectionEntryNaturalKey(collectionId, entryId),
    )
    upsertCollectionEntry(
        CollectionEntryEntity(
            collectionId = collectionId,
            entryId = entryId,
            position = null,
            addedAt = nowIso,
            hlc = hlc,
            isLocalDirty = isSyncable,
        )
    )
}

@Suppress("LongParameterList")
private suspend fun RocheDao.finishBoardPromotedEntryInTx(
    entryId: String,
    params: BoardPromoteParams,
    nowIso: String,
    hlc: String,
    isSyncable: Boolean,
) {
    val existingState = getEntryStateById(entryId)
    val nextInboxState =
        if (existingState?.inboxState == INBOX_STATE_UNREAD) {
            INBOX_STATE_DISMISSED
        } else {
            existingState?.inboxState ?: INBOX_STATE_NONE
        }
    upsertEntryState(
        EntryStateEntity(
            entryId = entryId,
            inboxState = nextInboxState,
            readAt = existingState?.readAt?.takeIf { it.isNotBlank() } ?: nowIso,
            progress = 1.0,
            interactionUpdatedAt = nowIso,
            updatedAt = nowIso,
            isCachedOffline = existingState?.isCachedOffline ?: false,
            hlc = hlc,
            isLocalDirty = isSyncable || existingState?.isLocalDirty == true,
        )
    )
    removeWantMembershipInTx(entryId, nowIso, hlc, isSyncable)
    val cleanNotes = params.notes?.trim()?.takeIf { it.isNotEmpty() }
    if (cleanNotes != null) {
        appendConsumptionInDao(
            dao = this,
            entryId = entryId,
            status = ConsumptionStatus.CONSUMED,
            notes = cleanNotes,
            tsIso = nowIso,
            nowIso = nowIso,
            markDirty = isSyncable,
            nodeId = params.nodeId,
        )
    } else {
        logFeedItemConsumedInDao(this, entryId, nowIso, params.nodeId)
    }
}

private suspend fun RocheDao.removeWantMembershipInTx(
    entryId: String,
    nowIso: String,
    hlc: String,
    isSyncable: Boolean,
) {
    val specsById = getAllCollectionSpecs().associateBy { it.collectionId }
    for (mem in getCollectionEntriesForEntry(entryId)) {
        val isWant =
            mem.collectionId == WANT_TO_READ_COLLECTION_ID ||
                specsById[mem.collectionId]?.let {
                    CollectionRole.fromWireValue(it.role) == CollectionRole.WANT
                } == true
        if (isWant) {
            deleteMemberWithTombstoneInTx(
                collectionId = mem.collectionId,
                entryId = entryId,
                nowIso = nowIso,
                hlc = hlc,
                recordTombstone = isSyncable,
            )
        }
    }
}

private suspend fun RocheDao.addBoardPromotedToListInTx(
    entryId: String,
    params: BoardPromoteParams,
    nowIso: String,
    isSyncable: Boolean,
) {
    val targetListId = params.listId?.trim().orEmpty()
    require(targetListId.isNotEmpty()) { "List ID cannot be empty" }
    val spec =
        getCollectionSpecById(targetListId)
            ?: throw IllegalArgumentException("List not found: $targetListId")
    addCollectionMemberInDao(
        dao = this,
        spec = spec,
        entryId = entryId,
        position = null,
        nowIso = nowIso,
        markDirty = isSyncable,
        nodeId = params.nodeId,
    )
}

internal fun classifyBoardItemEntryKind(url: String): EntryKind =
    when {
        isArxivPaperUrl(url) -> EntryKind.PAPER
        extractYoutubeVideoId(url) != null -> EntryKind.VIDEO
        else -> EntryKind.ARTICLE
    }
