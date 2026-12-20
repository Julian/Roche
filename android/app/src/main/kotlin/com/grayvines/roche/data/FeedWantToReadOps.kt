package com.grayvines.roche.data

import com.grayvines.roche.core.LocalMutationNotifier
import com.grayvines.roche.core.RocheLog
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_TITLE
import com.grayvines.roche.core.canonicalYoutubeWatchUrl
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.extractHostTitle
import com.grayvines.roche.core.extractYoutubeVideoId
import com.grayvines.roche.core.isLocalPdfUrl
import com.grayvines.roche.core.isPlaceholderEntryTitle
import com.grayvines.roche.core.isSyncableItemUrl
import com.grayvines.roche.core.itemNaturalKey
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.core.parseTagCsv
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.ensureWantCollectionInDao
import com.grayvines.roche.data.feeds.SharedPdfCacheStore
import com.grayvines.roche.data.feeds.enrichWantToReadItemOnDevice
import com.grayvines.roche.data.feeds.normalizeUserSubmittedUrl
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.attachTagsLocally
import com.grayvines.roche.data.local.deleteItemPreservingHistory
import com.grayvines.roche.data.local.ensureWantToReadSpecExists
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.media.OfflineCacheManager
import com.grayvines.roche.media.findCachedPdfFileForEntry
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.inferContentType
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal data class WantToReadEnrichmentContext(
    val catalog: CatalogStore,
    val publicWebFetcher: PublicWebFetcher,
    val offlineCacheManager: OfflineCacheManager,
    val syncManager: SyncManager,
    val mutationNotifier: LocalMutationNotifier,
    val sharedPdfCacheStore: SharedPdfCacheStore,
    val cacheDir: File?,
    val backgroundScope: CoroutineScope?,
) {
    val database: RocheDatabase
        get() = catalog.database
}

internal suspend fun saveWantToReadUrl(
    context: WantToReadEnrichmentContext,
    inputUrl: String,
    titleOverride: String?,
    tagCsv: String,
    forcedContentType: ContentType?,
    pdfInputStream: InputStream?,
    awaitPdfCacheCopy: Boolean,
    allowOverwriteExistingPdf: Boolean,
): SaveUrlResult {
    val rawNormalized = normalizeUserSubmittedUrl(inputUrl, rewriteYoutubeFeedUrls = false)
    check(rawNormalized.isNotBlank()) { "Enter a valid URL" }
    val ytVideoId = extractYoutubeVideoId(rawNormalized)
    val normalizedUrl = ytVideoId?.let(::canonicalYoutubeWatchUrl) ?: rawNormalized
    val inferredType = forcedContentType ?: inferContentType(normalizedUrl)
    val isLocalPdf = isLocalPdfUrl(normalizedUrl)
    val hostTitle = if (isLocalPdf) "Local PDF" else extractHostTitle(normalizedUrl)
    val cleanTitleOverride = titleOverride?.trim()?.takeIf { it.isNotBlank() }
    val localEntity =
        createSavedItemEntity(
            url = normalizedUrl,
            title = resolveSavedItemTitle(cleanTitleOverride, hostTitle, inferredType),
            hostTitle = hostTitle,
            type = inferredType,
            inboxState = "none",
        )
    val persisted =
        persistWantToReadItemLocally(
            context = context,
            localEntity = localEntity,
            normalizedUrl = normalizedUrl,
            cleanTitleOverride = cleanTitleOverride,
            tags = parseTagCsv(tagCsv),
        )
    val remainingPdfStream =
        handleSharedPdfCacheAttachment(
            context = context,
            persisted = persisted,
            isLocalPdf = isLocalPdf,
            pdfInputStream = pdfInputStream,
            awaitPdfCacheCopy = awaitPdfCacheCopy,
            allowOverwriteExistingPdf = allowOverwriteExistingPdf,
        )
    runWantToReadEnrichment(
        context = context,
        itemId = persisted.row.id,
        url = normalizedUrl,
        hasUserTitleOverride =
            cleanTitleOverride != null &&
                !isPlaceholderEntryTitle(cleanTitleOverride, normalizedUrl),
        pdfInputStream = remainingPdfStream,
    )
    return SaveUrlResult(
        title = persisted.row.title,
        kind = SavedResourceKind.ITEM,
        queueTitle = persisted.queueTitle,
    )
}

internal suspend fun runWantToReadEnrichment(
    context: WantToReadEnrichmentContext,
    itemId: String,
    url: String,
    hasUserTitleOverride: Boolean,
    pdfInputStream: InputStream?,
) {
    val dao = context.database.dao()
    val scope = context.backgroundScope
    if (scope != null) {
        scope.launch {
            copySharedPdfIfPresent(context, itemId, pdfInputStream)
            runSuspendCatching {
                enrichWantToReadItemOnDevice(
                    dao = dao,
                    publicWebFetcher = context.publicWebFetcher,
                    itemId = itemId,
                    url = url,
                    hasUserTitleOverride = hasUserTitleOverride,
                    nodeId = context.syncManager.currentLocalPeerId(),
                    writeLock = context.database.writeLock,
                    cacheDir = context.cacheDir,
                )
            }
                .onFailure { err ->
                    RocheLog.warn(
                        FEED_LOG_TAG,
                        "Background Want to Read enrichment failed",
                        err,
                    )
                }
            context.mutationNotifier.notifyLocalMutation()
        }
    } else {
        copySharedPdfIfPresent(context, itemId, pdfInputStream)
        context.mutationNotifier.notifyLocalMutation()
    }
}

private suspend fun copySharedPdfIfPresent(
    context: WantToReadEnrichmentContext,
    itemId: String,
    stream: InputStream?,
) {
    if (stream == null) return
    copySharedPdfToOfflineCache(context = context, itemId = itemId, stream = stream)
}

private data class PersistedWantItem(
    val row: InboxItemRow,
    val wasNewlyInserted: Boolean,
    val queueTitle: String = WANT_TO_READ_TITLE,
)

private fun resolveSavedItemTitle(
    cleanTitleOverride: String?,
    hostTitle: String,
    inferredType: ContentType,
): String =
    cleanTitleOverride
        ?: if (inferredType == ContentType.PDF) {
            "$hostTitle — PDF"
        } else {
            "$hostTitle — Saved Entry"
        }

private suspend fun handleSharedPdfCacheAttachment(
    context: WantToReadEnrichmentContext,
    persisted: PersistedWantItem,
    isLocalPdf: Boolean,
    pdfInputStream: InputStream?,
    awaitPdfCacheCopy: Boolean,
    allowOverwriteExistingPdf: Boolean,
): InputStream? {
    if (pdfInputStream == null) return null
    val existingCachedPdfPresent =
        isLocalPdf &&
            context.cacheDir != null &&
            findCachedPdfFileForEntry(context.cacheDir, persisted.row.id) != null
    val targetAlreadyProtected = !isLocalPdf || existingCachedPdfPresent
    val refuseOverwrite =
        !persisted.wasNewlyInserted && !allowOverwriteExistingPdf && targetAlreadyProtected
    if (refuseOverwrite) {
        runCatchingIgnoring { pdfInputStream.close() }
        return null
    }
    if (!awaitPdfCacheCopy) return pdfInputStream
    val copied =
        copySharedPdfToOfflineCache(
            context = context,
            itemId = persisted.row.id,
            stream = pdfInputStream,
            allowOverwriteExisting = allowOverwriteExistingPdf,
        )
    if (!copied && isLocalPdf) {
        rollbackFailedLocalPdfSave(context = context, persisted = persisted)
        error("Could not save shared PDF to offline cache (limit reached or already exists)")
    }
    return null
}

private suspend fun rollbackFailedLocalPdfSave(
    context: WantToReadEnrichmentContext,
    persisted: PersistedWantItem,
) {
    if (!persisted.wasNewlyInserted) return
    context.catalog.ensureSystemSeeded()
    val nodeId = context.syncManager.currentLocalPeerId()
    val dao = context.database.dao()
    context.database.inWriteTx {
        dao.deleteItemPreservingHistory(
            itemId = persisted.row.id,
            recordTombstones = false,
            detachWantQueues = true,
            nodeId = nodeId,
        )
    }
    context.offlineCacheManager.evictCachedItemFiles(persisted.row.id)
}

private suspend fun copySharedPdfToOfflineCache(
    context: WantToReadEnrichmentContext,
    itemId: String,
    stream: InputStream,
    allowOverwriteExisting: Boolean = false,
): Boolean {
    val copied =
        context.sharedPdfCacheStore.copyStreamToCache(
            dao = context.database.dao(),
            writeLock = context.database.writeLock,
            itemId = itemId,
            stream = stream,
            allowOverwriteExisting = allowOverwriteExisting,
        )
    if (copied) {
        context.offlineCacheManager.notifyItemFilesChanged(itemId)
    }
    return copied
}

private suspend fun persistWantToReadItemLocally(
    context: WantToReadEnrichmentContext,
    localEntity: InboxItemRow,
    normalizedUrl: String,
    cleanTitleOverride: String?,
    tags: List<String>,
): PersistedWantItem {
    context.catalog.ensureSystemSeeded()
    val nodeId = context.syncManager.currentLocalPeerId()
    return context.database.inWriteTx {
        persistWantToReadInTx(
            dao = context.database.dao(),
            catalog = context.catalog,
            localEntity = localEntity,
            normalizedUrl = normalizedUrl,
            cleanTitleOverride = cleanTitleOverride,
            tags = tags,
            nodeId = nodeId,
        )
    }
}

private suspend fun persistWantToReadInTx(
    dao: RocheDao,
    catalog: CatalogStore,
    localEntity: InboxItemRow,
    normalizedUrl: String,
    cleanTitleOverride: String?,
    tags: List<String>,
    nodeId: String,
): PersistedWantItem {
    val isSyncable = isSyncableItemUrl(normalizedUrl)
    val nowIso = nowUtcIso()
    val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
    val existingItem = findExistingItemForSavedUrl(dao, catalog, localEntity.id, normalizedUrl)
    val targetEntity =
        if (existingItem != null) {
            mergeExistingItemOnResave(existingItem, cleanTitleOverride)
        } else {
            localEntity
        }
    val isVideo =
        ContentType.fromWireValue(targetEntity.contentType) == ContentType.VIDEO ||
            EntryKind.fromWireValue(targetEntity.entryKind) == EntryKind.VIDEO ||
            extractYoutubeVideoId(normalizedUrl) != null
    val (targetQueueId, targetQueueTitle) =
        if (isVideo) {
            val videoSpec = ensureWantCollectionInDao(dao, EntryKind.VIDEO, null, nowIso, nodeId)
            val title = dao.getEntryById(videoSpec.collectionId)?.title ?: "Want: Videos"
            videoSpec.collectionId to title
        } else {
            dao.ensureWantToReadSpecExists(markDirty = isSyncable, nodeId = nodeId)
            if (isSyncable) {
                dao.getEntryById(WANT_TO_READ_COLLECTION_ID)?.let { wantCol ->
                    dao.upsertEntry(
                        wantCol.copy(updatedAt = nowIso, hlc = hlc, isLocalDirty = true)
                    )
                }
            }
            WANT_TO_READ_COLLECTION_ID to WANT_TO_READ_TITLE
        }
    dao.deleteTombstone("item", itemNaturalKey(null, normalizedUrl))
    dao.deleteTombstone(
        TOMBSTONE_ENTITY_COLLECTION_ENTRY,
        collectionEntryNaturalKey(targetQueueId, targetEntity.id),
    )
    dao.upsertItem(targetEntity, markDirty = isSyncable, hlcOverride = hlc, nodeId = nodeId)
    dao.upsertCollectionEntry(
        CollectionEntryEntity(
            collectionId = targetQueueId,
            entryId = targetEntity.id,
            position = null,
            addedAt = nowIso,
            hlc = hlc,
            isLocalDirty = isSyncable,
        )
    )
    attachTagsLocally(
        dao = dao,
        itemId = targetEntity.id,
        tagNames = tags,
        markDirty = isSyncable,
        nodeId = nodeId,
    )
    return PersistedWantItem(
        row = targetEntity,
        wasNewlyInserted = existingItem == null,
        queueTitle = targetQueueTitle,
    )
}

private suspend fun findExistingItemForSavedUrl(
    dao: RocheDao,
    catalog: CatalogStore,
    candidateId: String,
    normalizedUrl: String,
): InboxItemRow? {
    val byId = dao.getItemById(candidateId)
    if (byId != null) return byId
    val canonUrl = canonicalizeSyncUrl(normalizedUrl)
    val ownerId = canonUrl.takeIf { it.isNotEmpty() }?.let { dao.getEntryIdByIdentifier("url", it) }
    val resolvedId = ownerId?.let { catalog.followMergedId(it) ?: it }
    return resolvedId?.let { dao.getItemById(it) }
}

private fun mergeExistingItemOnResave(
    existing: InboxItemRow,
    cleanTitleOverride: String?,
): InboxItemRow {
    val resetReadAt =
        if (existing.inboxState.equals("none", ignoreCase = true)) null else existing.readAt
    return existing.copy(
        title = cleanTitleOverride ?: existing.title,
        readAt = resetReadAt,
        interactionUpdatedAt = nowUtcIso(),
    )
}
