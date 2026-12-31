package com.grayvines.roche.data

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.FeedSettingKeys
import com.grayvines.roche.core.LocalMutationNotifier
import com.grayvines.roche.core.RocheLog
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.cleanNonPlaceholderTitle
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.extractHostTitle
import com.grayvines.roche.core.feedNaturalKey
import com.grayvines.roche.core.inferFeedTypeWireValue
import com.grayvines.roche.core.isBareYoutubeHandle
import com.grayvines.roche.core.isPlaceholderFeedTitle
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.isYoutubeChannelOrFeed
import com.grayvines.roche.core.isYoutubeFeedUrl
import com.grayvines.roche.core.isYoutubeUrl
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.core.resolveSubscribedFeedTitle
import com.grayvines.roche.data.feeds.LocalFeedPoller
import com.grayvines.roche.data.feeds.ParsedFeedBatch
import com.grayvines.roche.data.feeds.canonicalizeFeedUrl
import com.grayvines.roche.data.feeds.defaultFeedMigrationLoopGuard
import com.grayvines.roche.data.feeds.discoverFeedFromUrl
import com.grayvines.roche.data.feeds.normalizeUserSubmittedUrl
import com.grayvines.roche.data.feeds.validateEditedFeedUrl
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.local.deleteFeedPreservingHistory
import com.grayvines.roche.data.local.stampFeedUserEditedSettingsInTx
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

internal data class SubscribedFeedResult(
    val feedId: String,
    val title: String,
    val outcome: FeedSubscribeOutcome,
)

private data class PreparedFeedSubscription(
    val feedId: String,
    val title: String,
    val entityToPoll: FeedRow?,
    val outcome: FeedSubscribeOutcome,
)

private data class FeedSubscriptionSpec(
    val canonicalUrl: String,
    val explicitTitleOverride: String?,
    val fallbackTitle: String,
    val nodeId: String,
    val hasPrefetchedBatch: Boolean,
    val explicitFeedType: FeedType?,
    val resolvedFeedType: FeedType?,
    val discoveredSiteUrl: String?,
    val discoveredThumbnailUrl: String?,
    val showInInbox: Boolean?,
)

private data class EditedFeedUrlTarget(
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

private suspend fun resolveEditedFeedUrlInput(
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
                explicitFeedType = FeedType.YOUTUBE,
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
        defaultFeedMigrationLoopGuard.clear(feedId)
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
    defaultFeedMigrationLoopGuard.clear(feedId)
    mutationNotifier.notifyLocalMutation()
    return deletedTitle
}

internal suspend fun subscribeFeedLocally(
    database: RocheDatabase,
    publicWebFetcher: PublicWebFetcher,
    settings: SettingsRepository,
    url: String,
    titleOverride: String?,
    submittedUrl: String = url,
    prefetchedBatch: ParsedFeedBatch? = null,
    discoveredSiteTitle: String? = null,
    discoveredSiteUrl: String? = null,
    discoveredThumbnailUrl: String? = null,
    explicitFeedType: FeedType? = null,
    resolvedFeedType: FeedType? = null,
    showInInbox: Boolean? = null,
): SubscribedFeedResult {
    val dao = database.dao()
    val canonicalUrl = canonicalizeFeedUrl(url)
    val (explicitTitleOverride, fallbackTitle) =
        resolveFeedSubscriptionTitles(
            titleOverride = titleOverride,
            prefetchedTitle = prefetchedBatch?.title,
            discoveredSiteTitle = discoveredSiteTitle,
            canonicalUrl = canonicalUrl,
            submittedUrl = submittedUrl,
        )
    val currentSettings = settings.settings.first()
    val nodeId = currentSettings.peerId.ifBlank { DEFAULT_LOCAL_HLC_NODE }
    val prepared =
        upsertOrUnarchiveFeedLocked(
            database = database,
            spec =
                FeedSubscriptionSpec(
                    canonicalUrl = canonicalUrl,
                    explicitTitleOverride = explicitTitleOverride,
                    fallbackTitle = fallbackTitle,
                    nodeId = nodeId,
                    hasPrefetchedBatch = prefetchedBatch != null,
                    explicitFeedType = explicitFeedType,
                    resolvedFeedType = resolvedFeedType,
                    discoveredSiteUrl = discoveredSiteUrl,
                    discoveredThumbnailUrl = discoveredThumbnailUrl,
                    showInInbox = showInInbox,
                ),
        )
    prepared.entityToPoll?.let { subscribedEntity ->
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
    }
    return SubscribedFeedResult(
        feedId = prepared.feedId,
        title = dao.getFeedById(prepared.feedId)?.title ?: prepared.title,
        outcome = prepared.outcome,
    )
}

private fun resolveFeedSubscriptionTitles(
    titleOverride: String?,
    prefetchedTitle: String?,
    discoveredSiteTitle: String?,
    canonicalUrl: String,
    submittedUrl: String,
): Pair<String?, String> {
    val rawCleanOverride = cleanNonPlaceholderTitle(titleOverride, canonicalUrl, submittedUrl)
    val overrideIsPlaceholder =
        rawCleanOverride != null &&
            (isPlaceholderFeedTitle(rawCleanOverride, canonicalUrl) ||
                isPlaceholderFeedTitle(rawCleanOverride, submittedUrl))
    val explicitTitleOverride = rawCleanOverride?.takeUnless { overrideIsPlaceholder }
    val discoveredTitle =
        cleanNonPlaceholderTitle(prefetchedTitle, canonicalUrl, submittedUrl)
            ?: cleanNonPlaceholderTitle(discoveredSiteTitle, canonicalUrl, submittedUrl)
    val fallbackTitle =
        explicitTitleOverride
            ?: discoveredTitle
            ?: rawCleanOverride
            ?: extractHostTitle(canonicalUrl)
    return explicitTitleOverride to fallbackTitle
}

private suspend fun recordDeletedFeedTombstones(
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

private suspend fun upsertOrUnarchiveFeedLocked(
    database: RocheDatabase,
    spec: FeedSubscriptionSpec,
): PreparedFeedSubscription = database.inWriteTx {
    val dao = database.dao()
    val (existingLocal, newFeedId) = resolveFeedSubscriptionTarget(dao, spec.canonicalUrl)
    if (existingLocal != null && !existingLocal.isActive) {
        reactivateArchivedFeedLocked(dao = dao, existingLocal = existingLocal, spec = spec)
    } else {
        upsertActiveSubscriptionLocked(
            dao = dao,
            existingLocal = existingLocal,
            newFeedId = newFeedId,
            spec = spec,
        )
    }
}

private suspend fun upsertActiveSubscriptionLocked(
    dao: RocheDao,
    existingLocal: FeedRow?,
    newFeedId: String,
    spec: FeedSubscriptionSpec,
): PreparedFeedSubscription {
    val isPublic = isSyncablePublicUrl(spec.canonicalUrl)
    val resolvedNewType =
        resolveNewFeedTypeWire(
            canonicalUrl = spec.canonicalUrl,
            explicitFeedType = spec.explicitFeedType,
            resolvedFeedType = spec.resolvedFeedType,
        )
    val entity =
        buildActiveSubscriptionFeedRow(
            dao = dao,
            existingLocal = existingLocal,
            newFeedId = newFeedId,
            resolvedNewType = resolvedNewType,
            isPublic = isPublic,
            spec = spec,
        )
    if (existingLocal == null || entity != existingLocal) {
        val hlc = PersistedHlcClock.tickInTx(dao, spec.nodeId)
        dao.upsertFeed(
            feed = entity,
            markDirty = isPublic,
            hlcOverride = hlc,
            nodeId = spec.nodeId,
        )
        val stampedFields = collectSubscriptionEditedSettingFields(existingLocal, entity, spec)
        if (stampedFields.isNotEmpty()) {
            dao.stampFeedUserEditedSettingsInTx(
                feedId = entity.id,
                fields = stampedFields,
                markDirty = isPublic,
                nodeId = spec.nodeId,
            )
        }
    }
    val outcome =
        if (existingLocal == null) {
            FeedSubscribeOutcome.SUBSCRIBED
        } else {
            FeedSubscribeOutcome.ALREADY_SUBSCRIBED
        }
    return PreparedFeedSubscription(
        feedId = entity.id,
        title = entity.title,
        entityToPoll = if (existingLocal == null || spec.hasPrefetchedBatch) entity else null,
        outcome = outcome,
    )
}

private fun collectSubscriptionEditedSettingFields(
    existingLocal: FeedRow?,
    entity: FeedRow,
    spec: FeedSubscriptionSpec,
): List<String> = buildList {
    if (
        existingLocal != null &&
            spec.explicitTitleOverride != null &&
            entity.title != existingLocal.title
    ) {
        add(FeedSettingKeys.FEED_TITLE)
    }
    if (
        existingLocal == null &&
            spec.explicitFeedType == FeedType.RSS &&
            entity.feedType == FeedType.RSS.wireValue
    ) {
        add(FeedSettingKeys.FEED_TYPE)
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
    resolvedNewType: String,
    isPublic: Boolean,
    spec: FeedSubscriptionSpec,
): FeedRow {
    val cleanSiteUrl = spec.discoveredSiteUrl?.trim()?.takeIf(::isSyncablePublicUrl)
    if (existingLocal == null) {
        return FeedRow(
            id = newFeedId,
            title = spec.fallbackTitle,
            url = spec.canonicalUrl,
            siteUrl = cleanSiteUrl,
            feedType = resolvedNewType,
            lastPolled = null,
            showInInbox = spec.showInInbox ?: true,
            thumbnailUrl = spec.discoveredThumbnailUrl,
        )
    }
    val nextFeedType =
        applyFeedTypeIfToggleable(
            dao = dao,
            existingLocal = existingLocal,
            requestedFeedType = spec.explicitFeedType?.takeIf { it == FeedType.PODCAST },
            markDirty = isPublic,
            nodeId = spec.nodeId,
        )
    val resolvedTitle =
        resolveSubscribedFeedTitle(
            existingTitle = existingLocal.title,
            existingUrl = existingLocal.url,
            cleanTitleOverride = spec.explicitTitleOverride,
            fallbackTitle = spec.fallbackTitle,
        )
    return existingLocal.copy(
        title = resolvedTitle,
        siteUrl = existingLocal.siteUrl?.takeIf { it.isNotBlank() } ?: cleanSiteUrl,
        feedType = nextFeedType,
        isActive = true,
        showInInbox = spec.showInInbox ?: existingLocal.showInInbox,
        thumbnailUrl = existingLocal.thumbnailUrl ?: spec.discoveredThumbnailUrl,
    )
}

private fun resolveNewFeedTypeWire(
    canonicalUrl: String,
    explicitFeedType: FeedType?,
    resolvedFeedType: FeedType?,
): String {
    val inferredType = inferFeedTypeWireValue(canonicalUrl)
    if (inferredType == FeedType.YOUTUBE.wireValue || inferredType == FeedType.ARXIV.wireValue) {
        return inferredType
    }
    return when {
        explicitFeedType == FeedType.PODCAST -> FeedType.PODCAST.wireValue
        explicitFeedType == FeedType.RSS -> FeedType.RSS.wireValue
        resolvedFeedType == FeedType.PODCAST || inferredType == FeedType.PODCAST.wireValue ->
            FeedType.PODCAST.wireValue
        else -> inferredType
    }
}

private suspend fun reactivateArchivedFeedLocked(
    dao: RocheDao,
    existingLocal: FeedRow,
    spec: FeedSubscriptionSpec,
): PreparedFeedSubscription {
    val syncable = isSyncablePublicUrl(existingLocal.url)
    dao.updateFeedActiveGraph(
        feedId = existingLocal.id,
        isActive = true,
        markDirty = syncable,
        nodeId = spec.nodeId,
    )
    val nextShowInInbox =
        applyReactivatedShowInInboxInTx(dao, existingLocal, spec.showInInbox, syncable, spec.nodeId)
    val nextTitle = applyReactivatedTitleInTx(dao, existingLocal, spec, syncable)
    val nextFeedType =
        applyFeedTypeIfToggleable(
            dao = dao,
            existingLocal = existingLocal,
            requestedFeedType = spec.explicitFeedType,
            markDirty = syncable,
            nodeId = spec.nodeId,
        )
    val (filledSiteUrl, filledThumb) =
        backfillReactivatedFeedSiteAndThumbInTx(
            dao = dao,
            existingLocal = existingLocal,
            discoveredSiteUrl = spec.discoveredSiteUrl,
            discoveredThumbnailUrl = spec.discoveredThumbnailUrl,
            syncable = syncable,
            nodeId = spec.nodeId,
        )
    val entityToPoll =
        if (spec.hasPrefetchedBatch) {
            buildReactivatedPollRow(
                existingLocal = existingLocal,
                nextTitle = nextTitle,
                nextFeedType = nextFeedType,
                nextShowInInbox = nextShowInInbox,
                filledSiteUrl = filledSiteUrl,
                filledThumb = filledThumb,
            )
        } else {
            null
        }
    return PreparedFeedSubscription(
        feedId = existingLocal.id,
        title = nextTitle,
        entityToPoll = entityToPoll,
        outcome = FeedSubscribeOutcome.RESUMED,
    )
}

private suspend fun applyReactivatedTitleInTx(
    dao: RocheDao,
    existingLocal: FeedRow,
    spec: FeedSubscriptionSpec,
    syncable: Boolean,
): String {
    val nextTitle =
        resolveSubscribedFeedTitle(
            existingTitle = existingLocal.title,
            existingUrl = existingLocal.url,
            cleanTitleOverride = spec.explicitTitleOverride,
            fallbackTitle = spec.fallbackTitle,
        )
    if (nextTitle != existingLocal.title) {
        dao.updateFeedTitleGraph(
            feedId = existingLocal.id,
            cleanTitle = nextTitle,
            markDirty = syncable,
            nodeId = spec.nodeId,
            recordUserEdit = spec.explicitTitleOverride != null,
        )
    }
    return nextTitle
}

private fun buildReactivatedPollRow(
    existingLocal: FeedRow,
    nextTitle: String,
    nextFeedType: String,
    nextShowInInbox: Boolean,
    filledSiteUrl: String?,
    filledThumb: String?,
): FeedRow =
    existingLocal.copy(
        title = nextTitle,
        siteUrl = existingLocal.siteUrl ?: filledSiteUrl,
        feedType = nextFeedType,
        isActive = true,
        showInInbox = nextShowInInbox,
        thumbnailUrl = existingLocal.thumbnailUrl ?: filledThumb,
    )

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
