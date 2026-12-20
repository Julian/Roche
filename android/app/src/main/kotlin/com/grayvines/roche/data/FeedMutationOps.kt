package com.grayvines.roche.data

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.LocalMutationNotifier
import com.grayvines.roche.core.RocheLog
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.cleanNonPlaceholderTitle
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.extractHostTitle
import com.grayvines.roche.core.feedNaturalKey
import com.grayvines.roche.core.inferFeedTypeWireValue
import com.grayvines.roche.core.isBareYoutubeHandle
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.isYoutubeChannelOrFeed
import com.grayvines.roche.core.isYoutubeFeedUrl
import com.grayvines.roche.core.isYoutubeUrl
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.core.resolveSubscribedFeedTitle
import com.grayvines.roche.data.feeds.LocalFeedPoller
import com.grayvines.roche.data.feeds.ParsedFeedBatch
import com.grayvines.roche.data.feeds.canonicalizeFeedUrl
import com.grayvines.roche.data.feeds.discoverFeedFromUrl
import com.grayvines.roche.data.feeds.normalizeUserSubmittedUrl
import com.grayvines.roche.data.feeds.validateEditedFeedUrl
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.local.deleteFeedPreservingHistory
import com.grayvines.roche.data.local.updateFeedActiveGraph
import com.grayvines.roche.data.local.updateFeedShowInInboxGraph
import com.grayvines.roche.data.local.updateFeedSiteUrlIfMissingInTx
import com.grayvines.roche.data.local.updateFeedThumbnailIfMissingInTx
import com.grayvines.roche.data.local.updateFeedTitleGraph
import com.grayvines.roche.data.local.updateFeedTypeGraph
import com.grayvines.roche.data.local.updateFeedUrlGraph
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.media.OfflineCacheManager
import com.grayvines.roche.model.FeedType
import java.util.UUID
import kotlinx.coroutines.flow.first

internal data class EditedFeedUrlTarget(
    val url: String,
    val thumbnailUrl: String? = null,
    val title: String? = null,
)

internal fun missingFeedError(feedId: String): Nothing = error("Feed not found: $feedId")

internal fun isYoutubeFeedInput(rawInput: String): Boolean {
    val trimmed = rawInput.trim()
    if (trimmed.isEmpty()) return false
    if (isYoutubeChannelOrFeed(trimmed)) return true
    return isYoutubeUrl(normalizeUserSubmittedUrl(trimmed))
}

internal suspend fun resolveEditedFeedUrlInput(
    publicWebFetcher: PublicWebFetcher,
    existing: FeedRow,
    trimmed: String,
): EditedFeedUrlTarget {
    if (trimmed.isEmpty() || trimmed == existing.url) return EditedFeedUrlTarget(trimmed)
    if (FeedType.fromWireValue(existing.feedType) != FeedType.YOUTUBE) {
        return EditedFeedUrlTarget(trimmed)
    }
    val normalizedCandidate = canonicalizeFeedUrl(normalizeUserSubmittedUrl(trimmed))
    if (isYoutubeFeedUrl(normalizedCandidate)) return EditedFeedUrlTarget(normalizedCandidate)
    val needsYoutubeDiscovery = isBareYoutubeHandle(trimmed) || isYoutubeUrl(normalizedCandidate)
    if (!needsYoutubeDiscovery) return EditedFeedUrlTarget(trimmed)
    val discovered =
        discoverFeedFromUrl(
                publicWebFetcher = publicWebFetcher,
                rawInputUrl = trimmed,
                requestedFeedType = FeedType.YOUTUBE.wireValue,
            )
            .getOrThrow()
    return EditedFeedUrlTarget(
        url = discovered.feedUrl,
        thumbnailUrl = discovered.thumbnailUrl,
        title = discovered.siteTitle,
    )
}

internal suspend fun applyEditedFeedUrl(
    database: RocheDatabase,
    publicWebFetcher: PublicWebFetcher,
    syncManager: SyncManager,
    mutationNotifier: LocalMutationNotifier,
    feedId: String,
    rawNewUrl: String,
): Pair<String, Boolean> {
    val dao = database.dao()
    val nodeId = syncManager.currentLocalPeerId()
    val existingPre = dao.getFeedById(feedId) ?: missingFeedError(feedId)
    val resolvedTarget = resolveEditedFeedUrlInput(publicWebFetcher, existingPre, rawNewUrl.trim())
    val effectiveInput = resolvedTarget.url
    val outcome = database.inWriteTx {
        val existing = dao.getFeedById(feedId) ?: missingFeedError(feedId)
        if (effectiveInput == existing.url) {
            existing.url to false
        } else {
            val feedType = FeedType.fromWireValue(existing.feedType)
            val normalized = validateEditedFeedUrl(effectiveInput, feedType)
            if (canonicalizeSyncUrl(normalized) == canonicalizeSyncUrl(existing.url)) {
                existing.url to false
            } else {
                val didUpdate =
                    dao.updateFeedUrlGraph(
                        feedId = feedId,
                        newFeedUrl = normalized,
                        markDirty = isSyncablePublicUrl(normalized),
                        nodeId = nodeId,
                        thumbnailUrl = resolvedTarget.thumbnailUrl,
                        discoveredTitle = resolvedTarget.title,
                    )
                normalized to didUpdate
            }
        }
    }
    if (outcome.second) {
        mutationNotifier.notifyLocalMutation()
    }
    return outcome
}

internal suspend fun deleteFeedLocally(
    database: RocheDatabase,
    syncManager: SyncManager,
    offlineCacheManager: OfflineCacheManager,
    mutationNotifier: LocalMutationNotifier,
    feedId: String,
): String {
    val dao = database.dao()
    val nodeId = syncManager.currentLocalPeerId()
    val (deletedTitle, evictedIds) =
        database.inWriteTx {
            val existing = dao.getFeedById(feedId)
            val isLocalOnly = existing != null && !isSyncablePublicUrl(existing.url)
            val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
            if (existing != null) {
                recordDeletedFeedTombstones(dao, existing, hlc, isLocalOnly)
            }
            val ids =
                dao.deleteFeedPreservingHistory(
                    feedId = feedId,
                    recordTombstones = !isLocalOnly,
                    nodeId = nodeId,
                    hlcOverride = hlc,
                )
            (existing?.title ?: feedId) to ids
        }
    for (itemId in evictedIds) {
        if (dao.getEntryContentById(itemId) == null) {
            offlineCacheManager.evictCachedItemFiles(itemId)
        }
    }
    mutationNotifier.notifyLocalMutation()
    return deletedTitle
}

internal suspend fun subscribeFeedLocally(
    database: RocheDatabase,
    publicWebFetcher: PublicWebFetcher,
    settings: SettingsRepository,
    url: String,
    titleOverride: String?,
    prefetchedBatch: ParsedFeedBatch? = null,
    discoveredSiteTitle: String? = null,
    discoveredSiteUrl: String? = null,
    discoveredThumbnailUrl: String? = null,
    requestedFeedType: FeedType? = null,
    showInInbox: Boolean? = null,
): String {
    val dao = database.dao()
    val canonicalUrl = canonicalizeFeedUrl(url)
    val cleanTitleOverride = cleanNonPlaceholderTitle(titleOverride, url, canonicalUrl)
    val fallbackTitle =
        cleanTitleOverride
            ?: cleanNonPlaceholderTitle(prefetchedBatch?.title, canonicalUrl)
            ?: cleanNonPlaceholderTitle(discoveredSiteTitle, canonicalUrl)
            ?: extractHostTitle(url)
    val currentSettings = settings.settings.first()
    val nodeId = currentSettings.peerId.ifBlank { DEFAULT_LOCAL_HLC_NODE }
    val prepared =
        upsertOrUnarchiveFeedLocked(
            database = database,
            rawUrl = url,
            canonicalUrl = canonicalUrl,
            cleanTitleOverride = cleanTitleOverride,
            fallbackTitle = fallbackTitle,
            nodeId = nodeId,
            hasPrefetchedBatch = prefetchedBatch != null,
            requestedFeedType = requestedFeedType,
            discoveredSiteUrl = discoveredSiteUrl,
            discoveredThumbnailUrl = discoveredThumbnailUrl,
            showInInbox = showInInbox,
        )
    val subscribedEntity = prepared.first ?: return prepared.second
    LocalFeedPoller.pollFeed(
            dao = dao,
            publicWebFetcher = publicWebFetcher,
            feed = subscribedEntity,
            localPeerId = currentSettings.peerId,
            prefetchedBatch = prefetchedBatch,
            writeLock = database.writeLock,
        )
        .onFailure { err ->
            RocheLog.warn(
                FEED_LOG_TAG,
                "Initial poll failed for subscribed feed $canonicalUrl",
                err,
            )
        }
    return dao.getFeedById(subscribedEntity.id)?.title ?: subscribedEntity.title
}

internal suspend fun recordDeletedFeedTombstones(
    dao: RocheDao,
    existing: FeedRow,
    hlc: String,
    isLocalOnly: Boolean,
) {
    val deletedAtIso = nowUtcIso()
    dao.upsertTombstone(
        TombstoneEntity(
            entityType = "feed",
            naturalKey = feedNaturalKey(existing.url),
            deletedAt = deletedAtIso,
            hlc = hlc,
            isLocalDirty = !isLocalOnly,
        )
    )
    dao.upsertTombstone(
        TombstoneEntity(
            entityType = "feed",
            naturalKey = existing.id,
            deletedAt = deletedAtIso,
            hlc = hlc,
            isLocalDirty = !isLocalOnly,
        )
    )
}

internal suspend fun upsertOrUnarchiveFeedLocked(
    database: RocheDatabase,
    rawUrl: String,
    canonicalUrl: String,
    cleanTitleOverride: String?,
    fallbackTitle: String,
    nodeId: String,
    hasPrefetchedBatch: Boolean,
    requestedFeedType: FeedType? = null,
    discoveredSiteUrl: String? = null,
    discoveredThumbnailUrl: String? = null,
    showInInbox: Boolean? = null,
): Pair<FeedRow?, String> = database.inWriteTx {
    val dao = database.dao()
    val isPublic = isSyncablePublicUrl(canonicalUrl)
    val resolvedNewType = resolveNewFeedTypeWire(rawUrl, requestedFeedType)
    val (existingLocal, newFeedId) = resolveFeedSubscriptionTarget(dao, canonicalUrl)
    if (existingLocal != null && !existingLocal.isActive) {
        reactivateArchivedFeedLocked(
            dao = dao,
            existingLocal = existingLocal,
            cleanTitleOverride = cleanTitleOverride,
            fallbackTitle = fallbackTitle,
            requestedFeedType = requestedFeedType,
            nodeId = nodeId,
            hasPrefetchedBatch = hasPrefetchedBatch,
            discoveredSiteUrl = discoveredSiteUrl,
            discoveredThumbnailUrl = discoveredThumbnailUrl,
            showInInbox = showInInbox,
        )
    } else {
        val entity =
            buildActiveSubscriptionFeedRow(
                dao = dao,
                existingLocal = existingLocal,
                newFeedId = newFeedId,
                canonicalUrl = canonicalUrl,
                fallbackTitle = fallbackTitle,
                cleanTitleOverride = cleanTitleOverride,
                resolvedNewType = resolvedNewType,
                requestedFeedType = requestedFeedType,
                isPublic = isPublic,
                nodeId = nodeId,
                discoveredSiteUrl = discoveredSiteUrl,
                discoveredThumbnailUrl = discoveredThumbnailUrl,
                showInInbox = showInInbox,
            )
        val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
        dao.upsertFeed(
            feed = entity,
            markDirty = isPublic,
            hlcOverride = hlc,
            nodeId = nodeId,
        )
        entity to entity.title
    }
}

private suspend fun resolveFeedSubscriptionTarget(
    dao: RocheDao,
    canonicalUrl: String,
): Pair<FeedRow?, String> {
    val canonTarget = canonicalizeSyncUrl(canonicalUrl)
    val detId = deterministicFeedId(canonTarget)
    val allFeeds = dao.getAllFeeds()
    val existingByUrl = allFeeds.firstOrNull { canonicalizeSyncUrl(it.url) == canonTarget }
    val existingByDetId = if (existingByUrl == null) dao.getFeedById(detId) else null
    val matchingExisting =
        existingByUrl ?: existingByDetId?.takeIf { canonicalizeSyncUrl(it.url) == canonTarget }
    val newFeedId =
        if (existingByDetId != null && matchingExisting == null) {
            UUID.randomUUID().toString()
        } else {
            detId
        }
    dao.deleteTombstone("feed", feedNaturalKey(canonicalUrl))
    dao.deleteTombstone("feed", matchingExisting?.id ?: newFeedId)
    return matchingExisting to newFeedId
}

private suspend fun buildActiveSubscriptionFeedRow(
    dao: RocheDao,
    existingLocal: FeedRow?,
    newFeedId: String,
    canonicalUrl: String,
    fallbackTitle: String,
    cleanTitleOverride: String?,
    resolvedNewType: String,
    requestedFeedType: FeedType?,
    isPublic: Boolean,
    nodeId: String,
    discoveredSiteUrl: String? = null,
    discoveredThumbnailUrl: String? = null,
    showInInbox: Boolean? = null,
): FeedRow {
    val cleanSiteUrl = discoveredSiteUrl?.trim()?.takeIf(::isSyncablePublicUrl)
    if (existingLocal == null) {
        return FeedRow(
            id = newFeedId,
            title = fallbackTitle,
            url = canonicalUrl,
            siteUrl = cleanSiteUrl,
            feedType = resolvedNewType,
            lastPolled = null,
            showInInbox = showInInbox ?: true,
            thumbnailUrl = discoveredThumbnailUrl,
        )
    }
    val nextFeedType =
        applyFeedTypeIfToggleable(
            dao = dao,
            existingLocal = existingLocal,
            requestedFeedType = requestedFeedType?.takeIf { it == FeedType.PODCAST },
            markDirty = isPublic,
            nodeId = nodeId,
        )
    val resolvedTitle =
        resolveSubscribedFeedTitle(
            existingTitle = existingLocal.title,
            existingUrl = existingLocal.url,
            cleanTitleOverride = cleanTitleOverride,
            fallbackTitle = fallbackTitle,
        )
    return existingLocal.copy(
        title = resolvedTitle,
        siteUrl = existingLocal.siteUrl?.takeIf { it.isNotBlank() } ?: cleanSiteUrl,
        feedType = nextFeedType,
        isActive = true,
        showInInbox = showInInbox ?: existingLocal.showInInbox,
        thumbnailUrl = existingLocal.thumbnailUrl ?: discoveredThumbnailUrl,
    )
}

private fun resolveNewFeedTypeWire(rawUrl: String, requestedFeedType: FeedType?): String {
    val inferredType = inferFeedTypeWireValue(rawUrl)
    return if (requestedFeedType == FeedType.PODCAST && inferredType == "rss") {
        FeedType.PODCAST.wireValue
    } else {
        inferredType
    }
}

private suspend fun reactivateArchivedFeedLocked(
    dao: RocheDao,
    existingLocal: FeedRow,
    cleanTitleOverride: String?,
    fallbackTitle: String,
    requestedFeedType: FeedType?,
    nodeId: String,
    hasPrefetchedBatch: Boolean,
    discoveredSiteUrl: String? = null,
    discoveredThumbnailUrl: String? = null,
    showInInbox: Boolean? = null,
): Pair<FeedRow?, String> {
    val syncable = isSyncablePublicUrl(existingLocal.url)
    dao.updateFeedActiveGraph(
        feedId = existingLocal.id,
        isActive = true,
        markDirty = syncable,
        nodeId = nodeId,
    )
    val nextShowInInbox =
        applyReactivatedShowInInboxInTx(dao, existingLocal, showInInbox, syncable, nodeId)
    val nextTitle =
        resolveSubscribedFeedTitle(
            existingTitle = existingLocal.title,
            existingUrl = existingLocal.url,
            cleanTitleOverride = cleanTitleOverride,
            fallbackTitle = fallbackTitle,
        )
    if (nextTitle != existingLocal.title) {
        dao.updateFeedTitleGraph(
            feedId = existingLocal.id,
            cleanTitle = nextTitle,
            markDirty = syncable,
            nodeId = nodeId,
        )
    }
    val nextFeedType =
        applyFeedTypeIfToggleable(
            dao = dao,
            existingLocal = existingLocal,
            requestedFeedType = requestedFeedType,
            markDirty = syncable,
            nodeId = nodeId,
        )
    val (filledSiteUrl, filledThumb) =
        backfillReactivatedFeedSiteAndThumbInTx(
            dao = dao,
            existingLocal = existingLocal,
            discoveredSiteUrl = discoveredSiteUrl,
            discoveredThumbnailUrl = discoveredThumbnailUrl,
            syncable = syncable,
            nodeId = nodeId,
        )
    val entityToPoll =
        if (hasPrefetchedBatch) {
            existingLocal.copy(
                title = nextTitle,
                siteUrl = existingLocal.siteUrl ?: filledSiteUrl,
                feedType = nextFeedType,
                isActive = true,
                showInInbox = nextShowInInbox,
                thumbnailUrl = existingLocal.thumbnailUrl ?: filledThumb,
            )
        } else {
            null
        }
    return entityToPoll to nextTitle
}

private suspend fun applyReactivatedShowInInboxInTx(
    dao: RocheDao,
    existingLocal: FeedRow,
    showInInbox: Boolean?,
    syncable: Boolean,
    nodeId: String,
): Boolean {
    if (showInInbox == null || showInInbox == existingLocal.showInInbox) {
        return existingLocal.showInInbox
    }
    dao.updateFeedShowInInboxGraph(
        feedId = existingLocal.id,
        showInInbox = showInInbox,
        markDirty = syncable,
        nodeId = nodeId,
    )
    return showInInbox
}

private suspend fun backfillReactivatedFeedSiteAndThumbInTx(
    dao: RocheDao,
    existingLocal: FeedRow,
    discoveredSiteUrl: String?,
    discoveredThumbnailUrl: String?,
    syncable: Boolean,
    nodeId: String,
): Pair<String?, String?> {
    val filledSiteUrl =
        discoveredSiteUrl
            ?.trim()
            ?.takeIf { existingLocal.siteUrl.isNullOrBlank() }
            ?.takeIf {
                dao.updateFeedSiteUrlIfMissingInTx(existingLocal.id, it, syncable, nodeId)
            }
    val filledThumb =
        discoveredThumbnailUrl
            ?.trim()
            ?.takeIf { existingLocal.thumbnailUrl.isNullOrBlank() }
            ?.takeIf {
                dao.updateFeedThumbnailIfMissingInTx(
                    feedId = existingLocal.id,
                    thumbnailUrl = it,
                    nowIso = nowUtcIso(),
                    nodeId = nodeId,
                    markDirty = syncable,
                )
            }
    return filledSiteUrl to filledThumb
}

private suspend fun applyFeedTypeIfToggleable(
    dao: RocheDao,
    existingLocal: FeedRow,
    requestedFeedType: FeedType?,
    markDirty: Boolean,
    nodeId: String,
): String {
    val currentType = FeedType.fromWireValue(existingLocal.feedType)
    val canToggle =
        requestedFeedType != null &&
            (requestedFeedType == FeedType.RSS || requestedFeedType == FeedType.PODCAST) &&
            (currentType == FeedType.RSS || currentType == FeedType.PODCAST) &&
            currentType != requestedFeedType
    if (!canToggle) return existingLocal.feedType
    dao.updateFeedTypeGraph(
        feedId = existingLocal.id,
        targetFeedType = requestedFeedType.wireValue,
        markDirty = markDirty,
        nodeId = nodeId,
    )
    return requestedFeedType.wireValue
}
