package com.grayvines.roche.data.local

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.ENTRY_KIND_CHANNEL
import com.grayvines.roche.core.ENTRY_KIND_COLLECTION
import com.grayvines.roche.core.ENTRY_KIND_PODCAST
import com.grayvines.roche.core.ENTRY_KIND_PODCAST_EPISODE
import com.grayvines.roche.core.ENTRY_KIND_PUBLICATION
import com.grayvines.roche.core.ENTRY_KIND_VIDEO
import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.TOMBSTONE_ENTITY_FEED
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ITEM
import com.grayvines.roche.core.buildYoutubeChannelUrl
import com.grayvines.roche.core.buildYoutubePlaylistUrl
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.compareHlc
import com.grayvines.roche.core.extractHostTitle
import com.grayvines.roche.core.extractYoutubeFeedChannelId
import com.grayvines.roche.core.extractYoutubePlaylistId
import com.grayvines.roche.core.feedNaturalKey
import com.grayvines.roche.core.inferContentTypeWireValue
import com.grayvines.roche.core.isEntryUserEdited
import com.grayvines.roche.core.isHttpsUrl
import com.grayvines.roche.core.isPlaceholderFeedTitle
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.isUrlPlaceholderFeedTitle
import com.grayvines.roche.core.normalizeConsecutiveFailures
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.core.resolveAndValidateFaviconUrl
import com.grayvines.roche.model.NewEpisodesAction
import com.grayvines.roche.model.PodcastFeedSettings
import com.grayvines.roche.model.VolumeBoost
import com.grayvines.roche.model.normalized
import com.grayvines.roche.model.sanitizePodcastFilter
import com.grayvines.roche.model.sanitizePodcastMinDuration
import com.grayvines.roche.model.sanitizePodcastPlaybackSpeed
import com.grayvines.roche.model.sanitizePodcastSkipSeconds

private const val SOURCE_TYPE_YOUTUBE = "youtube"

internal fun entryKindForFeedTypeWire(feedType: String): String =
    when {
        feedType.equals("arxiv", ignoreCase = true) -> ENTRY_KIND_COLLECTION
        feedType.equals(SOURCE_TYPE_YOUTUBE, ignoreCase = true) -> ENTRY_KIND_CHANNEL
        feedType.equals(FEED_TYPE_PODCAST, ignoreCase = true) -> ENTRY_KIND_PODCAST
        else -> ENTRY_KIND_PUBLICATION
    }

internal suspend fun RocheDao.upsertFeed(
    feed: FeedRow,
    markDirty: Boolean = false,
    hlcOverride: String? = null,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
) {
    executeInTransaction {
        val nowIso = feed.lastPolled ?: nowUtcIso()
        val existingEntry = getEntryById(feed.id)
        val existingSource = getFeedSourceById(feed.id)
        val effectiveHlc =
            resolveFeedEffectiveHlc(feed, existingSource, nowIso, markDirty, hlcOverride, nodeId)
        val isYoutube = feed.feedType.equals(SOURCE_TYPE_YOUTUBE, ignoreCase = true)
        val youtubeChannelId = if (isYoutube) extractYoutubeFeedChannelId(feed.url) else null
        val youtubePlaylistId = if (isYoutube) extractYoutubePlaylistId(feed.url) else null
        val fallbackSiteUrl =
            youtubeChannelId?.let(::buildYoutubeChannelUrl)
                ?: youtubePlaylistId?.let(::buildYoutubePlaylistUrl)
        val resolvedFeed =
            if (feed.siteUrl.isNullOrBlank() && fallbackSiteUrl != null) {
                feed.copy(siteUrl = fallbackSiteUrl)
            } else {
                feed
            }
        val cleanTitle = resolveUpsertFeedTitle(resolvedFeed, existingSource)
        upsertEntry(
            buildUpsertFeedEntry(
                resolvedFeed,
                existingEntry,
                cleanTitle,
                nowIso,
                effectiveHlc,
                markDirty,
            )
        )
        upsertCollectionSpec(
            CollectionSpecEntity(
                collectionId = resolvedFeed.id,
                slug = null,
                role = "feed",
                ruleJson = null,
                color = null,
            )
        )
        upsertFeedSource(
            buildUpsertFeedSource(resolvedFeed, existingSource, cleanTitle, effectiveHlc, markDirty)
        )
        val canonUrl = canonicalizeSyncUrl(resolvedFeed.url)
        if (canonUrl.isNotEmpty()) {
            insertEntryIdentifierIgnore(
                EntryIdentifierEntity("feed_url", canonUrl, resolvedFeed.id)
            )
        }
        if (youtubeChannelId != null) {
            insertEntryIdentifierIgnore(
                EntryIdentifierEntity(SOURCE_TYPE_YOUTUBE, youtubeChannelId, resolvedFeed.id)
            )
        }
        clearFallbackFeedTitleForFeed(resolvedFeed.id)
    }
}

private fun resolveUpsertFeedTitle(feed: FeedRow, existingSource: FeedSourceEntity?): String {
    val rawClean = feed.title.trim().ifBlank { feed.url }
    val existingValid =
        existingSource?.feedTitle?.trim()?.takeIf {
            it.isNotEmpty() && !isUrlPlaceholderFeedTitle(it, feed.url)
        }
    return if (existingValid != null && isUrlPlaceholderFeedTitle(rawClean, feed.url)) {
        existingValid
    } else {
        rawClean
    }
}

private suspend fun RocheDao.resolveFeedEffectiveHlc(
    feed: FeedRow,
    existingSource: FeedSourceEntity?,
    nowIso: String,
    markDirty: Boolean,
    hlcOverride: String?,
    nodeId: String,
): String =
    hlcOverride
        ?: if (markDirty) {
            PersistedHlcClock.tickInTx(this, nodeId)
        } else {
            feed.hlc.takeIf { it.isNotBlank() }
                ?: existingSource?.hlc?.takeIf { it.isNotBlank() }
                ?: HlcTimestamp.fromIsoOrEpoch(nowIso, nodeId).encode()
        }

private fun buildUpsertFeedEntry(
    feed: FeedRow,
    existingEntry: EntryEntity?,
    cleanTitle: String,
    nowIso: String,
    effectiveHlc: String,
    markDirty: Boolean,
): EntryEntity =
    EntryEntity(
        id = feed.id,
        kind = existingEntry?.kind ?: entryKindForFeedTypeWire(feed.feedType),
        title = cleanTitle,
        creatorsJson = existingEntry?.creatorsJson ?: "[]",
        url = feed.siteUrl ?: existingEntry?.url ?: feed.url,
        publishedAt = existingEntry?.publishedAt,
        releaseYear = existingEntry?.releaseYear,
        summary = feed.description ?: existingEntry?.summary,
        thumbnailUrl = feed.thumbnailUrl ?: existingEntry?.thumbnailUrl,
        metadataJson = existingEntry?.metadataJson ?: "{}",
        mergedIntoId = existingEntry?.mergedIntoId,
        createdAt =
            existingEntry?.createdAt?.takeIf { it.isNotBlank() }
                ?: feed.createdAt?.takeIf { it.isNotBlank() }
                ?: nowIso,
        updatedAt = if (markDirty) nowUtcIso() else existingEntry?.updatedAt ?: nowIso,
        hlc = effectiveHlc,
        isLocalDirty = markDirty || feed.isLocalDirty || existingEntry?.isLocalDirty == true,
    )

private fun buildUpsertFeedSource(
    feed: FeedRow,
    existingSource: FeedSourceEntity?,
    cleanTitle: String,
    effectiveHlc: String,
    markDirty: Boolean,
): FeedSourceEntity =
    FeedSourceEntity(
        collectionId = feed.id,
        feedUrl = feed.url,
        siteUrl = feed.siteUrl ?: existingSource?.siteUrl,
        sourceType = feed.feedType,
        feedTitle = cleanTitle.takeUnless { isUrlPlaceholderFeedTitle(it, feed.url) },
        language = feed.language ?: existingSource?.language,
        pollInterval = feed.pollInterval,
        isActive = feed.isActive,
        lastPolledAt = feed.lastPolled,
        lastPolledBy = feed.lastPolledBy,
        lastError = feed.lastError,
        lastErrorBy = feed.lastErrorBy,
        consecutiveFailures =
            normalizeConsecutiveFailures(feed.lastError, feed.consecutiveFailures),
        autoDownloadEpisodes = feed.autoDownloadEpisodes,
        customPlaybackSpeed = sanitizePodcastPlaybackSpeed(feed.customPlaybackSpeed),
        skipIntroSecs = sanitizePodcastSkipSeconds(feed.skipIntroSecs),
        skipEndingSecs = sanitizePodcastSkipSeconds(feed.skipEndingSecs),
        skipSilence = feed.skipSilence,
        newEpisodesAction = NewEpisodesAction.fromWireValue(feed.newEpisodesAction).wireValue,
        includeFilter = sanitizePodcastFilter(feed.includeFilter),
        excludeFilter = sanitizePodcastFilter(feed.excludeFilter),
        minDurationSecs = sanitizePodcastMinDuration(feed.minDurationSecs),
        hlc = effectiveHlc,
        isLocalDirty = markDirty || feed.isLocalDirty || existingSource?.isLocalDirty == true,
        includeShorts = feed.includeShorts,
        fetchFullContent = feed.fetchFullContent,
        showInInbox = feed.showInInbox,
        volumeBoost = VolumeBoost.fromWireValueOrNull(feed.volumeBoost)?.wireValue,
    )

internal suspend fun RocheDao.upsertFeeds(
    feeds: List<FeedRow>,
    markDirty: Boolean = false,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
) {
    if (feeds.isEmpty()) return
    executeInTransaction {
        for (feed in feeds) {
            upsertFeed(feed, markDirty = markDirty, nodeId = nodeId)
        }
    }
}

internal suspend fun RocheDao.copyItemTombstonesForFeedUrl(
    oldFeedUrl: String,
    newFeedUrl: String,
    markDirty: Boolean,
): List<TombstoneEntity> {
    val oldCanon = canonicalizeSyncUrl(oldFeedUrl)
    val newCanon = canonicalizeSyncUrl(newFeedUrl)
    if (oldCanon.isEmpty() || newCanon.isEmpty() || oldCanon == newCanon) return emptyList()
    val oldPrefix = "$oldCanon\u0000"
    val allTombstones = getAllTombstones()
    val existingItemKeys =
        allTombstones
            .filter { it.entityType == TOMBSTONE_ENTITY_ITEM }
            .associateBy { it.naturalKey }
    val migrated = ArrayList<TombstoneEntity>()
    for (tomb in existingItemKeys.values) {
        if (!tomb.naturalKey.startsWith(oldPrefix)) continue
        val itemPart = tomb.naturalKey.substring(oldPrefix.length)
        val migratedKey = "$newCanon\u0000$itemPart"
        val existingTarget = existingItemKeys[migratedKey]
        if (existingTarget == null || compareHlc(tomb.hlc, existingTarget.hlc) > 0) {
            val entity =
                TombstoneEntity(
                    entityType = TOMBSTONE_ENTITY_ITEM,
                    naturalKey = migratedKey,
                    deletedAt = tomb.deletedAt,
                    hlc = tomb.hlc,
                    isLocalDirty = markDirty || tomb.isLocalDirty,
                )
            upsertTombstone(entity)
            migrated.add(entity)
        }
    }
    return migrated
}

internal suspend fun RocheDao.updateFeedUrlGraph(
    feedId: String,
    newFeedUrl: String,
    markDirty: Boolean = true,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
    thumbnailUrl: String? = null,
    discoveredTitle: String? = null,
): Boolean = executeInTransaction {
    applyFeedUrlUpdateInTx(feedId, newFeedUrl, markDirty, nodeId, thumbnailUrl, discoveredTitle)
}

private suspend fun RocheDao.applyFeedUrlUpdateInTx(
    feedId: String,
    newFeedUrl: String,
    markDirty: Boolean,
    nodeId: String,
    discoveredThumbnailUrl: String?,
    discoveredTitle: String?,
): Boolean {
    val source = getFeedSourceById(feedId) ?: return false
    if (source.feedUrl == newFeedUrl) return false
    checkNoFeedUrlConflict(feedId, newFeedUrl)

    val nowIso = nowUtcIso()
    val hlc = PersistedHlcClock.tickInTx(this, nodeId)
    deleteTombstone(TOMBSTONE_ENTITY_FEED, feedNaturalKey(newFeedUrl))
    deleteTombstone(TOMBSTONE_ENTITY_FEED, feedId)

    val nextFeedTitle = resolveFeedTitleAfterUrlChange(source, newFeedUrl, discoveredTitle)
    val isYoutubeFeed = source.sourceType.equals(SOURCE_TYPE_YOUTUBE, ignoreCase = true)
    val oldYoutubeChannelId =
        if (isYoutubeFeed) extractYoutubeFeedChannelId(source.feedUrl) else null
    val youtubeChannelId = if (isYoutubeFeed) extractYoutubeFeedChannelId(newFeedUrl) else null
    val youtubePlaylistId = if (isYoutubeFeed) extractYoutubePlaylistId(newFeedUrl) else null
    val nextSiteUrl =
        youtubeChannelId?.let(::buildYoutubeChannelUrl)
            ?: youtubePlaylistId?.let(::buildYoutubePlaylistUrl)
    upsertFeedSource(
        source.copy(
            feedUrl = newFeedUrl,
            siteUrl = nextSiteUrl,
            feedTitle = nextFeedTitle,
            lastPolledAt = null,
            lastPolledBy = null,
            lastError = null,
            lastErrorBy = null,
            consecutiveFailures = 0,
            hlc = hlc,
            isLocalDirty = markDirty || source.isLocalDirty,
        )
    )
    updateFeedEntryAfterUrlChange(
        feedId = feedId,
        source = source,
        newFeedUrl = nextSiteUrl ?: newFeedUrl,
        nextFeedTitle = nextFeedTitle,
        nowIso = nowIso,
        hlc = hlc,
        markDirty = markDirty,
        replaceThumbnail = true,
        nextThumbnailUrl = discoveredThumbnailUrl?.trim()?.takeIf { it.isNotEmpty() },
    )
    replaceEntryIdentifier(feedId, "feed_url", feedNaturalKey(newFeedUrl))
    syncYoutubeFeedIdInTx(feedId, youtubeChannelId, oldYoutubeChannelId)
    copyItemTombstonesForFeedUrl(source.feedUrl, newFeedUrl, markDirty)
    return true
}

private suspend fun RocheDao.syncYoutubeFeedIdInTx(
    feedId: String,
    youtubeChannelId: String?,
    oldYoutubeChannelId: String?,
) {
    if (youtubeChannelId != null) {
        replaceEntryIdentifier(feedId, SOURCE_TYPE_YOUTUBE, youtubeChannelId)
    } else if (oldYoutubeChannelId != null) {
        deleteEntryIdentifiersByScheme(SOURCE_TYPE_YOUTUBE, feedId)
    }
}

private suspend fun RocheDao.checkNoFeedUrlConflict(feedId: String, newFeedUrl: String) {
    val newCanon = canonicalizeSyncUrl(newFeedUrl)
    val hasConflict =
        getAllFeedSources().any { other ->
            other.collectionId != feedId && canonicalizeSyncUrl(other.feedUrl) == newCanon
        }
    check(!hasConflict) { "Another feed already uses that URL" }
}

private suspend fun RocheDao.updateFeedEntryAfterUrlChange(
    feedId: String,
    source: FeedSourceEntity,
    newFeedUrl: String,
    nextFeedTitle: String?,
    nowIso: String,
    hlc: String,
    markDirty: Boolean,
    replaceThumbnail: Boolean,
    nextThumbnailUrl: String?,
) {
    val entry = getEntryById(feedId) ?: return
    val nextEntryTitle = resolveFeedEntryTitleAfterUrl(entry, source, newFeedUrl, nextFeedTitle)
    val replaceEntryUrl =
        entry.url == null || entry.url == source.feedUrl || entry.url == source.siteUrl
    val resolvedThumbnail =
        if (replaceThumbnail) nextThumbnailUrl else nextThumbnailUrl ?: entry.thumbnailUrl
    upsertEntry(
        entry.copy(
            title = nextEntryTitle,
            url = if (replaceEntryUrl) newFeedUrl else entry.url,
            thumbnailUrl = resolvedThumbnail,
            updatedAt = nowIso,
            hlc = hlc,
            isLocalDirty = markDirty || entry.isLocalDirty,
        )
    )
}

private fun resolveFeedTitleAfterUrlChange(
    source: FeedSourceEntity,
    newFeedUrl: String,
    discoveredTitle: String?,
): String? {
    if (!isPlaceholderFeedTitle(source.feedTitle, source.feedUrl)) return source.feedTitle
    val cleanDiscovered =
        discoveredTitle?.trim()?.takeIf {
            it.isNotEmpty() && !isPlaceholderFeedTitle(it, newFeedUrl)
        }
    return cleanDiscovered
        ?: extractHostTitle(newFeedUrl).takeUnless { isUrlPlaceholderFeedTitle(it, newFeedUrl) }
}

private fun resolveFeedEntryTitleAfterUrl(
    entry: EntryEntity,
    source: FeedSourceEntity,
    newFeedUrl: String,
    nextFeedTitle: String?,
): String {
    val shouldUseNextFeedTitle =
        !nextFeedTitle.isNullOrBlank() &&
            (nextFeedTitle != source.feedTitle ||
                isPlaceholderFeedTitle(entry.title, source.feedUrl))
    if (shouldUseNextFeedTitle) {
        return nextFeedTitle
    }
    val useFallbackTitle =
        isPlaceholderFeedTitle(source.feedTitle, source.feedUrl) &&
            isPlaceholderFeedTitle(entry.title, source.feedUrl)
    return if (useFallbackTitle) newFeedUrl else entry.title
}

private suspend fun RocheDao.applyFeedSourceUpdateInTx(
    source: FeedSourceEntity,
    updated: FeedSourceEntity,
    markDirty: Boolean,
    hlc: String,
) {
    upsertFeedSource(
        updated.copy(
            hlc = hlc,
            isLocalDirty = markDirty || source.isLocalDirty,
        )
    )
}

private suspend fun RocheDao.updateFeedSourceInTx(
    feedId: String,
    markDirty: Boolean = true,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
    skipIfUnchanged: Boolean = true,
    transform: (FeedSourceEntity) -> FeedSourceEntity,
): Boolean = executeInTransaction {
    val source = getFeedSourceById(feedId)
    if (source == null) {
        false
    } else {
        applyFeedSourceTransformInTx(source, markDirty, nodeId, skipIfUnchanged, transform)
    }
}

private suspend fun RocheDao.applyFeedSourceTransformInTx(
    source: FeedSourceEntity,
    markDirty: Boolean,
    nodeId: String,
    skipIfUnchanged: Boolean,
    transform: (FeedSourceEntity) -> FeedSourceEntity,
): Boolean {
    val transformed = transform(source)
    if (skipIfUnchanged && transformed == source) return false
    val hlc = PersistedHlcClock.tickInTx(this, nodeId)
    applyFeedSourceUpdateInTx(source, transformed, markDirty, hlc)
    return true
}

internal suspend fun RocheDao.updateFeedTitleGraph(
    feedId: String,
    cleanTitle: String,
    markDirty: Boolean = true,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
) {
    executeInTransaction {
        val nowIso = nowUtcIso()
        val hlc = PersistedHlcClock.tickInTx(this, nodeId)
        getEntryById(feedId)?.let { entry ->
            upsertEntry(
                entry.copy(
                    title = cleanTitle,
                    updatedAt = nowIso,
                    hlc = hlc,
                    isLocalDirty = markDirty || entry.isLocalDirty,
                )
            )
        }
        getFeedSourceById(feedId)?.let { source ->
            applyFeedSourceUpdateInTx(source, source.copy(feedTitle = cleanTitle), markDirty, hlc)
        }
        clearFallbackFeedTitleForFeed(feedId)
    }
}

internal suspend fun RocheDao.updateFeedThumbnailIfMissingInTx(
    feedId: String,
    thumbnailUrl: String,
    nowIso: String,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
    markDirty: Boolean = true,
): Boolean {
    val clean =
        resolveAndValidateFaviconUrl(thumbnailUrl)?.takeIf { isHttpsUrl(it) } ?: return false
    val isFeed = getFeedSourceById(feedId) != null
    val entry = if (isFeed) getEntryById(feedId) else null
    val canUpdate =
        entry != null &&
            entry.mergedIntoId == null &&
            entry.thumbnailUrl.isNullOrBlank() &&
            !isEntryUserEdited(entry.metadataJson)
    if (!canUpdate) {
        return false
    }
    val hlc = PersistedHlcClock.tickInTx(this, nodeId)
    upsertEntry(
        entry.copy(
            thumbnailUrl = clean,
            updatedAt = nowIso,
            hlc = hlc,
            isLocalDirty = markDirty || entry.isLocalDirty,
        )
    )
    return true
}

internal suspend fun RocheDao.updateFeedSiteUrlIfMissingInTx(
    feedId: String,
    siteUrl: String,
    markDirty: Boolean = true,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
): Boolean {
    val clean = siteUrl.trim().takeIf(::isSyncablePublicUrl) ?: return false
    val source = getFeedSourceById(feedId) ?: return false
    if (!source.siteUrl.isNullOrBlank()) return false
    val hlc = PersistedHlcClock.tickInTx(this, nodeId)
    applyFeedSourceUpdateInTx(source, source.copy(siteUrl = clean), markDirty, hlc)
    return true
}

internal suspend fun RocheDao.updateFeedTitleIfPlaceholderInTx(
    feedId: String,
    title: String,
    nowIso: String,
    markDirty: Boolean,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
): Boolean {
    val clean = title.trim().takeIf { it.isNotEmpty() } ?: return false
    val source = getFeedSourceById(feedId) ?: return false
    val entry = getEntryById(feedId)?.takeIf { it.mergedIntoId == null } ?: return false
    val resolvedTitle = resolveHealedFeedTitle(source, entry, clean) ?: return false
    val hlc = PersistedHlcClock.tickInTx(this, nodeId)
    if (source.feedTitle != resolvedTitle) {
        applyFeedSourceUpdateInTx(source, source.copy(feedTitle = resolvedTitle), markDirty, hlc)
    }
    if (entry.title != resolvedTitle) {
        upsertEntry(
            entry.copy(
                title = resolvedTitle,
                updatedAt = nowIso,
                hlc = hlc,
                isLocalDirty = markDirty || entry.isLocalDirty,
            )
        )
    }
    clearFallbackFeedTitleForFeed(feedId)
    return true
}

private fun resolveHealedFeedTitle(
    source: FeedSourceEntity,
    entry: EntryEntity,
    cleanCandidate: String,
): String? {
    if (isPlaceholderFeedTitle(cleanCandidate, source.feedUrl)) return null
    val feedTitlePlaceholder = isPlaceholderFeedTitle(source.feedTitle, source.feedUrl)
    val entryTitlePlaceholder = isPlaceholderFeedTitle(entry.title, source.feedUrl)
    val resolved =
        when {
            feedTitlePlaceholder && entryTitlePlaceholder -> cleanCandidate
            feedTitlePlaceholder -> entry.title.trim()
            entryTitlePlaceholder ->
                source.feedTitle?.trim()?.takeIf { it.isNotEmpty() } ?: cleanCandidate
            else -> return null
        }
    return resolved.takeIf { it.isNotEmpty() && (source.feedTitle != it || entry.title != it) }
}

internal suspend fun RocheDao.updateFeedIncludeShortsGraph(
    feedId: String,
    includeShorts: Boolean,
    markDirty: Boolean = true,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
): Boolean =
    updateFeedSourceInTx(feedId, markDirty, nodeId) { it.copy(includeShorts = includeShorts) }

internal suspend fun RocheDao.updateFeedFullContentGraph(
    feedId: String,
    fetchFullContent: Boolean,
    markDirty: Boolean = true,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
): Boolean =
    updateFeedSourceInTx(feedId, markDirty, nodeId) { it.copy(fetchFullContent = fetchFullContent) }

internal suspend fun RocheDao.updateFeedShowInInboxGraph(
    feedId: String,
    showInInbox: Boolean,
    markDirty: Boolean = true,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
): Boolean = updateFeedSourceInTx(feedId, markDirty, nodeId) { it.copy(showInInbox = showInInbox) }

internal suspend fun RocheDao.updateFeedPodcastSettingsGraph(
    feedId: String,
    settings: PodcastFeedSettings,
    markDirty: Boolean = true,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
): Boolean {
    val clean = settings.normalized()
    return updateFeedSourceInTx(feedId, markDirty, nodeId) { source ->
        source.copy(
            autoDownloadEpisodes = clean.autoDownloadEpisodes,
            customPlaybackSpeed = clean.customPlaybackSpeed,
            skipIntroSecs = clean.skipIntroSecs,
            skipEndingSecs = clean.skipEndingSecs,
            skipSilence = clean.skipSilence,
            volumeBoost = clean.volumeBoost?.wireValue,
            newEpisodesAction = clean.newEpisodesAction.wireValue,
            includeFilter = clean.includeFilter,
            excludeFilter = clean.excludeFilter,
            minDurationSecs = clean.minDurationSecs,
        )
    }
}

internal suspend fun RocheDao.updateFeedActiveGraph(
    feedId: String,
    isActive: Boolean,
    markDirty: Boolean = true,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
) {
    updateFeedSourceInTx(feedId, markDirty, nodeId, skipIfUnchanged = false) { source ->
        if (isActive) {
            source.copy(
                isActive = true,
                lastError = null,
                lastErrorBy = null,
                consecutiveFailures = 0,
            )
        } else {
            source.copy(isActive = false)
        }
    }
}

internal suspend fun RocheDao.updateFeedTypeGraph(
    feedId: String,
    targetFeedType: String,
    markDirty: Boolean = true,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
) {
    val normalizedTarget = targetFeedType.trim().lowercase()
    if (normalizedTarget != FEED_TYPE_RSS && normalizedTarget != FEED_TYPE_PODCAST) return
    executeInTransaction {
        val source = getFeedSourceById(feedId)
        val feedEntry = getEntryById(feedId)
        val currentType = source?.sourceType?.trim()?.lowercase()
        val canToggle =
            source != null &&
                feedEntry != null &&
                (currentType == FEED_TYPE_RSS || currentType == FEED_TYPE_PODCAST)
        if (canToggle) {
            val nowIso = nowUtcIso()
            val expectedFeedKind = entryKindForFeedTypeWire(normalizedTarget)
            if (currentType != normalizedTarget) {
                val fsHlc = PersistedHlcClock.tickInTx(this, nodeId)
                applyFeedSourceUpdateInTx(
                    source,
                    source.copy(sourceType = normalizedTarget),
                    markDirty,
                    fsHlc,
                )
            }
            if (feedEntry.kind != expectedFeedKind) {
                val entryHlc = PersistedHlcClock.tickInTx(this, nodeId)
                upsertEntry(
                    feedEntry.copy(
                        kind = expectedFeedKind,
                        updatedAt = nowIso,
                        hlc = entryHlc,
                        isLocalDirty = markDirty || feedEntry.isLocalDirty,
                    )
                )
            }
            reclassifyFeedItemsForType(
                feedId = feedId,
                targetFeedType = normalizedTarget,
                markDirty = markDirty,
                nowIso = nowIso,
                nodeId = nodeId,
            )
        }
    }
}

private suspend fun RocheDao.reclassifyFeedItemsForType(
    feedId: String,
    targetFeedType: String,
    markDirty: Boolean,
    nowIso: String,
    nodeId: String,
) {
    val memberIds = getCollectionMemberships(feedId).map { it.entryId }.distinct()
    if (memberIds.isEmpty()) return
    val entriesById =
        memberIds
            .chunked(SQLITE_DELETE_CHUNK_SIZE)
            .flatMap { getEntriesByIds(it) }
            .associateBy { it.id }
    val contents = memberIds.chunked(SQLITE_DELETE_CHUNK_SIZE).flatMap { getEntryContentsByIds(it) }
    val otherPodcastIds =
        if (targetFeedType == FEED_TYPE_RSS) {
            getAllFeedSources()
                .filter {
                    it.collectionId != feedId &&
                        it.sourceType.equals(FEED_TYPE_PODCAST, ignoreCase = true)
                }
                .mapTo(HashSet()) { it.collectionId }
        } else {
            emptySet()
        }
    for (content in contents) {
        val entry = entriesById[content.entryId]
        if (entry != null && entry.mergedIntoId.isNullOrEmpty()) {
            reclassifyItemForFeedType(
                entry = entry,
                content = content,
                targetFeedType = targetFeedType,
                otherPodcastIds = otherPodcastIds,
                markDirty = markDirty,
                nowIso = nowIso,
                nodeId = nodeId,
            )
        }
    }
}

private suspend fun RocheDao.reclassifyItemForFeedType(
    entry: EntryEntity,
    content: EntryContentEntity,
    targetFeedType: String,
    otherPodcastIds: Set<String>,
    markDirty: Boolean,
    nowIso: String,
    nodeId: String,
) {
    val hasAudio =
        !content.audioUrl.isNullOrBlank() ||
            content.contentType.equals(CONTENT_TYPE_AUDIO, ignoreCase = true) ||
            content.contentType.equals(FEED_TYPE_PODCAST, ignoreCase = true)
    val targetPair =
        resolveFeedItemTypeTarget(
            entry = entry,
            content = content,
            hasAudio = hasAudio,
            targetFeedType = targetFeedType,
            otherPodcastIds = otherPodcastIds,
        ) ?: return
    val (targetCt, targetKind) = targetPair
    if (content.contentType != targetCt) {
        upsertEntryContent(content.copy(contentType = targetCt))
    }
    if (entry.kind != targetKind || content.contentType != targetCt) {
        val itemHlc = PersistedHlcClock.tickInTx(this, nodeId)
        upsertEntry(
            entry.copy(
                kind = targetKind,
                updatedAt = nowIso,
                hlc = itemHlc,
                isLocalDirty = markDirty || entry.isLocalDirty,
            )
        )
    }
}

private suspend fun RocheDao.resolveFeedItemTypeTarget(
    entry: EntryEntity,
    content: EntryContentEntity,
    hasAudio: Boolean,
    targetFeedType: String,
    otherPodcastIds: Set<String>,
): Pair<String, String>? =
    if (targetFeedType == FEED_TYPE_PODCAST) {
        val hasVideo = !content.videoUrl.isNullOrBlank()
        val audioPromotable =
            entry.kind == DEFAULT_ENTRY_KIND || entry.kind == ENTRY_KIND_PODCAST_EPISODE
        val videoPromotable = audioPromotable || entry.kind == ENTRY_KIND_VIDEO
        when {
            hasAudio && audioPromotable -> CONTENT_TYPE_AUDIO to ENTRY_KIND_PODCAST_EPISODE
            hasVideo && videoPromotable -> CONTENT_TYPE_VIDEO to ENTRY_KIND_PODCAST_EPISODE
            else -> null
        }
    } else {
        resolveDemotedFeedItemTarget(entry, content, hasAudio, otherPodcastIds)
    }

private suspend fun RocheDao.resolveDemotedFeedItemTarget(
    entry: EntryEntity,
    content: EntryContentEntity,
    hasAudio: Boolean,
    otherPodcastIds: Set<String>,
): Pair<String, String>? {
    val needsCheck = hasAudio || entry.kind == ENTRY_KIND_PODCAST_EPISODE
    val sharedWithOtherPodcast =
        needsCheck &&
            otherPodcastIds.isNotEmpty() &&
            getCollectionEntriesForEntry(entry.id).any { it.collectionId in otherPodcastIds }
    if (!needsCheck || sharedWithOtherPodcast) return null
    val inferred =
        entry.url?.trim()?.takeIf { it.isNotEmpty() }?.let(::inferContentTypeWireValue)
            ?: DEFAULT_ENTRY_KIND
    val nextKind =
        if (entry.kind == ENTRY_KIND_PODCAST_EPISODE) {
            entryKindForItemWire(inferred, content.audioUrl, isPodcastFeed = false)
        } else {
            entry.kind
        }
    return inferred to nextKind
}

internal suspend fun RocheDao.deleteFeedPreservingHistory(
    feedId: String,
    recordTombstones: Boolean = true,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
    hlcOverride: String? = null,
    deletedAtIso: String? = null,
    isSyncReplay: Boolean = false,
): List<String> {
    val cleanHlcOverride = hlcOverride?.trim()?.takeIf { it.isNotEmpty() }
    val evictedItemIds = ArrayList<String>()
    val allSources = getAllFeedSources().map { it.collectionId }.toHashSet()
    val specsById = getAllCollectionSpecs().associateBy { it.collectionId }
    val feedMembers = getCollectionMemberships(feedId).map { it.entryId }
    for (entryId in feedMembers) {
        val otherMemberships = getCollectionEntriesForEntry(entryId)
        val keepInAnotherFeed = otherMemberships.any { other ->
            other.collectionId != feedId && other.collectionId in allSources
        }
        if (keepInAnotherFeed) {
            deleteCollectionEntry(feedId, entryId)
        } else {
            val evicted =
                deleteItemPreservingHistory(
                    itemId = entryId,
                    recordTombstones = recordTombstones,
                    detachWantQueues = false,
                    nodeId = nodeId,
                    hlcOverride = cleanHlcOverride,
                    preloadedSpecsById = specsById,
                    deletedAtIso = deletedAtIso,
                    isSyncReplay = isSyncReplay,
                )
            if (evicted) {
                evictedItemIds.add(entryId)
            }
        }
    }
    deleteFeedLinksInvolvingFeed(feedId)
    deleteFeedSourceById(feedId)
    val hasRemainingChildren = countCollectionEntries(feedId) > 0
    if (hasRemainingChildren || entryHasCatalogHistory(feedId)) {
        deleteCollectionSpec(feedId)
        getEntryById(feedId)?.let { entry -> upsertEntry(entry.copy(updatedAt = nowUtcIso())) }
    } else {
        deleteEntryCascade(feedId)
    }
    return evictedItemIds
}
