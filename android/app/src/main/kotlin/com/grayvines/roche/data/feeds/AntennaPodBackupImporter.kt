@file:Suppress("MagicNumber")

package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_FEED
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.feedNaturalKey
import com.grayvines.roche.core.isPlaceholderFeedTitle
import com.grayvines.roche.core.isSyncableItemUrl
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.applyAudioQueueOrderInTx
import com.grayvines.roche.data.local.ensureStarredSpecExists
import com.grayvines.roche.data.local.ensureUpNextSpecExists
import com.grayvines.roche.data.local.followMergedIdInDao
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.NewEpisodesAction
import com.grayvines.roche.model.toCore
import com.grayvines.roche.model.toDomain
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.roche_core.MappedAntennaPodFeed
import uniffi.roche_core.PodcastFeedSettings as CorePodcastFeedSettings
import uniffi.roche_core_ffi.antennapodCountQueueChanges
import uniffi.roche_core_ffi.antennapodMergeFeedSettings
import uniffi.roche_core_ffi.antennapodMergeQueueOrder

data class AntennaPodImportReport(
    val dryRun: Boolean,
    val feedsCreated: Int = 0,
    val feedsMatched: Int = 0,
    val feedsUpdated: Int = 0,
    val feedsSkipped: Int = 0,
    val episodesCreated: Int = 0,
    val episodesUpdated: Int = 0,
    val episodesSkipped: Int = 0,
    val finishedLogged: Int = 0,
    val favoritesAdded: Int = 0,
    val chaptersImported: Int = 0,
    val queueItemsRestored: Int = 0,
    val warningCount: Int = 0,
    val warnings: List<String> = emptyList(),
)

internal class AntennaPodReportAccumulator(
    private val dryRun: Boolean,
    val feedsSkipped: Int,
    val episodesSkipped: Int,
    initialWarnings: List<String>,
) {
    var feedsCreated: Int = 0
    var feedsMatched: Int = 0
    var feedsUpdated: Int = 0
    var episodesCreated: Int = 0
    var episodesUpdated: Int = 0
    var finishedLogged: Int = 0
    var favoritesAdded: Int = 0
    var chaptersImported: Int = 0
    var queueItemsRestored: Int = 0
    private var totalWarnings: Int = 0
    private val keptWarnings = ArrayList<String>()

    init {
        initialWarnings.forEach(::pushWarning)
    }

    fun pushWarning(warning: String) {
        totalWarnings++
        if (keptWarnings.size < MAX_ANTENNAPOD_WARNINGS) {
            keptWarnings.add(warning)
        }
    }

    fun build(): AntennaPodImportReport =
        AntennaPodImportReport(
            dryRun = dryRun,
            feedsCreated = feedsCreated,
            feedsMatched = feedsMatched,
            feedsUpdated = feedsUpdated,
            feedsSkipped = feedsSkipped,
            episodesCreated = episodesCreated,
            episodesUpdated = episodesUpdated,
            episodesSkipped = episodesSkipped,
            finishedLogged = finishedLogged,
            favoritesAdded = favoritesAdded,
            chaptersImported = chaptersImported,
            queueItemsRestored = queueItemsRestored,
            warningCount = totalWarnings,
            warnings = keptWarnings.toList(),
        )
}

private data class ExistingFeedPair(
    val source: FeedSourceEntity,
    val entry: EntryEntity,
)

internal suspend fun previewAntennaPodBackup(
    database: RocheDatabase,
    backupFile: File,
    nowMs: Long = System.currentTimeMillis(),
): AntennaPodImportReport {
    val prepared =
        withContext(Dispatchers.IO) {
            readAndPrepareAntennaPodBackup(backupFile, importNowMs = nowMs)
        }
    val dao = database.dao()
    val nowIso = epochMsToUtcIso(nowMs)
    val acc =
        AntennaPodReportAccumulator(
            dryRun = true,
            feedsSkipped = prepared.feedsSkipped,
            episodesSkipped = prepared.episodesSkipped,
            initialWarnings = prepared.warnings,
        )
    val overlay = PreviewBatchOverlay()
    val feedMap = previewFeeds(dao, prepared.feeds, acc)
    val epMap = previewEpisodes(dao, prepared.episodes, feedMap, nowIso, overlay, acc)
    previewFavorites(dao, prepared.favoriteItemIds, epMap, acc)
    val existingQueueIds =
        dao.getCollectionMemberships(UP_NEXT_COLLECTION_ID)
            .map { it.entryId }
            .filterNot { it in overlay.newlyFinishedIds }
    val importedQueueIds = collectRestorableQueueIds(prepared.queueItemIds, epMap)
    acc.queueItemsRestored = antennapodCountQueueChanges(importedQueueIds, existingQueueIds).toInt()
    return acc.build()
}

internal data class AntennaPodCommitOutcome(
    val report: AntennaPodImportReport,
    val mutated: Boolean,
)

internal suspend fun commitAntennaPodBackup(
    database: RocheDatabase,
    backupFile: File,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
    nowMs: Long = System.currentTimeMillis(),
): AntennaPodImportReport =
    commitAntennaPodBackupWithOutcome(database, backupFile, nodeId, nowMs).report

internal suspend fun commitAntennaPodBackupWithOutcome(
    database: RocheDatabase,
    backupFile: File,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
    nowMs: Long = System.currentTimeMillis(),
): AntennaPodCommitOutcome {
    val prepared =
        withContext(Dispatchers.IO) {
            readAndPrepareAntennaPodBackup(backupFile, importNowMs = nowMs)
        }
    val dao = database.dao()
    val nowIso = epochMsToUtcIso(nowMs)
    return database.inWriteTx {
        val acc =
            AntennaPodReportAccumulator(
                dryRun = false,
                feedsSkipped = prepared.feedsSkipped,
                episodesSkipped = prepared.episodesSkipped,
                initialWarnings = prepared.warnings,
            )
        val feedMap = commitFeedsInTx(dao, prepared.feeds, nowIso, nodeId, acc)
        val epMap = commitEpisodesInTx(dao, prepared.episodes, feedMap, nowIso, nodeId, acc)
        commitFavoritesInTx(dao, prepared.favoriteItemIds, epMap, nowIso, nodeId, acc)
        val queueChanged = commitQueueInTx(dao, prepared.queueItemIds, epMap, nodeId, acc)
        val report = acc.build()
        val mutated =
            queueChanged ||
                report.feedsCreated > 0 ||
                report.feedsUpdated > 0 ||
                report.episodesCreated > 0 ||
                report.episodesUpdated > 0 ||
                report.finishedLogged > 0 ||
                report.favoritesAdded > 0
        AntennaPodCommitOutcome(report = report, mutated = mutated)
    }
}

private suspend fun previewFeeds(
    dao: RocheDao,
    feeds: List<Pair<Long, MappedAntennaPodFeed>>,
    acc: AntennaPodReportAccumulator,
): Map<Long, Pair<String, String>> {
    val feedSourcesByUrl = dao.getAllFeedSources().associateBy { it.feedUrl }
    val feedMap = HashMap<Long, Pair<String, String>>(feeds.size)
    val seenNewFeedUrls = HashMap<String, String>()
    for ((apFeedId, mapped) in feeds) {
        val existing = findExistingFeedPair(dao, mapped.feedUrl, feedSourcesByUrl)
        if (existing != null) {
            acc.feedsMatched++
            val merged =
                antennapodMergeFeedSettings(
                    existing.source.toFfiPodcastSettings(),
                    mapped.podcastSettings,
                )
            if (feedBackfillWouldChange(existing, mapped, merged.changed)) {
                acc.feedsUpdated++
            }
            feedMap[apFeedId] = existing.source.collectionId to mapped.feedUrl
        } else {
            val natKey = feedNaturalKey(mapped.feedUrl)
            val existingDetId = seenNewFeedUrls[natKey]
            val detId =
                if (existingDetId != null) {
                    acc.feedsMatched++
                    existingDetId
                } else {
                    deterministicFeedId(mapped.feedUrl).also {
                        seenNewFeedUrls[natKey] = it
                        acc.feedsCreated++
                    }
                }
            feedMap[apFeedId] = detId to mapped.feedUrl
        }
    }
    return feedMap
}

private suspend fun commitFeedsInTx(
    dao: RocheDao,
    feeds: List<Pair<Long, MappedAntennaPodFeed>>,
    nowIso: String,
    nodeId: String,
    acc: AntennaPodReportAccumulator,
): Map<Long, Pair<String, String>> {
    val feedSourcesByUrl = dao.getAllFeedSources().associateByTo(HashMap()) { it.feedUrl }
    val feedMap = HashMap<Long, Pair<String, String>>(feeds.size)
    for ((apFeedId, mapped) in feeds) {
        val existing = findExistingFeedPair(dao, mapped.feedUrl, feedSourcesByUrl)
        if (existing != null) {
            acc.feedsMatched++
            val merged =
                antennapodMergeFeedSettings(
                    existing.source.toFfiPodcastSettings(),
                    mapped.podcastSettings,
                )
            if (feedBackfillWouldChange(existing, mapped, merged.changed)) {
                updateExistingFeedInTx(dao, existing, mapped, merged.settings, nowIso, nodeId)
                acc.feedsUpdated++
            }
            feedMap[apFeedId] = existing.source.collectionId to mapped.feedUrl
        } else {
            val detId = insertNewFeedInTx(dao, mapped, nodeId)
            dao.getFeedSourceById(detId)?.let { feedSourcesByUrl[it.feedUrl] = it }
            acc.feedsCreated++
            feedMap[apFeedId] = detId to mapped.feedUrl
        }
    }
    return feedMap
}

private suspend fun previewEpisodes(
    dao: RocheDao,
    episodes: List<PreparedAntennaPodEpisode>,
    feedMap: Map<Long, Pair<String, String>>,
    nowIso: String,
    overlay: PreviewBatchOverlay,
    acc: AntennaPodReportAccumulator,
): Map<Long, MappedEpisodeLink> {
    val epMap = HashMap<Long, MappedEpisodeLink>(episodes.size)
    val mediaIndex = FeedMediaUrlIndex(dao)
    for (ep in episodes) {
        val (rocheFeedId, feedUrl) = feedMap[ep.apFeedId] ?: continue
        epMap[ep.apItemId] =
            previewSingleEpisodeWithOverlay(
                dao = dao,
                rocheFeedId = rocheFeedId,
                feedUrl = feedUrl,
                mapped = ep.mapped,
                nowIso = nowIso,
                mediaIndex = mediaIndex,
                overlay = overlay,
                acc = acc,
            )
    }
    return epMap
}

private suspend fun commitEpisodesInTx(
    dao: RocheDao,
    episodes: List<PreparedAntennaPodEpisode>,
    feedMap: Map<Long, Pair<String, String>>,
    nowIso: String,
    nodeId: String,
    acc: AntennaPodReportAccumulator,
): Map<Long, MappedEpisodeLink> {
    val epMap = HashMap<Long, MappedEpisodeLink>(episodes.size)
    val mediaIndex = FeedMediaUrlIndex(dao)
    for (ep in episodes) {
        val (rocheFeedId, feedUrl) = feedMap[ep.apFeedId] ?: continue
        epMap[ep.apItemId] =
            upsertEpisodeInTx(
                dao = dao,
                rocheFeedId = rocheFeedId,
                feedUrl = feedUrl,
                mapped = ep.mapped,
                nowIso = nowIso,
                nodeId = nodeId,
                mediaIndex = mediaIndex,
                acc = acc,
            )
    }
    return epMap
}

private suspend fun previewFavorites(
    dao: RocheDao,
    favoriteItemIds: List<Long>,
    epMap: Map<Long, MappedEpisodeLink>,
    acc: AntennaPodReportAccumulator,
) {
    val seen = HashSet<String>()
    for (apItemId in favoriteItemIds) {
        val rocheId = epMap[apItemId]?.rocheEntryId
        if (
            rocheId != null &&
                seen.add(rocheId) &&
                dao.hasCollectionMembership(STARRED_COLLECTION_ID, rocheId) == 0
        ) {
            acc.favoritesAdded++
        }
    }
}

private suspend fun commitFavoritesInTx(
    dao: RocheDao,
    favoriteItemIds: List<Long>,
    epMap: Map<Long, MappedEpisodeLink>,
    nowIso: String,
    nodeId: String,
    acc: AntennaPodReportAccumulator,
) {
    if (favoriteItemIds.isEmpty()) return
    dao.ensureStarredSpecExists()
    val seen = HashSet<String>()
    for (apItemId in favoriteItemIds) {
        val rocheId = epMap[apItemId]?.rocheEntryId
        if (
            rocheId != null &&
                seen.add(rocheId) &&
                dao.hasCollectionMembership(STARRED_COLLECTION_ID, rocheId) == 0
        ) {
            val entry = dao.getEntryById(rocheId)
            val markDirty = entry?.url?.let(::isSyncableItemUrl) != false
            if (markDirty) {
                dao.deleteTombstone(
                    TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                    collectionEntryNaturalKey(STARRED_COLLECTION_ID, rocheId),
                )
            }
            val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
            dao.upsertCollectionEntry(
                CollectionEntryEntity(
                    collectionId = STARRED_COLLECTION_ID,
                    entryId = rocheId,
                    position = null,
                    addedAt = nowIso,
                    hlc = hlc,
                    isLocalDirty = markDirty,
                )
            )
            acc.favoritesAdded++
        }
    }
}

private fun collectRestorableQueueIds(
    queueItemIds: List<Long>,
    epMap: Map<Long, MappedEpisodeLink>,
): List<String> {
    val result = ArrayList<String>()
    val seen = HashSet<String>()
    for (apItemId in queueItemIds) {
        if (result.size >= MAX_ANTENNAPOD_QUEUE_ITEMS) break
        val link = epMap[apItemId]
        val notDismissed =
            link != null && !link.inboxAfter.equals(ANTENNAPOD_INBOX_STATE_DISMISSED, true)
        val eligible = notDismissed && !link.finishedAfter && link.playable
        if (eligible && seen.add(link.rocheEntryId)) {
            result.add(link.rocheEntryId)
        }
    }
    return result
}

private suspend fun commitQueueInTx(
    dao: RocheDao,
    queueItemIds: List<Long>,
    epMap: Map<Long, MappedEpisodeLink>,
    nodeId: String,
    acc: AntennaPodReportAccumulator,
): Boolean {
    val importedQueueIds = collectRestorableQueueIds(queueItemIds, epMap)
    if (importedQueueIds.isEmpty()) {
        acc.queueItemsRestored = 0
        return false
    }
    val existingRows = dao.getCollectionMemberships(UP_NEXT_COLLECTION_ID)
    val existingIds = existingRows.map { it.entryId }
    val queueChanges = antennapodCountQueueChanges(importedQueueIds, existingIds).toInt()
    acc.queueItemsRestored = queueChanges
    if (queueChanges == 0) return false
    val mergedOrder = antennapodMergeQueueOrder(importedQueueIds, existingIds)
    dao.ensureUpNextSpecExists()
    return dao.applyAudioQueueOrderInTx(
        existingRows = existingRows,
        targetIds = mergedOrder,
        clearTombstoneIds = importedQueueIds.toSet(),
        nodeId = nodeId,
    )
}

private suspend fun findExistingFeedPair(
    dao: RocheDao,
    feedUrl: String,
    feedSourcesByUrl: Map<String, FeedSourceEntity>,
): ExistingFeedPair? {
    val natKey = feedNaturalKey(feedUrl)
    val candidateId =
        dao.getEntryIdByIdentifier("feed_url", natKey)
            ?: feedSourcesByUrl[feedUrl]?.collectionId
            ?: return null
    val canonId = followMergedIdInDao(dao, candidateId) ?: candidateId
    val source = dao.getFeedSourceById(canonId) ?: return null
    val entry = dao.getEntryById(canonId) ?: return null
    return ExistingFeedPair(source = source, entry = entry)
}

private fun feedBackfillWouldChange(
    existing: ExistingFeedPair,
    mapped: MappedAntennaPodFeed,
    settingsChanged: Boolean,
): Boolean {
    val healTitle = shouldHealFeedTitle(existing.source.feedTitle, mapped)
    return settingsChanged ||
        healTitle ||
        needsTextBackfill(existing.source.siteUrl, mapped.siteUrl) ||
        needsTextBackfill(existing.source.language, mapped.language) ||
        needsTextBackfill(existing.entry.summary, mapped.description) ||
        needsTextBackfill(existing.entry.thumbnailUrl, mapped.thumbnailUrl)
}

private fun shouldHealFeedTitle(existingTitle: String?, mapped: MappedAntennaPodFeed): Boolean =
    isPlaceholderFeedTitle(existingTitle, mapped.feedUrl) &&
        !isPlaceholderFeedTitle(mapped.title, mapped.feedUrl)

private suspend fun insertNewFeedInTx(
    dao: RocheDao,
    mapped: MappedAntennaPodFeed,
    nodeId: String,
): String {
    val rawDetId = deterministicFeedId(mapped.feedUrl)
    val hasCollision = dao.getFeedSourceById(rawDetId) != null || dao.getEntryById(rawDetId) != null
    val feedId = if (hasCollision) UUID.randomUUID().toString() else rawDetId
    val markDirty = isSyncablePublicUrl(mapped.feedUrl)
    if (markDirty) {
        dao.deleteTombstone(TOMBSTONE_ENTITY_FEED, feedNaturalKey(mapped.feedUrl))
        dao.deleteTombstone(TOMBSTONE_ENTITY_FEED, rawDetId)
        if (feedId != rawDetId) {
            dao.deleteTombstone(TOMBSTONE_ENTITY_FEED, feedId)
        }
    }
    val s = mapped.podcastSettings
    dao.upsertFeed(
        feed =
            FeedRow(
                id = feedId,
                title = mapped.title,
                url = mapped.feedUrl,
                feedType = FeedType.PODCAST.wireValue,
                siteUrl = mapped.siteUrl,
                description = mapped.description,
                thumbnailUrl = mapped.thumbnailUrl,
                language = mapped.language,
                pollInterval = 30,
                isActive = mapped.isActive,
                showInInbox = mapped.showInInbox,
                autoDownloadEpisodes = s.autoDownloadEpisodes,
                customPlaybackSpeed = s.customPlaybackSpeed?.toFloat(),
                skipIntroSecs = s.skipIntroSecs.toInt(),
                skipEndingSecs = s.skipEndingSecs.toInt(),
                skipSilence = s.skipSilence,
                newEpisodesAction = s.newEpisodesAction.toDomain().wireValue,
                includeFilter = s.includeFilter,
                excludeFilter = s.excludeFilter,
                minDurationSecs = s.minDurationSecs?.toInt(),
            ),
        markDirty = markDirty,
        nodeId = nodeId,
    )
    return feedId
}

private suspend fun updateExistingFeedInTx(
    dao: RocheDao,
    existing: ExistingFeedPair,
    mapped: MappedAntennaPodFeed,
    mergedSettings: CorePodcastFeedSettings,
    nowIso: String,
    nodeId: String,
) {
    val healTitle = shouldHealFeedTitle(existing.source.feedTitle, mapped)
    val markDirty = isSyncablePublicUrl(existing.source.feedUrl)
    val feedHlc = PersistedHlcClock.tickInTx(dao, nodeId)
    dao.upsertFeedSource(
        existing.source.copy(
            feedTitle = if (healTitle) mapped.title else existing.source.feedTitle,
            siteUrl = existing.source.siteUrl?.takeIf { it.isNotBlank() } ?: mapped.siteUrl,
            language = existing.source.language?.takeIf { it.isNotBlank() } ?: mapped.language,
            autoDownloadEpisodes = mergedSettings.autoDownloadEpisodes,
            customPlaybackSpeed = mergedSettings.customPlaybackSpeed?.toFloat(),
            skipIntroSecs = mergedSettings.skipIntroSecs.toInt(),
            skipEndingSecs = mergedSettings.skipEndingSecs.toInt(),
            skipSilence = mergedSettings.skipSilence,
            newEpisodesAction = mergedSettings.newEpisodesAction.toDomain().wireValue,
            includeFilter = mergedSettings.includeFilter,
            excludeFilter = mergedSettings.excludeFilter,
            minDurationSecs = mergedSettings.minDurationSecs?.toInt(),
            hlc = feedHlc,
            isLocalDirty = markDirty || existing.source.isLocalDirty,
        )
    )
    updateExistingFeedEntryInTx(dao, existing.entry, mapped, healTitle, nowIso, nodeId, markDirty)
}

private suspend fun updateExistingFeedEntryInTx(
    dao: RocheDao,
    entry: EntryEntity,
    mapped: MappedAntennaPodFeed,
    healTitle: Boolean,
    nowIso: String,
    nodeId: String,
    markDirty: Boolean,
) {
    val needSummary = needsTextBackfill(entry.summary, mapped.description)
    val needThumb = needsTextBackfill(entry.thumbnailUrl, mapped.thumbnailUrl)
    if (!healTitle && !needSummary && !needThumb) return
    val entryHlc = PersistedHlcClock.tickInTx(dao, nodeId)
    dao.upsertEntry(
        entry.copy(
            title = if (healTitle) mapped.title else entry.title,
            summary = entry.summary?.takeIf { it.isNotBlank() } ?: mapped.description,
            thumbnailUrl = entry.thumbnailUrl?.takeIf { it.isNotBlank() } ?: mapped.thumbnailUrl,
            updatedAt = nowIso,
            hlc = entryHlc,
            isLocalDirty = markDirty || entry.isLocalDirty,
        )
    )
}

private fun FeedSourceEntity.toFfiPodcastSettings(): CorePodcastFeedSettings =
    CorePodcastFeedSettings(
        autoDownloadEpisodes = autoDownloadEpisodes,
        customPlaybackSpeed = customPlaybackSpeed?.toDouble(),
        skipIntroSecs = skipIntroSecs.toLong(),
        skipEndingSecs = skipEndingSecs.toLong(),
        skipSilence = skipSilence,
        newEpisodesAction = NewEpisodesAction.fromWireValue(newEpisodesAction).toCore(),
        includeFilter = includeFilter,
        excludeFilter = excludeFilter,
        minDurationSecs = minDurationSecs?.toLong(),
    )
