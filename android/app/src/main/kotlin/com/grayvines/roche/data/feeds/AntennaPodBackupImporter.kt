@file:Suppress("MagicNumber")

package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.ENTRY_KIND_CHANNEL
import com.grayvines.roche.core.ENTRY_KIND_COLLECTION
import com.grayvines.roche.core.ENTRY_KIND_PODCAST
import com.grayvines.roche.core.ENTRY_KIND_PUBLICATION
import com.grayvines.roche.core.FeedSettingKeys
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_FEED
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.extractUserEditedFeedSettings
import com.grayvines.roche.core.feedNaturalKey
import com.grayvines.roche.core.isEntryUserEdited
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
import com.grayvines.roche.data.local.isEligibleForAudioQueueInTx
import com.grayvines.roche.data.local.reclassifyFeedItemsForType
import com.grayvines.roche.data.local.replaceEntryIdentifier
import com.grayvines.roche.data.local.toPodcastFeedSettings
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.toCore
import com.grayvines.roche.model.toDomain
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.roche_core.MappedAntennaPodFeed
import uniffi.roche_core.PodcastFeedSettings as CorePodcastFeedSettings
import uniffi.roche_core_ffi.antennapodCountQueueChanges
import uniffi.roche_core_ffi.antennapodMergeFeedSettingsWithProtected
import uniffi.roche_core_ffi.antennapodMergeQueueOrder

data class AntennaPodImportReport(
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

private data class FeedImportTarget(
    val collectionId: String,
    val feedUrl: String,
    val effectiveFeedType: FeedType,
)

private data class FeedUpdatePlan(
    val promoteRss: Boolean,
    val alignPodcastKind: Boolean,
    val effectiveFeedType: FeedType,
    val healTitle: Boolean,
    val backfillSummary: Boolean,
    val backfillThumb: Boolean,
    val settingsChanged: Boolean,
    val mergedSettings: CorePodcastFeedSettings,
) {
    fun feedSourceChanged(existing: ExistingFeedPair, mapped: MappedAntennaPodFeed): Boolean =
        promoteRss ||
            settingsChanged ||
            healTitle ||
            needsTextBackfill(existing.source.siteUrl, mapped.siteUrl) ||
            needsTextBackfill(existing.source.language, mapped.language)

    fun wouldChange(existing: ExistingFeedPair, mapped: MappedAntennaPodFeed): Boolean =
        feedSourceChanged(existing, mapped) || alignPodcastKind || backfillSummary || backfillThumb
}

private data class CommittedEpisodesResult(
    val apItemToEntryId: Map<Long, String>,
    val wasCreatedNew: Set<String>,
)

private class DryRunRollbackException(val report: AntennaPodImportReport) :
    RuntimeException("Dry-run rollback") {
    override fun fillInStackTrace(): Throwable = this
}

internal suspend fun previewAntennaPodBackup(
    database: RocheDatabase,
    backupFile: File,
    nowMs: Long = System.currentTimeMillis(),
): AntennaPodImportReport =
    executeAntennaPodImport(
            database = database,
            backupFile = backupFile,
            nodeId = DEFAULT_LOCAL_HLC_NODE,
            nowMs = nowMs,
            dryRun = true,
        )
        .report

internal data class AntennaPodCommitOutcome(
    val report: AntennaPodImportReport,
    val mutated: Boolean,
)

internal suspend fun commitAntennaPodBackupWithOutcome(
    database: RocheDatabase,
    backupFile: File,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
    nowMs: Long = System.currentTimeMillis(),
): AntennaPodCommitOutcome =
    executeAntennaPodImport(
        database = database,
        backupFile = backupFile,
        nodeId = nodeId,
        nowMs = nowMs,
        dryRun = false,
    )

private suspend fun executeAntennaPodImport(
    database: RocheDatabase,
    backupFile: File,
    nodeId: String,
    nowMs: Long,
    dryRun: Boolean,
): AntennaPodCommitOutcome {
    val prepared =
        withContext(Dispatchers.IO) {
            readAndPrepareAntennaPodBackup(backupFile, importNowMs = nowMs)
        }
    val dao = database.dao()
    val nowIso = epochMsToUtcIso(nowMs)
    return try {
        database.inWriteTx {
            val outcome = runImportInTx(dao, prepared, nowIso, nodeId)
            if (dryRun) {
                throw DryRunRollbackException(outcome.report)
            }
            outcome
        }
    } catch (rollback: DryRunRollbackException) {
        AntennaPodCommitOutcome(report = rollback.report, mutated = false)
    }
}

private suspend fun runImportInTx(
    dao: RocheDao,
    prepared: PreparedAntennaPodImport,
    nowIso: String,
    nodeId: String,
): AntennaPodCommitOutcome {
    val acc =
        AntennaPodReportAccumulator(
            feedsSkipped = prepared.feedsSkipped,
            episodesSkipped = prepared.episodesSkipped,
            initialWarnings = prepared.warnings,
        )
    val feedMap = commitFeedsInTx(dao, prepared.feeds, nowIso, nodeId, acc)
    val committedEps = commitEpisodesInTx(dao, prepared.episodes, feedMap, nowIso, nodeId, acc)
    commitFavoritesInTx(dao, prepared.favoriteItemIds, committedEps, nowIso, nodeId, acc)
    val queueChanged = commitQueueInTx(dao, prepared.queueItemIds, committedEps, nodeId, acc)
    val report = acc.build()
    val mutated =
        queueChanged ||
            report.feedsCreated > 0 ||
            report.feedsUpdated > 0 ||
            report.episodesCreated > 0 ||
            report.episodesUpdated > 0 ||
            report.finishedLogged > 0 ||
            report.favoritesAdded > 0
    return AntennaPodCommitOutcome(report = report, mutated = mutated)
}

private suspend fun commitFeedsInTx(
    dao: RocheDao,
    feeds: List<Pair<Long, MappedAntennaPodFeed>>,
    nowIso: String,
    nodeId: String,
    acc: AntennaPodReportAccumulator,
): Map<Long, FeedImportTarget> {
    val feedSourcesByUrl = dao.getAllFeedSources().associateByTo(HashMap()) { it.feedUrl }
    val feedMap = HashMap<Long, FeedImportTarget>(feeds.size)
    for ((apFeedId, mapped) in feeds) {
        val existing = findExistingFeedPair(dao, mapped.feedUrl, feedSourcesByUrl)
        if (existing != null) {
            acc.feedsMatched++
            val plan = computeFeedUpdatePlan(existing, mapped)
            if (plan.wouldChange(existing, mapped)) {
                updateExistingFeedInTx(dao, existing, mapped, plan, nowIso, nodeId)
                acc.feedsUpdated++
            }
            feedMap[apFeedId] =
                FeedImportTarget(
                    collectionId = existing.source.collectionId,
                    feedUrl = existing.source.feedUrl,
                    effectiveFeedType = plan.effectiveFeedType,
                )
        } else {
            val detId = insertNewFeedInTx(dao, mapped, nodeId)
            dao.getFeedSourceById(detId)?.let { feedSourcesByUrl[it.feedUrl] = it }
            acc.feedsCreated++
            feedMap[apFeedId] =
                FeedImportTarget(
                    collectionId = detId,
                    feedUrl = mapped.feedUrl,
                    effectiveFeedType = FeedType.PODCAST,
                )
        }
    }
    return feedMap
}

private suspend fun commitEpisodesInTx(
    dao: RocheDao,
    episodes: List<PreparedAntennaPodEpisode>,
    feedMap: Map<Long, FeedImportTarget>,
    nowIso: String,
    nodeId: String,
    acc: AntennaPodReportAccumulator,
): CommittedEpisodesResult {
    val apItemToEntryId = HashMap<Long, String>(episodes.size)
    val wasCreatedNew = HashSet<String>()
    val mediaIndex = FeedMediaUrlIndex(dao)
    for (ep in episodes) {
        val target = feedMap[ep.apFeedId] ?: continue
        apItemToEntryId[ep.apItemId] =
            upsertEpisodeInTx(
                dao = dao,
                ctx =
                    EpisodeUpsertContext(
                        rocheFeedId = target.collectionId,
                        feedUrl = target.feedUrl,
                        effectiveFeedType = target.effectiveFeedType,
                        nowIso = nowIso,
                        nodeId = nodeId,
                        mediaIndex = mediaIndex,
                        wasCreatedNew = wasCreatedNew,
                        acc = acc,
                    ),
                prep = ep,
            )
    }
    return CommittedEpisodesResult(
        apItemToEntryId = apItemToEntryId,
        wasCreatedNew = wasCreatedNew,
    )
}

private suspend fun commitFavoritesInTx(
    dao: RocheDao,
    favoriteItemIds: List<Long>,
    committedEps: CommittedEpisodesResult,
    nowIso: String,
    nodeId: String,
    acc: AntennaPodReportAccumulator,
) {
    if (favoriteItemIds.isEmpty()) return
    val seen = HashSet<String>()
    for (apItemId in favoriteItemIds) {
        val rocheId = committedEps.apItemToEntryId[apItemId]
        if (
            rocheId != null &&
                shouldStarImportedEpisodeInTx(dao, rocheId, seen, committedEps.wasCreatedNew)
        ) {
            if (acc.favoritesAdded == 0) {
                dao.ensureStarredSpecExists()
            }
            starImportedEpisodeInTx(dao, rocheId, nowIso, nodeId)
            acc.favoritesAdded++
        }
    }
}

private suspend fun shouldStarImportedEpisodeInTx(
    dao: RocheDao,
    rocheId: String,
    seen: MutableSet<String>,
    wasCreatedNew: Set<String>,
): Boolean {
    if (!seen.add(rocheId) || dao.hasCollectionMembership(STARRED_COLLECTION_ID, rocheId) != 0) {
        return false
    }
    return !isCollectionEntryTombstonedForExisting(
        dao,
        STARRED_COLLECTION_ID,
        rocheId,
        wasCreatedNew,
    )
}

private suspend fun starImportedEpisodeInTx(
    dao: RocheDao,
    rocheId: String,
    nowIso: String,
    nodeId: String,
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
}

private suspend fun isCollectionEntryTombstonedForExisting(
    dao: RocheDao,
    collectionId: String,
    entryId: String,
    wasCreatedNew: Set<String>,
): Boolean {
    if (entryId in wasCreatedNew) return false
    val natKey = collectionEntryNaturalKey(collectionId, entryId)
    return dao.getTombstone(TOMBSTONE_ENTITY_COLLECTION_ENTRY, natKey) != null
}

private suspend fun collectRestorableQueueIdsInTx(
    dao: RocheDao,
    queueItemIds: List<Long>,
    committedEps: CommittedEpisodesResult,
    existingIdSet: Set<String>,
): List<String> {
    val result = ArrayList<String>()
    val seen = HashSet<String>()
    for (apItemId in queueItemIds) {
        if (result.size >= MAX_ANTENNAPOD_QUEUE_ITEMS) break
        val entryId = committedEps.apItemToEntryId[apItemId]
        if (
            entryId != null &&
                isRestorableQueueCandidateInTx(dao, entryId, seen, existingIdSet, committedEps)
        ) {
            result.add(entryId)
        }
    }
    return result
}

private suspend fun isRestorableQueueCandidateInTx(
    dao: RocheDao,
    entryId: String,
    seen: MutableSet<String>,
    existingIdSet: Set<String>,
    committedEps: CommittedEpisodesResult,
): Boolean {
    if (!seen.add(entryId) || !dao.isEligibleForAudioQueueInTx(entryId)) return false
    return entryId in existingIdSet ||
        !isCollectionEntryTombstonedForExisting(
            dao,
            UP_NEXT_COLLECTION_ID,
            entryId,
            committedEps.wasCreatedNew,
        )
}

private suspend fun commitQueueInTx(
    dao: RocheDao,
    queueItemIds: List<Long>,
    committedEps: CommittedEpisodesResult,
    nodeId: String,
    acc: AntennaPodReportAccumulator,
): Boolean {
    if (queueItemIds.isEmpty()) {
        acc.queueItemsRestored = 0
        return false
    }
    val existingRows = dao.getCollectionMemberships(UP_NEXT_COLLECTION_ID)
    val existingIds = existingRows.map { it.entryId }
    val existingIdSet = existingIds.toHashSet()
    val importedQueueIds =
        collectRestorableQueueIdsInTx(dao, queueItemIds, committedEps, existingIdSet)
    if (importedQueueIds.isEmpty()) {
        acc.queueItemsRestored = 0
        return false
    }
    val queueChanges = antennapodCountQueueChanges(importedQueueIds, existingIds).toInt()
    acc.queueItemsRestored = queueChanges
    if (queueChanges == 0) return false
    val mergedOrder = antennapodMergeQueueOrder(importedQueueIds, existingIds)
    val newImportedIds = importedQueueIds.filterTo(HashSet()) { it !in existingIdSet }
    dao.ensureUpNextSpecExists()
    return dao.applyAudioQueueOrderInTx(
        existingRows = existingRows,
        targetIds = mergedOrder,
        clearTombstoneIds = newImportedIds,
        nodeId = nodeId,
    )
}

private suspend fun findExistingFeedPair(
    dao: RocheDao,
    feedUrl: String,
    feedSourcesByUrl: Map<String, FeedSourceEntity>,
): ExistingFeedPair? {
    val natKey = feedNaturalKey(feedUrl)
    val byIdent =
        dao.getEntryIdByIdentifier(SCHEME_FEED_URL, natKey)?.let { loadLiveFeedPair(dao, it) }
    return byIdent ?: feedSourcesByUrl[feedUrl]?.collectionId?.let { loadLiveFeedPair(dao, it) }
}

private suspend fun loadLiveFeedPair(dao: RocheDao, rawId: String): ExistingFeedPair? {
    val canonId = followMergedIdInDao(dao, rawId) ?: rawId
    val source = dao.getFeedSourceById(canonId) ?: return null
    val entry = dao.getEntryById(canonId) ?: return null
    return ExistingFeedPair(source = source, entry = entry)
}

private fun computeFeedUpdatePlan(
    existing: ExistingFeedPair,
    mapped: MappedAntennaPodFeed,
): FeedUpdatePlan {
    val protectedFields = extractUserEditedFeedSettings(existing.entry.metadataJson)
    val entryUserEdited = isEntryUserEdited(existing.entry.metadataJson)
    val existingFeedType = FeedType.fromWireValue(existing.source.sourceType)
    val promoteRss =
        existingFeedType == FeedType.RSS && FeedSettingKeys.FEED_TYPE !in protectedFields
    val effectiveFeedType = if (promoteRss) FeedType.PODCAST else existingFeedType
    val alignPodcastKind =
        promoteRss ||
            existingFeedType == FeedType.PODCAST && existing.entry.kind != ENTRY_KIND_PODCAST
    val existingSettings = existing.source.toPodcastFeedSettings().toCore()
    val (mergedSettings, settingsChanged) =
        if (effectiveFeedType == FeedType.PODCAST) {
            val merged =
                antennapodMergeFeedSettingsWithProtected(
                    existing = existingSettings,
                    imported = mapped.podcastSettings,
                    protectedFields = protectedFields,
                    isActive = existing.source.isActive,
                )
            merged.settings to merged.changed
        } else {
            existingSettings to false
        }
    val healTitle = shouldHealFeedTitle(existing, mapped, entryUserEdited, protectedFields)
    val backfillSummary =
        !entryUserEdited && needsTextBackfill(existing.entry.summary, mapped.description)
    val backfillThumb =
        !entryUserEdited && needsTextBackfill(existing.entry.thumbnailUrl, mapped.thumbnailUrl)
    return FeedUpdatePlan(
        promoteRss = promoteRss,
        alignPodcastKind = alignPodcastKind,
        effectiveFeedType = effectiveFeedType,
        healTitle = healTitle,
        backfillSummary = backfillSummary,
        backfillThumb = backfillThumb,
        settingsChanged = settingsChanged,
        mergedSettings = mergedSettings,
    )
}

private fun shouldHealFeedTitle(
    existing: ExistingFeedPair,
    mapped: MappedAntennaPodFeed,
    entryUserEdited: Boolean,
    protectedFields: List<String>,
): Boolean {
    if (entryUserEdited || FeedSettingKeys.FEED_TITLE in protectedFields) return false
    val existingUrl = existing.source.feedUrl
    val existingPlaceholder =
        isPlaceholderFeedTitle(existing.source.feedTitle, existingUrl) &&
            isPlaceholderFeedTitle(existing.entry.title, existingUrl)
    return existingPlaceholder && !isPlaceholderFeedTitle(mapped.title, existingUrl)
}

private const val SCHEME_FEED_URL = "feed_url"

private val FEED_CONTAINER_KINDS =
    setOf(ENTRY_KIND_PODCAST, ENTRY_KIND_PUBLICATION, ENTRY_KIND_CHANNEL, ENTRY_KIND_COLLECTION)

private suspend fun resolveNewFeedIdInDao(
    dao: RocheDao,
    rawDetId: String,
    natKey: String,
): String {
    val preservedId =
        dao.getEntryIdByIdentifier(SCHEME_FEED_URL, natKey)
            ?.let { followMergedIdInDao(dao, it) ?: it }
            ?.takeIf { candId ->
                val entry = dao.getEntryById(candId)
                entry != null &&
                    entry.mergedIntoId.isNullOrBlank() &&
                    entry.kind in FEED_CONTAINER_KINDS &&
                    dao.getFeedSourceById(candId) == null &&
                    dao.getCollectionSpecById(candId) == null
            }
    if (preservedId != null) return preservedId
    val existingEntry = dao.getEntryById(rawDetId)
    val detIdTaken =
        dao.getFeedSourceById(rawDetId) != null ||
            dao.getCollectionSpecById(rawDetId) != null ||
            existingEntry != null && !existingEntry.mergedIntoId.isNullOrBlank()
    return if (detIdTaken) UUID.randomUUID().toString() else rawDetId
}

private suspend fun insertNewFeedInTx(
    dao: RocheDao,
    mapped: MappedAntennaPodFeed,
    nodeId: String,
): String {
    val rawDetId = deterministicFeedId(mapped.feedUrl)
    val natKey = feedNaturalKey(mapped.feedUrl)
    val feedId = resolveNewFeedIdInDao(dao, rawDetId, natKey)
    val existingEntry = dao.getEntryById(feedId)
    val markDirty = isSyncablePublicUrl(mapped.feedUrl)
    if (markDirty) {
        dao.deleteTombstone(TOMBSTONE_ENTITY_FEED, natKey)
        dao.deleteTombstone(TOMBSTONE_ENTITY_FEED, rawDetId)
        if (feedId != rawDetId) {
            dao.deleteTombstone(TOMBSTONE_ENTITY_FEED, feedId)
        }
    }
    val s = mapped.podcastSettings.toDomain()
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
                customPlaybackSpeed = s.customPlaybackSpeed,
                skipIntroSecs = s.skipIntroSecs,
                skipEndingSecs = s.skipEndingSecs,
                skipSilence = s.skipSilence,
                volumeBoost = s.volumeBoost?.wireValue,
                newEpisodesAction = s.newEpisodesAction.wireValue,
                includeFilter = s.includeFilter,
                excludeFilter = s.excludeFilter,
                minDurationSecs = s.minDurationSecs,
            ),
        markDirty = markDirty,
        nodeId = nodeId,
    )
    if (natKey.isNotEmpty()) {
        dao.replaceEntryIdentifier(feedId, SCHEME_FEED_URL, natKey)
    }
    if (existingEntry != null && existingEntry.kind != ENTRY_KIND_PODCAST) {
        dao.getEntryById(feedId)
            ?.takeIf { it.kind != ENTRY_KIND_PODCAST }
            ?.let { entry ->
                dao.upsertEntry(entry.copy(kind = ENTRY_KIND_PODCAST))
            }
    }
    return feedId
}

private suspend fun updateExistingFeedInTx(
    dao: RocheDao,
    existing: ExistingFeedPair,
    mapped: MappedAntennaPodFeed,
    plan: FeedUpdatePlan,
    nowIso: String,
    nodeId: String,
) {
    val markDirty = isSyncablePublicUrl(existing.source.feedUrl)
    if (plan.feedSourceChanged(existing, mapped)) {
        val targetFetchFullContent =
            if (plan.promoteRss) false else existing.source.fetchFullContent
        val feedHlc = PersistedHlcClock.tickInTx(dao, nodeId)
        val s = plan.mergedSettings.toDomain()
        dao.upsertFeedSource(
            existing.source.copy(
                sourceType = plan.effectiveFeedType.wireValue,
                fetchFullContent = targetFetchFullContent,
                feedTitle = if (plan.healTitle) mapped.title else existing.source.feedTitle,
                siteUrl = existing.source.siteUrl?.takeIf { it.isNotBlank() } ?: mapped.siteUrl,
                language = existing.source.language?.takeIf { it.isNotBlank() } ?: mapped.language,
                autoDownloadEpisodes = s.autoDownloadEpisodes,
                customPlaybackSpeed = s.customPlaybackSpeed,
                skipIntroSecs = s.skipIntroSecs,
                skipEndingSecs = s.skipEndingSecs,
                skipSilence = s.skipSilence,
                volumeBoost = s.volumeBoost?.wireValue,
                newEpisodesAction = s.newEpisodesAction.wireValue,
                includeFilter = s.includeFilter,
                excludeFilter = s.excludeFilter,
                minDurationSecs = s.minDurationSecs,
                hlc = feedHlc,
                isLocalDirty = markDirty || existing.source.isLocalDirty,
            )
        )
    }
    updateExistingFeedEntryInTx(
        dao = dao,
        entry = existing.entry,
        mapped = mapped,
        plan = plan,
        nowIso = nowIso,
        nodeId = nodeId,
        markDirty = markDirty,
    )
    if (plan.promoteRss) {
        dao.reclassifyFeedItemsForType(
            feedId = existing.source.collectionId,
            targetFeedType = FeedType.PODCAST.wireValue,
            markDirty = markDirty,
            nowIso = nowIso,
            nodeId = nodeId,
        )
    }
}

private suspend fun updateExistingFeedEntryInTx(
    dao: RocheDao,
    entry: EntryEntity,
    mapped: MappedAntennaPodFeed,
    plan: FeedUpdatePlan,
    nowIso: String,
    nodeId: String,
    markDirty: Boolean,
) {
    val needsEntryWrite =
        plan.alignPodcastKind || plan.healTitle || plan.backfillSummary || plan.backfillThumb
    if (!needsEntryWrite) return
    val entryHlc = PersistedHlcClock.tickInTx(dao, nodeId)
    dao.upsertEntry(
        entry.copy(
            kind = if (plan.alignPodcastKind) ENTRY_KIND_PODCAST else entry.kind,
            title = if (plan.healTitle) mapped.title else entry.title,
            summary = if (plan.backfillSummary) mapped.description else entry.summary,
            thumbnailUrl = if (plan.backfillThumb) mapped.thumbnailUrl else entry.thumbnailUrl,
            updatedAt = nowIso,
            hlc = entryHlc,
            isLocalDirty = markDirty || entry.isLocalDirty,
        )
    )
}
