package com.grayvines.roche.data.local

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.ENTRY_KIND_ARTICLE
import com.grayvines.roche.core.ENTRY_KIND_BOOK
import com.grayvines.roche.core.ENTRY_KIND_PAPER
import com.grayvines.roche.core.ENTRY_KIND_PODCAST_EPISODE
import com.grayvines.roche.core.ENTRY_KIND_VIDEO
import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.SCHEME_FEED_GUID
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.clearEntryFetchError
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.encodeCreatorsJson
import com.grayvines.roche.core.extractArxivIdentifier
import com.grayvines.roche.core.extractEpubPosition
import com.grayvines.roche.core.extractYearPrefix
import com.grayvines.roche.core.isLocalDocumentUrl
import com.grayvines.roche.core.isSyncableItemUrl
import com.grayvines.roche.core.mergeEntryMetadataJson
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.core.parseMetadataJsonObject
import com.grayvines.roche.core.resolveArticleDuration
import com.grayvines.roche.core.writeEpubPositionIntoMetadata
import com.grayvines.roche.data.boards.clearBoardDismissalsInTx
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.ContentType
import uniffi.roche_core.EpubReadingPosition

internal const val SQLITE_DELETE_CHUNK_SIZE = 500
internal const val MAX_SQLITE_SUMMARY_CHARS = 16_384
internal const val MAX_SQLITE_TEXT_CHARS = 262_144
internal const val MAX_SQLITE_HTML_CHARS = 512_000
internal const val LIST_PREVIEW_SUMMARY_CHARS = 1_024
internal const val LIST_PREVIEW_TEXT_CHARS = 2_048
internal const val LIST_PREVIEW_HTML_CHARS = 2_048
internal const val CONTENT_TYPE_AUDIO = "audio"
internal const val CONTENT_TYPE_VIDEO = "video"
internal const val CONTENT_TYPE_EPUB = "epub"
internal const val FEED_TYPE_RSS = "rss"
internal const val FEED_TYPE_PODCAST = "podcast"
private const val INBOX_STATE_DISMISSED = "dismissed"
private const val INBOX_STATE_DELETED = "deleted"
private const val INBOX_STATE_UNREAD = "unread"
private const val INBOX_STATE_NONE = "none"
private const val IDENT_SCHEME_URL = "url"
private const val IDENT_SCHEME_ARXIV = "arxiv"

private class InboxBatchWriteCache {
    val feedSources = HashMap<String, FeedSourceEntity?>()
    val knownFeedEntryIds = HashMap<String, Boolean>()
    var starredSpecEnsured = false
}

internal fun truncateInboxItemForStorage(item: InboxItemRow): InboxItemRow {
    val boundedSummary = item.summary?.take(MAX_SQLITE_SUMMARY_CHARS)
    val boundedText = item.contentText?.take(MAX_SQLITE_TEXT_CHARS)
    val boundedHtml = item.contentHtml?.take(MAX_SQLITE_HTML_CHARS)
    val resolvedDuration =
        resolveStoredArticleDuration(item, boundedSummary, boundedText, boundedHtml)
    val unchanged =
        boundedSummary == item.summary &&
            boundedText == item.contentText &&
            boundedHtml == item.contentHtml &&
            resolvedDuration == item.duration
    return if (unchanged) {
        item
    } else {
        item.copy(
            summary = boundedSummary,
            contentText = boundedText,
            contentHtml = boundedHtml,
            duration = resolvedDuration,
        )
    }
}

private fun resolveStoredArticleDuration(
    item: InboxItemRow,
    boundedSummary: String?,
    boundedText: String?,
    boundedHtml: String?,
): String? =
    resolveArticleDuration(
        existingDuration = item.duration,
        isArticle = ContentType.fromWireValue(item.contentType) == ContentType.ARTICLE,
        hasExtendedContent = hasExtendedItemContent(item),
        fallbackTextSource = boundedText ?: boundedHtml ?: boundedSummary.orEmpty(),
    )

internal fun hasExtendedItemContent(item: InboxItemRow): Boolean =
    item.summary.orEmpty().length > LIST_PREVIEW_SUMMARY_CHARS ||
        item.contentText.orEmpty().length > LIST_PREVIEW_TEXT_CHARS ||
        item.contentHtml.orEmpty().length > LIST_PREVIEW_HTML_CHARS

internal fun entryKindForItemWire(
    contentType: String,
    audioUrl: String?,
    isPodcastFeed: Boolean = false,
    videoUrl: String? = null,
): String =
    when {
        contentType.equals(FEED_TYPE_PODCAST, ignoreCase = true) ||
            isPodcastFeed &&
                (!audioUrl.isNullOrBlank() ||
                    !videoUrl.isNullOrBlank() ||
                    contentType.equals(CONTENT_TYPE_AUDIO, ignoreCase = true)) ->
            ENTRY_KIND_PODCAST_EPISODE
        contentType.equals("pdf", ignoreCase = true) ||
            contentType.equals("paper", ignoreCase = true) -> ENTRY_KIND_PAPER
        contentType.equals(CONTENT_TYPE_EPUB, ignoreCase = true) -> ENTRY_KIND_BOOK
        contentType.equals(CONTENT_TYPE_VIDEO, ignoreCase = true) -> ENTRY_KIND_VIDEO
        else -> ENTRY_KIND_ARTICLE
    }

internal suspend fun RocheDao.upsertItem(
    item: InboxItemRow,
    markDirty: Boolean = false,
    hlcOverride: String? = null,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
) {
    val bounded = truncateInboxItemForStorage(item)
    executeInTransaction { writeSingleInboxItemInTx(bounded, markDirty, hlcOverride, nodeId) }
}

internal suspend fun RocheDao.upsertItems(
    items: List<InboxItemRow>,
    markDirty: Boolean = false,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
    skipUrlIdentityIds: Set<String> = emptySet(),
) {
    if (items.isEmpty()) return
    val deduped = items.associateBy { it.id }.values.map(::truncateInboxItemForStorage)
    executeInTransaction {
        val batchCache = InboxBatchWriteCache()
        for (item in deduped) {
            writeSingleInboxItemInTx(
                item,
                markDirty = markDirty,
                hlcOverride = null,
                nodeId = nodeId,
                skipUrlIdentity = item.id in skipUrlIdentityIds,
                batchCache = batchCache,
            )
        }
    }
}

private suspend fun RocheDao.writeSingleInboxItemInTx(
    bounded: InboxItemRow,
    markDirty: Boolean,
    hlcOverride: String?,
    nodeId: String,
    skipUrlIdentity: Boolean = false,
    batchCache: InboxBatchWriteCache? = null,
) {
    val existingEntry = getEntryById(bounded.id)
    val existingState = getEntryStateById(bounded.id)
    val effectiveTs = bounded.interactionUpdatedAt ?: bounded.createdAt
    val hlc =
        resolveInboxItemEffectiveHlc(
            existingEntry,
            existingState,
            effectiveTs,
            markDirty,
            hlcOverride,
            nodeId,
        )
    val feedSource = resolveCachedFeedSource(bounded.feedId, batchCache)
    val hasKnownFeed = feedSource != null
    val isPodcastFeed = feedSource?.sourceType.equals(FEED_TYPE_PODCAST, ignoreCase = true) == true
    val entryToWrite =
        buildUpsertInboxEntry(
            bounded = bounded,
            existingEntry = existingEntry,
            effectiveTs = effectiveTs,
            hlc = hlc,
            markDirty = markDirty,
            isPodcastFeed = isPodcastFeed,
        )
    val preserveOmittedUrlIdentity =
        skipUrlIdentity ||
            existingEntry != null &&
                existingEntry.urlMatchKey == null &&
                !existingEntry.url.isNullOrBlank() &&
                hasOmittedUrlIdentityIdentifiers(bounded.id)
    upsertEntryForInboxItemInTx(entryToWrite, skipUrlIdentity = preserveOmittedUrlIdentity)
    if (!preserveOmittedUrlIdentity && existingEntry != null && isPodcastFeed) {
        deleteSupersededPodcastUrlIdentInTx(bounded.id, existingEntry.url, entryToWrite.url)
    }
    upsertEntryContent(
        EntryContentEntity(
            entryId = bounded.id,
            contentType = bounded.contentType,
            contentText = bounded.contentText,
            contentHtml = bounded.contentHtml,
            audioUrl = bounded.audioUrl,
            videoUrl = bounded.videoUrl,
            duration = bounded.duration,
            thumbnailMediaId = bounded.thumbnailMediaId,
            fallbackFeedTitle = if (hasKnownFeed) null else bounded.feedTitle,
        )
    )
    upsertEntryState(
        buildUpsertInboxEntryState(bounded, existingState, effectiveTs, hlc, markDirty)
    )
    syncInboxItemLinksInTx(
        bounded = bounded,
        effectiveTs = effectiveTs,
        hlc = hlc,
        markDirty = markDirty,
        skipUrlIdentity = preserveOmittedUrlIdentity,
        batchCache = batchCache,
    )
}

private suspend fun RocheDao.resolveCachedFeedSource(
    feedId: String?,
    batchCache: InboxBatchWriteCache?,
): FeedSourceEntity? {
    if (feedId == null) return null
    if (batchCache == null) return getFeedSourceById(feedId)
    return if (feedId in batchCache.feedSources) {
        batchCache.feedSources[feedId]
    } else {
        getFeedSourceById(feedId).also { batchCache.feedSources[feedId] = it }
    }
}

private suspend fun RocheDao.hasKnownFeedEntry(
    feedId: String,
    batchCache: InboxBatchWriteCache?,
): Boolean =
    if (batchCache == null) {
        getEntryById(feedId) != null
    } else {
        batchCache.knownFeedEntryIds.getOrPut(feedId) { getEntryById(feedId) != null }
    }

internal suspend fun RocheDao.hasOmittedUrlIdentityIdentifiers(entryId: String): Boolean {
    val idents = getIdentifiersForEntry(entryId)
    return idents.any { it.scheme == SCHEME_FEED_GUID } &&
        idents.none { it.scheme == IDENT_SCHEME_URL }
}

private suspend fun RocheDao.deleteSupersededPodcastUrlIdentInTx(
    entryId: String,
    oldUrl: String?,
    newUrl: String?,
) {
    val oldCanon = oldUrl?.let(::canonicalizeSyncUrl).orEmpty()
    val newCanon = newUrl?.let(::canonicalizeSyncUrl).orEmpty()
    if (oldCanon.isNotEmpty() && oldCanon != newCanon) {
        deleteEntryIdentifier(entryId, IDENT_SCHEME_URL, oldCanon)
    }
}

private suspend fun RocheDao.upsertEntryForInboxItemInTx(
    entry: EntryEntity,
    skipUrlIdentity: Boolean,
) {
    if (skipUrlIdentity) {
        upsertEntryPreservingMatchKey(entry.copy(urlMatchKey = null))
    } else {
        upsertEntry(entry)
    }
}

private fun buildUpsertInboxEntryState(
    bounded: InboxItemRow,
    existingState: EntryStateEntity?,
    effectiveTs: String,
    hlc: String,
    markDirty: Boolean,
): EntryStateEntity {
    val inboxState =
        when {
            bounded.inboxState.equals(INBOX_STATE_NONE, ignoreCase = true) -> INBOX_STATE_NONE
            bounded.status.equals("archived", ignoreCase = true) -> INBOX_STATE_DISMISSED
            else -> INBOX_STATE_UNREAD
        }
    return EntryStateEntity(
        entryId = bounded.id,
        inboxState = inboxState,
        readAt = bounded.readAt,
        progress = bounded.readProgress,
        interactionUpdatedAt = bounded.interactionUpdatedAt,
        updatedAt = effectiveTs,
        isCachedOffline = bounded.isCachedOffline,
        hlc = hlc,
        isLocalDirty = markDirty || existingState?.isLocalDirty == true,
    )
}

private suspend fun RocheDao.resolveInboxItemEffectiveHlc(
    existingEntry: EntryEntity?,
    existingState: EntryStateEntity?,
    effectiveTs: String,
    markDirty: Boolean,
    hlcOverride: String?,
    nodeId: String,
): String =
    hlcOverride
        ?: if (markDirty) {
            PersistedHlcClock.tickInTx(this, nodeId)
        } else {
            existingState?.hlc?.takeIf { it.isNotBlank() }
                ?: existingEntry?.hlc?.takeIf { it.isNotBlank() }
                ?: HlcTimestamp.fromIsoOrEpoch(effectiveTs, nodeId).encode()
        }

private fun buildUpsertInboxEntry(
    bounded: InboxItemRow,
    existingEntry: EntryEntity?,
    effectiveTs: String,
    hlc: String,
    markDirty: Boolean,
    isPodcastFeed: Boolean = false,
): EntryEntity {
    val creatorsJson =
        bounded.author?.trim()?.takeIf { it.isNotEmpty() }?.let { encodeCreatorsJson(listOf(it)) }
            ?: existingEntry?.creatorsJson
            ?: "[]"
    val resolvedMeta =
        resolveUpsertInboxMetadataJson(
            existingJson = existingEntry?.metadataJson,
            incomingJson = bounded.metadataJson,
        )
    val finalMetadataJson =
        if (!bounded.contentHtml.isNullOrBlank()) {
            clearEntryFetchError(resolvedMeta)
        } else {
            resolvedMeta
        }
    return EntryEntity(
        id = bounded.id,
        kind = resolveUpsertInboxEntryKind(bounded, existingEntry, isPodcastFeed),
        title = bounded.title,
        creatorsJson = creatorsJson,
        url = bounded.url.ifBlank { existingEntry?.url },
        publishedAt = bounded.publishedAt ?: existingEntry?.publishedAt,
        releaseYear = existingEntry?.releaseYear ?: extractYearPrefix(bounded.publishedAt),
        summary = bounded.summary,
        thumbnailUrl = bounded.thumbnailUrl ?: existingEntry?.thumbnailUrl,
        metadataJson = finalMetadataJson,
        mergedIntoId = existingEntry?.mergedIntoId,
        createdAt = existingEntry?.createdAt ?: bounded.createdAt,
        updatedAt = if (markDirty) nowUtcIso() else existingEntry?.updatedAt ?: effectiveTs,
        hlc = hlc,
        isLocalDirty = markDirty || existingEntry?.isLocalDirty == true,
    )
}

private fun resolveUpsertInboxMetadataJson(existingJson: String?, incomingJson: String): String =
    when {
        incomingJson.isBlank() || incomingJson == "{}" -> existingJson?.ifBlank { "{}" } ?: "{}"
        existingJson.isNullOrBlank() || existingJson == "{}" -> incomingJson
        else ->
            mergeEntryMetadataJson(
                existingJson = existingJson,
                incomingMeta = parseMetadataJsonObject(incomingJson),
                incomingWins = true,
            )
    }

private fun resolveUpsertInboxEntryKind(
    bounded: InboxItemRow,
    existingEntry: EntryEntity?,
    isPodcastFeed: Boolean,
): String {
    val hasPodcastMedia =
        !bounded.audioUrl.isNullOrBlank() ||
            !bounded.videoUrl.isNullOrBlank() ||
            bounded.contentType.equals(CONTENT_TYPE_AUDIO, ignoreCase = true)
    return when {
        existingEntry == null ->
            entryKindForItemWire(
                contentType = bounded.contentType,
                audioUrl = bounded.audioUrl,
                isPodcastFeed = isPodcastFeed,
                videoUrl = bounded.videoUrl,
            )
        (existingEntry.kind == DEFAULT_ENTRY_KIND || existingEntry.kind == ENTRY_KIND_VIDEO) &&
            isPodcastFeed &&
            hasPodcastMedia -> ENTRY_KIND_PODCAST_EPISODE
        else -> existingEntry.kind
    }
}

private suspend fun RocheDao.syncInboxItemLinksInTx(
    bounded: InboxItemRow,
    effectiveTs: String,
    hlc: String,
    markDirty: Boolean,
    skipUrlIdentity: Boolean = false,
    batchCache: InboxBatchWriteCache? = null,
) {
    if (!skipUrlIdentity) {
        val canonUrl = canonicalizeSyncUrl(bounded.url)
        if (canonUrl.isNotEmpty()) {
            insertEntryIdentifierIgnore(
                EntryIdentifierEntity(IDENT_SCHEME_URL, canonUrl, bounded.id)
            )
        }
        extractArxivIdentifier(bounded.url)?.let { arxiv ->
            insertEntryIdentifierIgnore(
                EntryIdentifierEntity(IDENT_SCHEME_ARXIV, arxiv, bounded.id)
            )
        }
    }
    val feedId = bounded.feedId?.trim()?.takeIf { it.isNotEmpty() }
    if (
        feedId != null &&
            hasKnownFeedEntry(feedId, batchCache) &&
            hasCollectionMembership(feedId, bounded.id) == 0
    ) {
        upsertCollectionEntry(
            CollectionEntryEntity(
                collectionId = feedId,
                entryId = bounded.id,
                position = null,
                addedAt = bounded.createdAt,
                hlc = hlc,
                isLocalDirty = markDirty,
            )
        )
    }
    if (batchCache == null || !batchCache.starredSpecEnsured) {
        ensureStarredSpecExists()
        batchCache?.starredSpecEnsured = true
    }
    if (bounded.isFavorite) {
        if (hasCollectionMembership(STARRED_COLLECTION_ID, bounded.id) == 0) {
            upsertCollectionEntry(
                CollectionEntryEntity(
                    collectionId = STARRED_COLLECTION_ID,
                    entryId = bounded.id,
                    position = null,
                    addedAt = effectiveTs,
                    hlc = hlc,
                    isLocalDirty = markDirty,
                )
            )
        }
    } else {
        deleteCollectionEntry(STARRED_COLLECTION_ID, bounded.id)
    }
}

private suspend fun RocheDao.resolveOrInitEntryState(
    itemId: String,
    nowIso: String,
): EntryStateEntity? =
    getEntryStateById(itemId)
        ?: getEntryById(itemId)?.let {
            EntryStateEntity(
                entryId = itemId,
                inboxState = INBOX_STATE_NONE,
                updatedAt = nowIso,
            )
        }

internal suspend fun RocheDao.setItemStatusAndReadAt(
    itemId: String,
    status: String,
    readAt: String?,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
    restoreToWantToRead: Boolean = true,
) {
    executeInTransaction {
        val nowIso = nowUtcIso()
        val existing = resolveOrInitEntryState(itemId, nowIso)
        if (existing != null) {
            applyItemStatusAndReadAtInTx(
                itemId = itemId,
                existing = existing,
                status = status,
                readAt = readAt,
                nowIso = nowIso,
                nodeId = nodeId,
                restoreToWantToRead = restoreToWantToRead,
            )
        }
    }
}

private suspend fun RocheDao.applyItemStatusAndReadAtInTx(
    itemId: String,
    existing: EntryStateEntity,
    status: String,
    readAt: String?,
    nowIso: String,
    nodeId: String,
    restoreToWantToRead: Boolean,
) {
    val hlc = PersistedHlcClock.tickInTx(this, nodeId)
    val isNonFeed = existing.inboxState.equals(INBOX_STATE_NONE, ignoreCase = true)
    val isArchived = status.equals("archived", ignoreCase = true)
    val inboxState =
        when {
            isNonFeed -> INBOX_STATE_NONE
            isArchived -> INBOX_STATE_DISMISSED
            else -> INBOX_STATE_UNREAD
        }
    val effectiveReadAt =
        if (isNonFeed && isArchived) readAt ?: existing.readAt ?: nowIso else readAt
    val isSyncable = getEntryById(itemId)?.url?.let(::isSyncableItemUrl) != false
    upsertEntryState(
        existing.copy(
            inboxState = inboxState,
            readAt = effectiveReadAt,
            interactionUpdatedAt = nowIso,
            updatedAt = nowIso,
            hlc = hlc,
            isLocalDirty = isSyncable || existing.isLocalDirty,
        )
    )
    syncStatusSideEffectsInTx(
        itemId = itemId,
        previousInboxState = existing.inboxState,
        nextInboxState = inboxState,
        isArchived = isArchived,
        restoreToWantToRead = restoreToWantToRead,
        nowIso = nowIso,
        hlc = hlc,
        nodeId = nodeId,
    )
}

private suspend fun RocheDao.syncStatusSideEffectsInTx(
    itemId: String,
    previousInboxState: String,
    nextInboxState: String,
    isArchived: Boolean,
    restoreToWantToRead: Boolean,
    nowIso: String,
    hlc: String,
    nodeId: String,
) {
    val isNonFeed = previousInboxState.equals(INBOX_STATE_NONE, ignoreCase = true)
    if (isArchived) {
        pruneAudioUpNextMembershipInTx(itemId, nowIso, nodeId)
    }
    if (isNonFeed && (isArchived || restoreToWantToRead)) {
        syncNonFeedWantArchive(itemId, isArchived, nowIso, hlc, nodeId)
    } else if (
        !isNonFeed &&
            previousInboxState.equals(INBOX_STATE_DISMISSED, ignoreCase = true) &&
            nextInboxState == INBOX_STATE_UNREAD
    ) {
        clearBoardDismissalsInTx(itemId, nowIso, nodeId)
    }
}

private suspend fun RocheDao.pruneAudioUpNextMembershipInTx(
    itemId: String,
    nowIso: String,
    nodeId: String,
) {
    if (getCollectionEntry(UP_NEXT_COLLECTION_ID, itemId) == null) return
    val isSyncable = getEntryById(itemId)?.url?.let(::isSyncableItemUrl) != false
    val pruneHlc = PersistedHlcClock.tickInTx(this, nodeId)
    deleteMemberWithTombstoneInTx(
        collectionId = UP_NEXT_COLLECTION_ID,
        entryId = itemId,
        nowIso = nowIso,
        hlc = pruneHlc,
        recordTombstone = isSyncable,
    )
}

private suspend fun RocheDao.syncNonFeedWantArchive(
    itemId: String,
    isArchived: Boolean,
    nowIso: String,
    hlc: String,
    nodeId: String,
) {
    val entry = getEntryById(itemId)
    val isSyncable = entry?.url?.let(::isSyncableItemUrl) != false
    if (isArchived) {
        val specsById = getAllCollectionSpecs().associateBy { it.collectionId }
        for (mem in getCollectionEntriesForEntry(itemId)) {
            val isWant =
                mem.collectionId == WANT_TO_READ_COLLECTION_ID ||
                    specsById[mem.collectionId]?.let {
                        CollectionRole.fromWireValue(it.role) == CollectionRole.WANT
                    } == true
            if (isWant) {
                deleteMemberWithTombstoneInTx(
                    collectionId = mem.collectionId,
                    entryId = itemId,
                    nowIso = nowIso,
                    hlc = hlc,
                    recordTombstone = isSyncable,
                )
            }
        }
    } else {
        ensureWantToReadSpecExists(markDirty = isSyncable, nodeId = nodeId)
        val natKey = collectionEntryNaturalKey(WANT_TO_READ_COLLECTION_ID, itemId)
        deleteTombstone(TOMBSTONE_ENTITY_COLLECTION_ENTRY, natKey)
        upsertCollectionEntry(
            CollectionEntryEntity(
                collectionId = WANT_TO_READ_COLLECTION_ID,
                entryId = itemId,
                position = null,
                addedAt = nowIso,
                hlc = hlc,
                isLocalDirty = isSyncable,
            )
        )
    }
}

internal suspend fun RocheDao.setItemReadAt(
    itemId: String,
    readAt: String?,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
) {
    executeInTransaction {
        val nowIso = nowUtcIso()
        val existing = resolveOrInitEntryState(itemId, nowIso)
        if (existing != null) {
            val hlc = PersistedHlcClock.tickInTx(this, nodeId)
            upsertEntryState(
                existing.copy(
                    readAt = readAt,
                    interactionUpdatedAt = nowIso,
                    updatedAt = nowIso,
                    hlc = hlc,
                    isLocalDirty = true,
                )
            )
        }
    }
}

internal suspend fun RocheDao.setItemReadProgress(
    itemId: String,
    progress: Double,
    explicitReadAt: String? = null,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
) {
    executeInTransaction {
        val nowIso = nowUtcIso()
        val existing = resolveOrInitEntryState(itemId, nowIso)
        if (existing != null) {
            val hlc = PersistedHlcClock.tickInTx(this, nodeId)
            upsertEntryState(
                existing.copy(
                    progress = progress,
                    readAt = explicitReadAt ?: existing.readAt,
                    interactionUpdatedAt = nowIso,
                    updatedAt = nowIso,
                    hlc = hlc,
                    isLocalDirty = true,
                )
            )
        }
    }
}

internal suspend fun RocheDao.updateEpubReadingPositionInTx(
    entryId: String,
    overallProgress: Double,
    epubPosition: EpubReadingPosition,
    markFinished: Boolean = false,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
): Boolean {
    val existingEntry = getEntryById(entryId) ?: return false
    val existingState = getEntryStateById(entryId)
    val isDeletedOrMerged =
        !existingEntry.mergedIntoId.isNullOrBlank() ||
            existingState?.inboxState.equals(INBOX_STATE_DELETED, ignoreCase = true)
    if (isDeletedOrMerged) return false
    val nowIso = nowUtcIso()
    val isSyncable = isEntryUrlSyncableForDao(existingEntry.url)
    val existingPositionHlc = extractEpubPosition(existingEntry.metadataJson)?.updatedHlc
    val hlc =
        PersistedHlcClock.witnessInTx(
            dao = this,
            nodeId = nodeId,
            remoteHlcValues = listOf(existingPositionHlc, existingEntry.hlc, existingState?.hlc),
        )
    val nextMetadataJson =
        writeEpubPositionIntoMetadata(
            metadataJson = existingEntry.metadataJson,
            position = epubPosition,
            hlc = hlc,
        )
    if (nextMetadataJson != null && nextMetadataJson != existingEntry.metadataJson) {
        upsertEntryPreservingMatchKey(
            existingEntry.copy(
                metadataJson = nextMetadataJson,
                updatedAt = nowIso,
                hlc = hlc,
                isLocalDirty = isSyncable || existingEntry.isLocalDirty,
            )
        )
    }
    persistEpubReadingStateInTx(
        entryId = entryId,
        existingState = existingState,
        overallProgress = overallProgress,
        markFinished = markFinished,
        nowIso = nowIso,
        hlc = hlc,
        isSyncable = isSyncable,
    )
    return true
}

private suspend fun RocheDao.persistEpubReadingStateInTx(
    entryId: String,
    existingState: EntryStateEntity?,
    overallProgress: Double,
    markFinished: Boolean,
    nowIso: String,
    hlc: String,
    isSyncable: Boolean,
) {
    val targetState =
        existingState
            ?: EntryStateEntity(
                entryId = entryId,
                inboxState = INBOX_STATE_NONE,
                updatedAt = nowIso,
            )
    val effectiveReadAt =
        if (markFinished) {
            targetState.readAt?.takeIf { it.isNotBlank() } ?: nowIso
        } else {
            targetState.readAt
        }
    upsertEntryState(
        targetState.copy(
            progress = overallProgress,
            readAt = effectiveReadAt,
            interactionUpdatedAt = nowIso,
            updatedAt = nowIso,
            hlc = hlc,
            isLocalDirty = isSyncable || targetState.isLocalDirty,
        )
    )
}

private fun isEntryUrlSyncableForDao(rawUrl: String?): Boolean {
    val trimmed = rawUrl?.trim().orEmpty()
    return !isLocalDocumentUrl(trimmed) && (trimmed.isEmpty() || isSyncableItemUrl(trimmed))
}

internal suspend fun RocheDao.setItemFavorite(
    itemId: String,
    isFavorite: Boolean,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
) {
    executeInTransaction {
        ensureStarredSpecExists()
        val entry = getEntryById(itemId)
        if (entry != null) {
            val isSyncable = !isLocalDocumentUrl(entry.url)
            val nowIso = nowUtcIso()
            val hlc = PersistedHlcClock.tickInTx(this, nodeId)
            val natKey = collectionEntryNaturalKey(STARRED_COLLECTION_ID, itemId)
            if (isFavorite) {
                deleteTombstone(TOMBSTONE_ENTITY_COLLECTION_ENTRY, natKey)
                upsertCollectionEntry(
                    CollectionEntryEntity(
                        collectionId = STARRED_COLLECTION_ID,
                        entryId = itemId,
                        position = null,
                        addedAt = nowIso,
                        hlc = hlc,
                        isLocalDirty = isSyncable,
                    )
                )
            } else {
                deleteMemberWithTombstoneInTx(
                    collectionId = STARRED_COLLECTION_ID,
                    entryId = itemId,
                    nowIso = nowIso,
                    hlc = hlc,
                    recordTombstone = isSyncable,
                )
            }
            getEntryStateById(itemId)?.let { existingState ->
                upsertEntryState(
                    existingState.copy(
                        interactionUpdatedAt = nowIso,
                        updatedAt = nowIso,
                        hlc = hlc,
                        isLocalDirty = isSyncable || existingState.isLocalDirty,
                    )
                )
            }
        }
    }
}
