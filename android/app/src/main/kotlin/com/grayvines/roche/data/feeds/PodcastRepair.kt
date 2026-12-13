@file:Suppress("TooManyFunctions")

package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.ENTRY_KIND_PODCAST
import com.grayvines.roche.core.ENTRY_KIND_PODCAST_EPISODE
import com.grayvines.roche.core.FLAG_LOCAL_HLC
import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.inferContentTypeWireValue
import com.grayvines.roche.core.isDirectAudioUrl
import com.grayvines.roche.core.isDirectVideoUrl
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.parseDurationToSecondsLong
import com.grayvines.roche.core.resolveArticleDuration
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryContentPreviewRow
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.LIST_PREVIEW_HTML_CHARS
import com.grayvines.roche.data.local.LIST_PREVIEW_SUMMARY_CHARS
import com.grayvines.roche.data.local.LIST_PREVIEW_TEXT_CHARS
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.SyncDao
import com.grayvines.roche.data.local.entryKindForFeedTypeWire
import com.grayvines.roche.data.local.entryKindForItemWire

internal const val FLAG_REPAIRED_IMPLICIT_PODCASTS = "repaired_implicit_podcasts_v1"
internal const val FLAG_DECOUPLED_RSS_AUDIO_ENTRIES = "decoupled_rss_audio_entries_v1"
internal const val FLAG_MIGRATED_PODCAST_PREFS_HLC = "migrated_podcast_feed_settings_hlc_v1"

private const val CONTENT_TYPE_AUDIO = "audio"
private const val CONTENT_TYPE_VIDEO = "video"
private const val CONTENT_TYPE_ARTICLE = "article"
private const val FEED_TYPE_RSS = "rss"
private const val PODCAST_MAJORITY_DENOMINATOR = 2
private const val SQLITE_IN_CHUNK_SIZE = 450

internal suspend fun repairPodcastDataInTx(dao: RocheDao, nowIso: String, nodeId: String) {
    val entries = dao.getAllEntries()
    val feedSources = dao.getAllFeedSources()
    advanceLocalHlcWatermarkInTx(dao, entries, feedSources)
    val entriesById = entries.associateBy { it.id }
    val previews = dao.getAllEntryContentPreviews()
    val revertedIds = repairAudioEntriesInTx(dao, entriesById, previews, nowIso, nodeId)
    repairPodcastFeedsInTx(dao, feedSources, entriesById, previews, revertedIds, nowIso, nodeId)
}

private suspend fun advanceLocalHlcWatermarkInTx(
    dao: SyncDao,
    entries: List<EntryEntity>,
    feedSources: List<FeedSourceEntity>,
) {
    val maxExistingHlc =
        (entries.asSequence().map { it.hlc } + feedSources.asSequence().map { it.hlc })
            .mapNotNull { HlcTimestamp.parse(it) }
            .maxOrNull()
            ?.encode()
    if (maxExistingHlc != null) {
        dao.upsertLocalSyncFlagIfGreater(FLAG_LOCAL_HLC, maxExistingHlc)
    }
}

private suspend fun repairAudioEntriesInTx(
    dao: RocheDao,
    entriesById: Map<String, EntryEntity>,
    previews: List<EntryContentPreviewRow>,
    nowIso: String,
    nodeId: String,
): Set<String> {
    val candidateIds =
        previews
            .filter { row ->
                val entry = entriesById[row.entryId]
                entry != null &&
                    entry.mergedIntoId.isNullOrEmpty() &&
                    (isAudioContentType(row.contentType) ||
                        isBogusWebpageAudioUrl(row.audioUrl, entry.url, row.duration))
            }
            .map { it.entryId }
    if (candidateIds.isEmpty()) return emptySet()

    val fullContents =
        candidateIds.chunked(SQLITE_IN_CHUNK_SIZE).flatMap { chunk ->
            dao.getEntryContentsByIds(chunk)
        }
    val reverted = HashSet<String>()
    for (content in fullContents) {
        val entry = entriesById[content.entryId]
        if (entry != null && repairSingleAudioContent(dao, entry, content, nowIso, nodeId)) {
            reverted.add(entry.id)
        }
    }
    return reverted
}

private suspend fun repairSingleAudioContent(
    dao: RocheDao,
    entry: EntryEntity,
    content: EntryContentEntity,
    nowIso: String,
    nodeId: String,
): Boolean {
    val cleanedAudio =
        content.audioUrl?.trim()?.takeIf {
            it.isNotEmpty() && !isBogusWebpageAudioUrl(it, entry.url, content.duration)
        }
    val cleanedVideo =
        content.videoUrl?.trim()?.takeIf {
            it.isNotEmpty() && !isBogusWebpageVideoUrl(it, entry.url, content.duration)
        }
    val audioCleared = cleanedAudio == null && !content.audioUrl.isNullOrBlank()
    val needsAudioTypeRepair = isAudioContentType(content.contentType) && cleanedAudio == null
    return when {
        needsAudioTypeRepair && cleanedVideo != null -> {
            dao.upsertEntryContent(content.copy(contentType = CONTENT_TYPE_VIDEO, audioUrl = null))
            val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
            dao.upsertEntry(entry.copy(updatedAt = nowIso, hlc = hlc, isLocalDirty = true))
            false
        }
        needsAudioTypeRepair -> {
            reclassifyNonAudioEntry(dao, entry, content, nowIso, nodeId)
        }
        audioCleared -> {
            dao.upsertEntryContent(content.copy(audioUrl = null))
            val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
            dao.upsertEntry(entry.copy(updatedAt = nowIso, hlc = hlc, isLocalDirty = true))
            false
        }
        else -> {
            false
        }
    }
}

private suspend fun reclassifyNonAudioEntry(
    dao: RocheDao,
    entry: EntryEntity,
    content: EntryContentEntity,
    nowIso: String,
    nodeId: String,
): Boolean {
    val cleanUrl = entry.url?.trim()?.takeIf { it.isNotEmpty() }
    val inferred =
        if (cleanUrl != null) inferContentTypeWireValue(cleanUrl) else CONTENT_TYPE_ARTICLE
    val reverted = inferred != CONTENT_TYPE_AUDIO
    if (reverted) {
        applyEntryReclassification(dao, entry, content, inferred, nowIso, nodeId)
    }
    return reverted
}

@Suppress("LongParameterList")
private suspend fun applyEntryReclassification(
    dao: RocheDao,
    entry: EntryEntity,
    content: EntryContentEntity,
    reclassifiedType: String,
    nowIso: String,
    nodeId: String,
) {
    val targetKind =
        if (entry.kind == ENTRY_KIND_PODCAST_EPISODE) {
            entryKindForItemWire(reclassifiedType, null)
        } else {
            entry.kind
        }
    val recomputedDuration =
        resolveArticleDuration(
            existingDuration = null,
            isArticle = reclassifiedType == CONTENT_TYPE_ARTICLE,
            hasExtendedContent =
                content.contentHtml.orEmpty().length > LIST_PREVIEW_HTML_CHARS ||
                    content.contentText.orEmpty().length > LIST_PREVIEW_TEXT_CHARS ||
                    entry.summary.orEmpty().length > LIST_PREVIEW_SUMMARY_CHARS,
            fallbackTextSource =
                content.contentText ?: content.contentHtml ?: entry.summary.orEmpty(),
        )
    dao.upsertEntryContent(
        content.copy(
            contentType = reclassifiedType,
            audioUrl = null,
            duration = recomputedDuration,
        )
    )
    val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
    dao.upsertEntry(
        entry.copy(kind = targetKind, updatedAt = nowIso, hlc = hlc, isLocalDirty = true)
    )
}

@Suppress("LongParameterList")
private suspend fun repairPodcastFeedsInTx(
    dao: RocheDao,
    feedSources: List<FeedSourceEntity>,
    entriesById: Map<String, EntryEntity>,
    previews: List<EntryContentPreviewRow>,
    revertedIds: Set<String>,
    nowIso: String,
    nodeId: String,
) {
    val liveFeeds = feedSources.filter { fs ->
        val feedEntry = entriesById[fs.collectionId]
        feedEntry != null && feedEntry.mergedIntoId.isNullOrEmpty()
    }
    if (liveFeeds.isEmpty()) return

    val previewsById = previews.associateBy { it.entryId }
    val membersByCollection = dao.getAllCollectionEntries().groupBy { it.collectionId }
    for (fs in liveFeeds) {
        val feedEntry = entriesById[fs.collectionId] ?: continue
        val targetSourceType =
            resolveTargetFeedSourceType(
                fs = fs,
                members = membersByCollection[fs.collectionId].orEmpty().map { it.entryId },
                entriesById = entriesById,
                previewsById = previewsById,
                revertedIds = revertedIds,
            )
        val expectedKind = entryKindForFeedTypeWire(targetSourceType)
        if (targetSourceType != fs.sourceType || feedEntry.kind != expectedKind) {
            alignFeedTypeAndKindInTx(
                dao = dao,
                fs = fs,
                feedEntry = feedEntry,
                targetSourceType = targetSourceType,
                expectedKind = expectedKind,
                nowIso = nowIso,
                nodeId = nodeId,
            )
        }
    }
}

private fun resolveTargetFeedSourceType(
    fs: FeedSourceEntity,
    members: List<String>,
    entriesById: Map<String, EntryEntity>,
    previewsById: Map<String, EntryContentPreviewRow>,
    revertedIds: Set<String>,
): String {
    if (!fs.sourceType.equals(ENTRY_KIND_PODCAST, ignoreCase = true)) return fs.sourceType
    val liveMemberIds =
        members.distinct().filter { id ->
            val member = entriesById[id]
            member != null && member.mergedIntoId.isNullOrEmpty() && previewsById[id] != null
        }
    val audioCount = liveMemberIds.count { id ->
        id !in revertedIds && hasRealAudioContent(entriesById[id], previewsById[id])
    }
    val majorityNonAudio =
        liveMemberIds.isNotEmpty() && audioCount * PODCAST_MAJORITY_DENOMINATOR < liveMemberIds.size
    return if (majorityNonAudio) FEED_TYPE_RSS else fs.sourceType
}

@Suppress("LongParameterList")
private suspend fun alignFeedTypeAndKindInTx(
    dao: RocheDao,
    fs: FeedSourceEntity,
    feedEntry: EntryEntity,
    targetSourceType: String,
    expectedKind: String,
    nowIso: String,
    nodeId: String,
) {
    if (!fs.sourceType.equals(targetSourceType, ignoreCase = true)) {
        val fsHlc = PersistedHlcClock.tickInTx(dao, nodeId)
        dao.upsertFeedSource(
            fs.copy(sourceType = targetSourceType, hlc = fsHlc, isLocalDirty = true)
        )
    }
    if (feedEntry.kind != expectedKind) {
        val entryHlc = PersistedHlcClock.tickInTx(dao, nodeId)
        dao.upsertEntry(
            feedEntry.copy(
                kind = expectedKind,
                updatedAt = nowIso,
                hlc = entryHlc,
                isLocalDirty = true,
            )
        )
    }
}

private fun isAudioContentType(raw: String): Boolean =
    raw.equals(CONTENT_TYPE_AUDIO, ignoreCase = true) ||
        raw.equals(ENTRY_KIND_PODCAST, ignoreCase = true)

private fun isBogusWebpageAudioUrl(
    audioUrl: String?,
    entryUrl: String?,
    duration: String?,
): Boolean {
    if (parseDurationToSecondsLong(duration) != null) return false
    val cleanAudio = audioUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    val cleanEntry = entryUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    return canonicalizeSyncUrl(cleanAudio) == canonicalizeSyncUrl(cleanEntry) &&
        !isDirectAudioUrl(cleanAudio)
}

private fun isBogusWebpageVideoUrl(
    videoUrl: String?,
    entryUrl: String?,
    duration: String?,
): Boolean {
    if (parseDurationToSecondsLong(duration) != null) return false
    val cleanVideo = videoUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    val cleanEntry = entryUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    return canonicalizeSyncUrl(cleanVideo) == canonicalizeSyncUrl(cleanEntry) &&
        !isDirectVideoUrl(cleanVideo)
}

private fun hasRealAudioContent(
    entry: EntryEntity?,
    preview: EntryContentPreviewRow?,
): Boolean {
    if (entry == null || preview == null) return false
    val hasAudioUrl =
        preview.audioUrl?.trim()?.let {
            it.isNotEmpty() && !isBogusWebpageAudioUrl(it, entry.url, preview.duration)
        } == true
    val hasVideoUrl =
        preview.videoUrl?.trim()?.let {
            it.isNotEmpty() && !isBogusWebpageVideoUrl(it, entry.url, preview.duration)
        } == true
    val isPodcastVideo =
        preview.contentType.equals(CONTENT_TYPE_VIDEO, ignoreCase = true) && hasVideoUrl
    return hasAudioUrl || hasVideoUrl || isPodcastVideo || isAudioContentType(preview.contentType)
}

internal suspend fun decoupleRssAudioEntriesInTx(dao: RocheDao, nowIso: String, nodeId: String) {
    val entries = dao.getAllEntries()
    val feedSources = dao.getAllFeedSources()
    advanceLocalHlcWatermarkInTx(dao, entries, feedSources)
    val knownFeedIds = feedSources.mapTo(HashSet()) { it.collectionId }
    val podcastFeedIds =
        feedSources
            .filter { it.sourceType.equals(ENTRY_KIND_PODCAST, ignoreCase = true) }
            .mapTo(HashSet()) { it.collectionId }
    val allMemberships = dao.getAllCollectionEntries()
    val feedMemberIds =
        allMemberships.filter { it.collectionId in knownFeedIds }.mapTo(HashSet()) { it.entryId }
    val podcastMemberIds =
        allMemberships.filter { it.collectionId in podcastFeedIds }.mapTo(HashSet()) { it.entryId }
    val entriesById = entries.associateBy { it.id }
    val candidateIds =
        dao.getAllEntryContentPreviews()
            .filter { row ->
                val entry = entriesById[row.entryId]
                entry != null &&
                    entry.mergedIntoId.isNullOrEmpty() &&
                    entry.id in feedMemberIds &&
                    entry.id !in podcastMemberIds &&
                    (entry.kind == ENTRY_KIND_PODCAST_EPISODE ||
                        isAudioContentType(row.contentType))
            }
            .map { it.entryId }
    if (candidateIds.isEmpty()) return

    val fullContents =
        candidateIds.chunked(SQLITE_IN_CHUNK_SIZE).flatMap { chunk ->
            dao.getEntryContentsByIds(chunk)
        }
    for (content in fullContents) {
        val entry = entriesById[content.entryId] ?: continue
        decoupleSingleRssAudioItem(dao, entry, content, nowIso, nodeId)
    }
}

private suspend fun decoupleSingleRssAudioItem(
    dao: RocheDao,
    entry: EntryEntity,
    content: EntryContentEntity,
    nowIso: String,
    nodeId: String,
) {
    val inferredType =
        entry.url?.trim()?.takeIf { it.isNotEmpty() }?.let(::inferContentTypeWireValue)
            ?: CONTENT_TYPE_ARTICLE
    val targetKind = entryKindForItemWire(inferredType, content.audioUrl, isPodcastFeed = false)
    val contentChanged = content.contentType != inferredType
    val kindChanged = entry.kind != targetKind
    if (!contentChanged && !kindChanged) return
    if (contentChanged) {
        dao.upsertEntryContent(content.copy(contentType = inferredType))
    }
    val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
    dao.upsertEntry(
        entry.copy(kind = targetKind, updatedAt = nowIso, hlc = hlc, isLocalDirty = true)
    )
}

/**
 * One-time post-v20→v21 startup step: pre-M1 Android saved `autoDownloadEpisodes` and
 * `customPlaybackSpeed` locally without bumping `feed_sources.hlc` or `isLocalDirty`. Ticks HLC and
 * marks such public feed rows dirty so local podcast prefs sync upward instead of being wiped by
 * server defaults on the first M1 sync.
 */
internal suspend fun migrateLegacyPodcastPrefsInTx(dao: RocheDao, nodeId: String) {
    val feedSources = dao.getAllFeedSources()
    if (feedSources.isEmpty()) return
    advanceLocalHlcWatermarkInTx(dao, emptyList(), feedSources)
    for (source in feedSources) {
        val hasLegacyLocalPref = source.autoDownloadEpisodes || source.customPlaybackSpeed != null
        if (hasLegacyLocalPref && !source.isLocalDirty && isSyncablePublicUrl(source.feedUrl)) {
            val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
            dao.upsertFeedSource(source.copy(hlc = hlc, isLocalDirty = true))
        }
    }
}
