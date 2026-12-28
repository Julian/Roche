package com.grayvines.roche.data

import com.grayvines.roche.core.FoundInSource
import com.grayvines.roche.core.LocalMutationNotifier
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_TITLE
import com.grayvines.roche.core.canonicalYoutubeWatchUrl
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.canonicalizeUrlMatchKey
import com.grayvines.roche.core.cleanFoundInSourceName
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.extractArxivIdentifier
import com.grayvines.roche.core.extractFoundInSources
import com.grayvines.roche.core.extractYoutubeVideoId
import com.grayvines.roche.core.isEntryUserEdited
import com.grayvines.roche.core.isSelfFoundInReference
import com.grayvines.roche.core.isSyncableItemUrl
import com.grayvines.roche.core.mergeFoundInIntoMetadata
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.core.sanitizePublicHttpUrl
import com.grayvines.roche.core.stripArxivVersion
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.ensureWantCollectionInDao
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.collectLiveRebroadcastComponent
import com.grayvines.roche.data.local.deleteItemPreservingHistory
import com.grayvines.roche.data.local.ensureWantToReadSpecExists
import com.grayvines.roche.data.local.followMergedIdInDao
import com.grayvines.roche.data.local.getLiveLinkedComponentSiblingIds
import com.grayvines.roche.media.OfflineCacheManager
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.inferContentType
import java.util.Locale

internal val NON_CONTENT_ENTRY_KINDS: Set<String> =
    setOf("collection", "publication", "channel", "podcast", "artist")

private const val WANT_VIDEOS_DEFAULT_TITLE = "Want: Videos"
private const val INBOX_STATE_NONE = "none"
private const val INBOX_STATE_UNREAD = "unread"
private const val INBOX_STATE_DISMISSED = "dismissed"
private const val IDENT_SCHEME_URL = "url"
private const val IDENT_SCHEME_ARXIV = "arxiv"
private const val CONTENT_TYPE_PDF = "pdf"
private const val RANK_CONSUMED_FEED = 0
private const val RANK_CONSUMED_MANUAL = 1
private const val RANK_UNREAD_FEED = 2
private const val RANK_OTHER_FEED = 3
private const val RANK_OTHER_MANUAL = 4

data class UrlLibraryMatch(
    val entryId: String,
    val title: String,
    val feedTitle: String?,
    val entryKind: EntryKind,
    val contentType: ContentType,
    val inQueue: Boolean,
    val isFinished: Boolean,
    val isDismissed: Boolean,
    val inInbox: Boolean,
    val isStarred: Boolean,
    val foundIn: List<FoundInSource> = emptyList(),
    val isReadable: Boolean = entryKind.isReaderOpenable,
)

data class AttachFoundInResult(
    val entryId: String,
    val title: String,
    val addedToQueue: Boolean,
    val queueCollectionId: String? = null,
    val queueTitle: String? = null,
    val provenanceUpdated: Boolean = false,
)

internal suspend fun lookupLibraryEntryByUrl(
    database: RocheDatabase,
    catalog: CatalogStore,
    rawUrl: String,
): UrlLibraryMatch? {
    catalog.ensureSystemSeeded()
    val dao = database.dao()
    return dao.executeInReadTransaction { lookupLibraryEntryByUrlInDao(dao, rawUrl) }
}

internal suspend fun lookupLibraryEntryByUrlInDao(
    dao: RocheDao,
    rawUrl: String,
): UrlLibraryMatch? {
    val cleanUrl = sanitizePublicHttpUrl(rawUrl) ?: return null
    val candidates = findLiveReadableEntriesByUrlInDao(dao, cleanUrl)
    val best = pickUnambiguousLiveCandidateInDao(dao, candidates) ?: return null
    return buildUrlLibraryMatchInDao(dao, best)
}

internal suspend fun findLiveContentEntryIdByUrlInDao(
    dao: RocheDao,
    rawUrl: String,
): String? {
    val cleanUrl = sanitizePublicHttpUrl(rawUrl) ?: return null
    val candidates = findLiveReadableEntriesByUrlInDao(dao, cleanUrl)
    return pickUnambiguousLiveCandidateInDao(dao, candidates)?.id
}

internal suspend fun resolveFoundInTargetEntryId(
    database: RocheDatabase,
    catalog: CatalogStore,
    source: FoundInSource,
): String? {
    catalog.ensureSystemSeeded()
    val dao = database.dao()
    return dao.executeInReadTransaction { resolveFoundInTargetEntryIdInDao(dao, source) }
}

internal suspend fun resolveFoundInTargetEntryIdInDao(
    dao: RocheDao,
    source: FoundInSource,
): String? {
    val byId = resolveLiveReadableByIdInDao(dao, source.entryId)
    if (byId != null) return byId
    val cleanUrl = sanitizePublicHttpUrl(source.url) ?: return null
    val candidates = findLiveReadableEntriesByUrlInDao(dao, cleanUrl)
    return if (candidates.size == 1) candidates.first().id else null
}

internal suspend fun attachFoundInProvenanceInDb(
    database: RocheDatabase,
    catalog: CatalogStore,
    syncManager: SyncManager,
    mutationNotifier: LocalMutationNotifier,
    entryId: String,
    foundIn: FoundInSource?,
    addToQueue: Boolean,
): AttachFoundInResult? {
    catalog.ensureSystemSeeded()
    val nodeId = syncManager.currentLocalPeerId()
    val dao = database.dao()
    val (result, mutated) =
        database.inWriteTx {
            attachFoundInProvenanceInTx(
                dao = dao,
                entryId = entryId,
                foundIn = foundIn,
                addToQueue = addToQueue,
                nodeId = nodeId,
            )
        }
    if (mutated) {
        mutationNotifier.notifyLocalMutation()
    }
    return result
}

internal suspend fun undoInlineLinkQueueInDb(
    database: RocheDatabase,
    catalog: CatalogStore,
    syncManager: SyncManager,
    offlineCacheManager: OfflineCacheManager,
    mutationNotifier: LocalMutationNotifier,
    entryId: String,
    collectionId: String,
    wasNewlyInserted: Boolean,
): Boolean {
    catalog.ensureSystemSeeded()
    if (!wasNewlyInserted) {
        return catalog.removeCollectionEntry(collectionId, entryId)
    }
    val nodeId = syncManager.currentLocalPeerId()
    val dao = database.dao()
    val outcome = database.inWriteTx {
        undoNewlyInsertedInlineLinkInTx(dao, entryId, collectionId, nodeId)
    }
    return if (outcome.shouldDetachOnly) {
        catalog.removeCollectionEntry(collectionId, outcome.resolvedId)
    } else {
        if (outcome.deleted) {
            offlineCacheManager.evictCachedItemFiles(outcome.resolvedId)
            if (outcome.resolvedId != entryId) {
                offlineCacheManager.evictCachedItemFiles(entryId)
            }
        }
        if (outcome.handled) {
            mutationNotifier.notifyLocalMutation()
        }
        outcome.handled
    }
}

private data class UndoInlineLinkTxOutcome(
    val resolvedId: String,
    val handled: Boolean = false,
    val deleted: Boolean = false,
    val shouldDetachOnly: Boolean = false,
)

private suspend fun undoNewlyInsertedInlineLinkInTx(
    dao: RocheDao,
    entryId: String,
    collectionId: String,
    nodeId: String,
): UndoInlineLinkTxOutcome {
    val resolvedId = followMergedIdInDao(dao, entryId) ?: entryId
    val existing = dao.getEntryById(resolvedId) ?: return UndoInlineLinkTxOutcome(resolvedId)
    if (!isSafeToDeleteOnInlineLinkUndoInDao(dao, existing, collectionId)) {
        return UndoInlineLinkTxOutcome(resolvedId = resolvedId, shouldDetachOnly = true)
    }
    val isSyncable = existing.url?.let(::isSyncableItemUrl) ?: true
    val ok =
        dao.deleteItemPreservingHistory(
            itemId = resolvedId,
            recordTombstones = isSyncable,
            detachWantQueues = true,
            nodeId = nodeId,
        )
    val deleted = ok && dao.getEntryById(resolvedId) == null
    return UndoInlineLinkTxOutcome(resolvedId = resolvedId, handled = ok, deleted = deleted)
}

private suspend fun isSafeToDeleteOnInlineLinkUndoInDao(
    dao: RocheDao,
    entry: EntryEntity,
    queueCollectionId: String,
): Boolean {
    if (isEntryUserEdited(entry.metadataJson)) return false
    if (dao.getStatusesForEntry(entry.id).isNotEmpty()) return false
    if (dao.getStarredEntryIdsIn(listOf(entry.id)).isNotEmpty()) return false
    if (dao.getFeedSourceLinksForEntries(listOf(entry.id)).isNotEmpty()) return false
    val memberships = dao.getMembershipsByEntryIds(listOf(entry.id))
    return memberships.all { it.collectionId == queueCollectionId }
}

internal suspend fun resolveLiveReadableByIdInDao(dao: RocheDao, rawEntryId: String?): String? {
    val cleanId = rawEntryId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val resolvedId = followMergedIdInDao(dao, cleanId) ?: return null
    val entry = dao.getEntryById(resolvedId) ?: return null
    return resolvedId.takeIf { isLiveReadableContentEntryInDao(dao, entry) }
}

internal suspend fun findLiveReadableEntriesByUrlInDao(
    dao: RocheDao,
    cleanUrl: String,
): List<EntryEntity> {
    val candidateIds = collectUrlCandidateIdsInDao(dao, cleanUrl)
    if (candidateIds.isEmpty()) return emptyList()
    val resolvedIds = LinkedHashSet<String>(candidateIds.size)
    for (rawId in candidateIds) {
        followMergedIdInDao(dao, rawId)?.let { resolvedIds.add(it) }
    }
    if (resolvedIds.isEmpty()) return emptyList()
    val entries = dao.getEntriesByIds(resolvedIds.toList())
    return entries.filter { isLiveReadableContentEntryInDao(dao, it) }
}

private suspend fun collectUrlCandidateIdsInDao(
    dao: RocheDao,
    cleanUrl: String,
): Set<String> {
    val ytVideoId = extractYoutubeVideoId(cleanUrl)
    val normalizedUrl = ytVideoId?.let(::canonicalYoutubeWatchUrl) ?: cleanUrl
    val matchKeys =
        listOfNotNull(
                canonicalizeUrlMatchKey(cleanUrl),
                canonicalizeUrlMatchKey(normalizedUrl),
            )
            .distinct()
    val canonUrls =
        listOf(canonicalizeSyncUrl(cleanUrl), canonicalizeSyncUrl(normalizedUrl))
            .filter { it.isNotEmpty() }
            .distinct()

    val candidateIds = LinkedHashSet<String>()
    if (matchKeys.isNotEmpty()) {
        dao.getEntriesByUrlMatchKeys(matchKeys).forEach { candidateIds.add(it.id) }
    }
    for (canon in canonUrls) {
        dao.getEntryIdByIdentifier(IDENT_SCHEME_URL, canon)?.let { candidateIds.add(it) }
    }
    extractArxivIdentifier(cleanUrl)?.let { arxivId ->
        collectArxivCandidateIdsInDao(dao, arxivId, candidateIds)
    }
    return candidateIds
}

private suspend fun collectArxivCandidateIdsInDao(
    dao: RocheDao,
    arxivId: String,
    out: MutableSet<String>,
) {
    val base = stripArxivVersion(arxivId)
    val likePattern = "${escapeSqliteLike(base.lowercase(Locale.ROOT))}v%"
    val rows = dao.getArxivIdentifiersMatching(arxivId, base, likePattern)
    for (row in rows) {
        if (stripArxivVersion(row.value).equals(base, ignoreCase = true)) {
            out.add(row.entryId)
        }
    }
}

private fun escapeSqliteLike(raw: String): String {
    val out = StringBuilder(raw.length)
    for (ch in raw) {
        if (ch == '\\' || ch == '%' || ch == '_') {
            out.append('\\')
        }
        out.append(ch)
    }
    return out.toString()
}

internal suspend fun isLiveReadableContentEntryInDao(dao: RocheDao, entry: EntryEntity): Boolean {
    if (!entry.mergedIntoId.isNullOrBlank()) return false
    if (entry.kind.lowercase(Locale.ROOT) in NON_CONTENT_ENTRY_KINDS) return false
    if (dao.getFeedSourceById(entry.id) != null) return false
    if (!dao.isLiveInboxEntry(entry.id)) return false
    return hasReadableContentOrMediaInDao(dao, entry)
}

private suspend fun hasReadableContentOrMediaInDao(dao: RocheDao, entry: EntryEntity): Boolean {
    if (!entry.url.isNullOrBlank()) return true
    val content = dao.getEntryContentById(entry.id)
    val hasDirectMedia =
        content != null &&
            (!content.contentHtml.isNullOrBlank() ||
                !content.contentText.isNullOrBlank() ||
                !content.audioUrl.isNullOrBlank() ||
                !content.videoUrl.isNullOrBlank() ||
                content.contentType.equals(CONTENT_TYPE_PDF, ignoreCase = true))
    if (hasDirectMedia) return true
    val state = dao.getEntryStateById(entry.id)
    return state?.isCachedOffline == true && EntryKind.fromWireValue(entry.kind).isReaderOpenable
}

private suspend fun pickUnambiguousLiveCandidateInDao(
    dao: RocheDao,
    candidates: List<EntryEntity>,
): EntryEntity? {
    if (candidates.isEmpty()) return null
    if (candidates.size == 1) return candidates.first()
    if (hasSharedUrlAmbiguityInDao(dao, candidates)) return null
    val ids = candidates.map { it.id }
    val consumedIds = dao.getConsumedEntryIdsIn(ids).toHashSet()
    val feedEntryIds = dao.getFeedSourceLinksForEntries(ids).mapTo(HashSet()) { it.entryId }
    val statesById = dao.getEntryStatesByIds(ids).associateBy { it.entryId }
    return candidates.minWithOrNull(
        compareBy<EntryEntity>(
            { candidatePriorityRank(it.id, consumedIds, feedEntryIds, statesById) },
            { it.createdAt },
            { it.id },
        )
    )
}

private suspend fun hasSharedUrlAmbiguityInDao(
    dao: RocheDao,
    candidates: List<EntryEntity>,
): Boolean {
    val podcastCount = candidates.count {
        EntryKind.fromWireValue(it.kind) == EntryKind.PODCAST_EPISODE
    }
    if (podcastCount >= 2) return true
    val feedLinks = dao.getFeedSourceLinksForEntries(candidates.map { it.id })
    val byFeed = HashMap<String, HashSet<String>>()
    for (link in feedLinks) {
        val entries = byFeed.getOrPut(link.collectionId) { HashSet() }
        entries.add(link.entryId)
        if (entries.size >= 2) return true
    }
    return false
}

private fun candidatePriorityRank(
    entryId: String,
    consumedIds: Set<String>,
    feedEntryIds: Set<String>,
    statesById: Map<String, com.grayvines.roche.data.local.EntryStateEntity>,
): Int {
    val isConsumed = entryId in consumedIds
    val isFeed = entryId in feedEntryIds
    val isUnread = statesById[entryId]?.inboxState.equals(INBOX_STATE_UNREAD, ignoreCase = true)
    return when {
        isConsumed && isFeed -> RANK_CONSUMED_FEED
        isConsumed -> RANK_CONSUMED_MANUAL
        isUnread && isFeed -> RANK_UNREAD_FEED
        isFeed -> RANK_OTHER_FEED
        else -> RANK_OTHER_MANUAL
    }
}

private data class MatchVisibilityFlags(
    val inQueue: Boolean,
    val isStarred: Boolean,
    val isFinished: Boolean,
    val isDismissed: Boolean,
    val inInbox: Boolean,
)

private suspend fun buildUrlLibraryMatchInDao(
    dao: RocheDao,
    entry: EntryEntity,
): UrlLibraryMatch {
    val entryContent = dao.getEntryContentById(entry.id)
    val entryKind = EntryKind.fromWireValue(entry.kind)
    val contentType = resolveMatchContentType(entry, entryKind, entryContent?.contentType)
    val flags = computeMatchVisibilityFlagsInDao(dao, entry.id)
    val feedTitle = resolveRealFeedTitleInDao(dao, entry.id, entryContent?.fallbackFeedTitle)
    return UrlLibraryMatch(
        entryId = entry.id,
        title = entry.title,
        feedTitle = feedTitle,
        entryKind = entryKind,
        contentType = contentType,
        inQueue = flags.inQueue,
        isFinished = flags.isFinished,
        isDismissed = flags.isDismissed,
        inInbox = flags.inInbox,
        isStarred = flags.isStarred,
        foundIn = extractFoundInSources(entry.metadataJson),
        isReadable = true,
    )
}

private suspend fun computeMatchVisibilityFlagsInDao(
    dao: RocheDao,
    entryId: String,
): MatchVisibilityFlags {
    val entryState = dao.getEntryStateById(entryId)
    val isAnyFeedItem = dao.getFeedSourceLinksForEntries(listOf(entryId)).isNotEmpty()
    val simulcast = dao.getEntrySimulcastProjections(listOf(entryId)).firstOrNull()
    val rebroadcast = dao.getEntryRebroadcastProjections(listOf(entryId)).firstOrNull()
    val inQueue = dao.getWantEntryIdsIn(listOf(entryId)).isNotEmpty()
    val isStarred = dao.getStarredEntryIdsIn(listOf(entryId)).isNotEmpty()
    val isFinished =
        dao.getFinishedEntryIdsIn(listOf(entryId)).isNotEmpty() ||
            simulcast?.hasLinkedConsumed == true ||
            rebroadcast?.isConsumedByRebroadcast == true
    val isGroupDismissed =
        entryState?.inboxState.equals(INBOX_STATE_DISMISSED, ignoreCase = true) ||
            simulcast?.hasLinkedDismissed == true ||
            rebroadcast?.isDismissedByRebroadcast == true
    val isNonFeedReadDismissed =
        !isAnyFeedItem &&
            isNoneOrBlankInboxState(entryState?.inboxState) &&
            !entryState?.readAt.isNullOrBlank()
    val isDismissed = !isFinished && !inQueue && (isGroupDismissed || isNonFeedReadDismissed)
    val inInbox =
        isAnyFeedItem &&
            entryState?.inboxState.equals(INBOX_STATE_UNREAD, ignoreCase = true) &&
            !isGroupDismissed &&
            !isFinished &&
            rebroadcast?.isShadowedByNewerRebroadcast != true
    return MatchVisibilityFlags(inQueue, isStarred, isFinished, isDismissed, inInbox)
}

private fun isNoneOrBlankInboxState(raw: String?): Boolean =
    raw.isNullOrBlank() || raw.equals(INBOX_STATE_NONE, ignoreCase = true)

private fun resolveMatchContentType(
    entry: EntryEntity,
    entryKind: EntryKind,
    contentWire: String?,
): ContentType =
    when {
        !contentWire.isNullOrBlank() -> ContentType.fromWireValue(contentWire)
        entryKind == EntryKind.VIDEO -> ContentType.VIDEO
        entryKind == EntryKind.PAPER -> ContentType.PDF
        entryKind == EntryKind.PODCAST_EPISODE -> ContentType.AUDIO
        !entry.url.isNullOrBlank() -> inferContentType(entry.url)
        else -> ContentType.ARTICLE
    }

internal suspend fun resolveRealFeedTitleInDao(
    dao: RocheDao,
    entryId: String,
    fallbackFeedTitle: String? = null,
): String? {
    val primaryRow = dao.getPrimaryFeedTitlesForEntries(listOf(entryId)).firstOrNull()
    if (primaryRow != null) {
        return cleanFoundInSourceName(primaryRow.feedTitle, primaryRow.feedUrl)
    }
    return cleanFoundInSourceName(fallbackFeedTitle)
}

internal suspend fun isSelfOrAliasFoundInReferenceInDao(
    dao: RocheDao,
    targetEntryId: String,
    targetUrl: String?,
    source: FoundInSource,
    extraTargetUrl: String? = null,
): Boolean {
    val resolvedTargetId = followMergedIdInDao(dao, targetEntryId) ?: targetEntryId
    val selfGroupIds = collectSelfGroupEntryIdsInDao(dao, resolvedTargetId, targetEntryId)
    val srcEntryId = source.entryId?.trim()?.takeIf { it.isNotEmpty() }
    if (srcEntryId != null) {
        val resolvedSourceId = followMergedIdInDao(dao, srcEntryId)
        return srcEntryId in selfGroupIds ||
            resolvedSourceId != null && resolvedSourceId in selfGroupIds
    }
    val matchesDirectUrl =
        isSelfFoundInReference(source, targetEntryId, targetUrl) ||
            extraTargetUrl != null && isSelfFoundInReference(source, targetEntryId, extraTargetUrl)
    return matchesDirectUrl || sourceUrlMatchesGroupIdentityInDao(dao, selfGroupIds, source)
}

private suspend fun collectSelfGroupEntryIdsInDao(
    dao: RocheDao,
    resolvedTargetId: String,
    rawTargetId: String,
): Set<String> {
    val groupIds = LinkedHashSet<String>()
    groupIds.add(resolvedTargetId)
    groupIds.add(rawTargetId)
    groupIds.addAll(dao.getLiveLinkedComponentSiblingIds(resolvedTargetId))
    val initialIds = groupIds.toList()
    for (id in initialIds) {
        val (rebroadcastIds, _) = dao.collectLiveRebroadcastComponent(id)
        groupIds.addAll(rebroadcastIds)
    }
    for (id in groupIds.toList()) {
        if (id !in initialIds) {
            groupIds.addAll(dao.getLiveLinkedComponentSiblingIds(id))
        }
    }
    return groupIds
}

private suspend fun sourceUrlMatchesGroupIdentityInDao(
    dao: RocheDao,
    selfGroupIds: Set<String>,
    source: FoundInSource,
): Boolean {
    val srcUrl = source.url?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    val groupIdList = selfGroupIds.toList()
    val urlMatch =
        dao.getEntriesByIds(groupIdList).any { entry ->
            !entry.url.isNullOrBlank() && isSelfFoundInReference(source, null, entry.url)
        }
    if (urlMatch) return true
    val srcArxivBase = extractArxivIdentifier(srcUrl)?.let(::stripArxivVersion)
    val identMatch =
        dao.getIdentifiersForEntries(groupIdList).any { ident ->
            ident.scheme == IDENT_SCHEME_URL && isSelfFoundInReference(source, null, ident.value) ||
                ident.scheme == IDENT_SCHEME_ARXIV &&
                    srcArxivBase != null &&
                    stripArxivVersion(ident.value).equals(srcArxivBase, ignoreCase = true)
        }
    return identMatch || sourceUrlMatchesMergedGroupInDao(dao, selfGroupIds, srcUrl)
}

private suspend fun sourceUrlMatchesMergedGroupInDao(
    dao: RocheDao,
    selfGroupIds: Set<String>,
    srcUrl: String,
): Boolean {
    val matchKey = canonicalizeUrlMatchKey(srcUrl) ?: return false
    return dao.getEntriesByUrlMatchKeys(listOf(matchKey)).any { row ->
        row.id in selfGroupIds ||
            !row.mergedIntoId.isNullOrBlank() && followMergedIdInDao(dao, row.id) in selfGroupIds
    }
}

private suspend fun attachFoundInProvenanceInTx(
    dao: RocheDao,
    entryId: String,
    foundIn: FoundInSource?,
    addToQueue: Boolean,
    nodeId: String,
): Pair<AttachFoundInResult?, Boolean> {
    val resolvedId = followMergedIdInDao(dao, entryId) ?: return null to false
    val entry = dao.getEntryById(resolvedId) ?: return null to false
    if (!isLiveReadableContentEntryInDao(dao, entry)) return null to false

    val nowIso = nowUtcIso()
    val isSyncable = entry.url?.let(::isSyncableItemUrl) ?: true
    val provenanceUpdated =
        mergeProvenanceIntoEntryInTx(dao, entry, foundIn, nowIso, nodeId, isSyncable)
    val queueOutcome =
        if (addToQueue) {
            attachEntryToWantQueueInTx(dao, entry, nowIso, isSyncable, nodeId)
        } else {
            null
        }
    val stateCleared =
        if (addToQueue) {
            restoreDismissedNonFeedStateInTx(dao, entry.id, nowIso, isSyncable, nodeId)
        } else {
            false
        }
    val mutated = provenanceUpdated || queueOutcome?.added == true || stateCleared
    val result =
        AttachFoundInResult(
            entryId = entry.id,
            title = entry.title,
            addedToQueue = queueOutcome?.added == true,
            queueCollectionId = queueOutcome?.collectionId,
            queueTitle = queueOutcome?.title,
            provenanceUpdated = provenanceUpdated,
        )
    return result to mutated
}

private suspend fun mergeProvenanceIntoEntryInTx(
    dao: RocheDao,
    entry: EntryEntity,
    foundIn: FoundInSource?,
    nowIso: String,
    nodeId: String,
    isSyncable: Boolean,
): Boolean {
    if (foundIn == null) return false
    val stamped =
        foundIn.copy(savedAt = foundIn.savedAt?.trim()?.takeIf { it.isNotEmpty() } ?: nowIso)
    if (isSelfOrAliasFoundInReferenceInDao(dao, entry.id, entry.url, stamped)) return false
    val mergedMeta = mergeFoundInIntoMetadata(entry.metadataJson, stamped)
    if (extractFoundInSources(mergedMeta) == extractFoundInSources(entry.metadataJson)) {
        return false
    }
    val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
    dao.upsertEntryPreservingMatchKey(
        entry.copy(
            metadataJson = mergedMeta,
            updatedAt = nowIso,
            hlc = hlc,
            isLocalDirty = isSyncable || entry.isLocalDirty,
        )
    )
    return true
}

private suspend fun restoreDismissedNonFeedStateInTx(
    dao: RocheDao,
    entryId: String,
    nowIso: String,
    isSyncable: Boolean,
    nodeId: String,
): Boolean {
    if (dao.getFeedSourceLinksForEntries(listOf(entryId)).isNotEmpty()) return false
    val isFinished =
        dao.getFinishedEntryIdsIn(listOf(entryId)).isNotEmpty() ||
            dao.getEntrySimulcastProjections(listOf(entryId)).firstOrNull()?.hasLinkedConsumed ==
                true ||
            dao.getEntryRebroadcastProjections(listOf(entryId))
                .firstOrNull()
                ?.isConsumedByRebroadcast == true
    if (isFinished) return false
    val curState = dao.getEntryStateById(entryId) ?: return false
    val needsClear =
        curState.inboxState.equals(INBOX_STATE_DISMISSED, ignoreCase = true) ||
            !curState.readAt.isNullOrBlank()
    if (!needsClear) return false
    val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
    dao.upsertEntryState(
        curState.copy(
            inboxState = INBOX_STATE_NONE,
            readAt = null,
            interactionUpdatedAt = nowIso,
            updatedAt = nowIso,
            hlc = hlc,
            isLocalDirty = isSyncable || curState.isLocalDirty,
        )
    )
    return true
}

private data class WantQueueAttachOutcome(
    val collectionId: String,
    val title: String,
    val added: Boolean,
)

private suspend fun attachEntryToWantQueueInTx(
    dao: RocheDao,
    entry: EntryEntity,
    nowIso: String,
    isSyncable: Boolean,
    nodeId: String,
): WantQueueAttachOutcome {
    val content = dao.getEntryContentById(entry.id)
    val isVideo =
        EntryKind.fromWireValue(entry.kind) == EntryKind.VIDEO ||
            content?.contentType?.let(ContentType::fromWireValue) == ContentType.VIDEO ||
            entry.url?.let(::extractYoutubeVideoId) != null
    val (queueId, queueTitle) =
        if (isVideo) {
            val videoSpec = ensureWantCollectionInDao(dao, EntryKind.VIDEO, null, nowIso, nodeId)
            val title = dao.getEntryById(videoSpec.collectionId)?.title ?: WANT_VIDEOS_DEFAULT_TITLE
            videoSpec.collectionId to title
        } else {
            dao.ensureWantToReadSpecExists(markDirty = isSyncable, nodeId = nodeId)
            WANT_TO_READ_COLLECTION_ID to WANT_TO_READ_TITLE
        }
    val alreadyInQueue = dao.hasCollectionMembership(queueId, entry.id) > 0
    if (!alreadyInQueue) {
        val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
        if (!isVideo && isSyncable) {
            dao.getEntryById(WANT_TO_READ_COLLECTION_ID)?.let { wantCol ->
                dao.upsertEntry(wantCol.copy(updatedAt = nowIso, hlc = hlc, isLocalDirty = true))
            }
        }
        dao.deleteTombstone(
            TOMBSTONE_ENTITY_COLLECTION_ENTRY,
            collectionEntryNaturalKey(queueId, entry.id),
        )
        dao.upsertCollectionEntry(
            CollectionEntryEntity(
                collectionId = queueId,
                entryId = entry.id,
                position = null,
                addedAt = nowIso,
                hlc = hlc,
                isLocalDirty = isSyncable,
            )
        )
    }
    return WantQueueAttachOutcome(
        collectionId = queueId,
        title = queueTitle,
        added = !alreadyInQueue,
    )
}
