@file:Suppress("MagicNumber")

package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.ENTRY_KIND_ARTICLE
import com.grayvines.roche.core.ENTRY_KIND_PODCAST_EPISODE
import com.grayvines.roche.core.ENTRY_KIND_VIDEO
import com.grayvines.roche.core.SCHEME_ARXIV
import com.grayvines.roche.core.SCHEME_FEED_GUID
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_CONSUMPTION_LOG
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ITEM
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.canonicalizeUrlMatchKey
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.deterministicAutoLogId
import com.grayvines.roche.core.deterministicFeedGuidItemId
import com.grayvines.roche.core.deterministicItemId
import com.grayvines.roche.core.encodeCreatorsJson
import com.grayvines.roche.core.extractArxivIdentifier
import com.grayvines.roche.core.extractYearPrefix
import com.grayvines.roche.core.feedGuidIdentifierValue
import com.grayvines.roche.core.formatDurationSecondsLabel
import com.grayvines.roche.core.formatUtcMillisIso
import com.grayvines.roche.core.isSyncableItemUrl
import com.grayvines.roche.core.itemNaturalKey
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.data.boards.resolveDedupEntryIdInDao
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.MAX_SQLITE_HTML_CHARS
import com.grayvines.roche.data.local.MAX_SQLITE_SUMMARY_CHARS
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.SQLITE_DELETE_CHUNK_SIZE
import com.grayvines.roche.data.local.followMergedIdInDao
import com.grayvines.roche.data.local.removeAudioQueueEntryInTx
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.playback.parseMetadataJsonChapters
import java.time.Instant
import java.util.UUID
import kotlin.math.abs
import uniffi.roche_core_ffi.FfiAntennaPodMappedEpisode
import uniffi.roche_core_ffi.podcastBackfillMetadataJson

internal const val ANTENNAPOD_INBOX_STATE_DISMISSED = "dismissed"
private const val INBOX_STATE_UNREAD = "unread"
private const val INBOX_STATE_NONE = "none"
private const val PROGRESS_EPSILON = 1e-6

private data class ExistingEpisodeSnapshot(
    val entry: EntryEntity,
    val content: EntryContentEntity?,
    val state: EntryStateEntity?,
    val isConsumed: Boolean,
    val linkedToFeed: Boolean,
    val hasChapters: Boolean,
)

private data class MonotonicEpisodeState(
    val inboxState: String,
    val readAt: String?,
    val progress: Double,
    val interactionUpdatedAt: String?,
    val stateChanged: Boolean,
)

internal data class MappedEpisodeLink(
    val rocheEntryId: String,
    val finishedAfter: Boolean,
    val inboxAfter: String,
    val playable: Boolean,
)

internal class FeedMediaUrlIndex(private val dao: RocheDao) {
    private val byFeed = HashMap<String, MutableMap<String, String>>()

    suspend fun findByMediaUrl(rocheFeedId: String, mediaUrl: String): String? {
        val map = loadForFeed(rocheFeedId)
        val canon = canonicalizeSyncUrl(mediaUrl)
        val candidate = map[canon] ?: map[mediaUrl.trim()] ?: return null
        return resolveLiveEntryId(dao, candidate)
    }

    fun recordNew(rocheFeedId: String, entryId: String, audioUrl: String?, videoUrl: String?) {
        val map = byFeed[rocheFeedId] ?: return
        indexMediaUrl(map, audioUrl, entryId)
        indexMediaUrl(map, videoUrl, entryId)
    }

    private suspend fun loadForFeed(rocheFeedId: String): MutableMap<String, String> {
        byFeed[rocheFeedId]?.let {
            return it
        }
        val map = HashMap<String, String>()
        val memberIds = dao.getCollectionMemberships(rocheFeedId).map { it.entryId }
        for (chunk in memberIds.chunked(SQLITE_DELETE_CHUNK_SIZE)) {
            val liveIds =
                dao.getEntriesByIds(chunk)
                    .filter { it.mergedIntoId.isNullOrBlank() }
                    .mapTo(HashSet()) { it.id }
            for (content in dao.getEntryContentsByIds(chunk)) {
                if (content.entryId in liveIds) {
                    indexMediaUrl(map, content.audioUrl, content.entryId)
                    indexMediaUrl(map, content.videoUrl, content.entryId)
                }
            }
        }
        byFeed[rocheFeedId] = map
        return map
    }

    private fun indexMediaUrl(map: MutableMap<String, String>, rawUrl: String?, entryId: String) {
        val clean = rawUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val canon = canonicalizeSyncUrl(clean)
        if (canon.isNotEmpty() && canon !in map) map[canon] = entryId
        if (clean !in map) map[clean] = entryId
    }
}

internal fun epochMsToUtcIso(ms: Long): String = formatUtcMillisIso(Instant.ofEpochMilli(ms))

private fun isPlayableMappedEpisode(ep: FfiAntennaPodMappedEpisode): Boolean =
    !ep.audioUrl.isNullOrBlank() || !ep.videoUrl.isNullOrBlank()

internal fun hasConflictingFeedGuid(
    existingGuids: Collection<String>,
    rocheFeedId: String,
    incomingFeedGuid: String?,
): Boolean {
    if (existingGuids.isEmpty()) return false
    return if (incomingFeedGuid != null) {
        existingGuids.any { it != incomingFeedGuid }
    } else {
        val prefix = "$rocheFeedId:"
        existingGuids.any { !it.startsWith(prefix) }
    }
}

private suspend fun entryHasConflictingFeedGuidInDao(
    dao: RocheDao,
    entryId: String,
    rocheFeedId: String,
    incomingFeedGuid: String?,
): Boolean {
    val existingGuids =
        dao.getIdentifiersForEntry(entryId)
            .filter { it.scheme.equals(SCHEME_FEED_GUID, ignoreCase = true) }
            .map { it.value }
    return hasConflictingFeedGuid(existingGuids, rocheFeedId, incomingFeedGuid)
}

private suspend fun findExistingEpisodeIdInDao(
    dao: RocheDao,
    rocheFeedId: String,
    feedUrl: String,
    mapped: FfiAntennaPodMappedEpisode,
    mediaIndex: FeedMediaUrlIndex,
): String? {
    val guidVal = mapped.guid?.let { feedGuidIdentifierValue(rocheFeedId, it) }
    val guidRaw = guidVal?.let { dao.getEntryIdByIdentifier(SCHEME_FEED_GUID, it) }
    val guidLive = guidRaw?.let { resolveLiveEntryId(dao, it) }
    if (guidLive != null) return guidLive

    val byUrl =
        if (!mapped.hasSharedUrl) {
            findNonConflictingByUrlInDao(dao, rocheFeedId, feedUrl, mapped.url, guidVal)
        } else {
            null
        }
    if (byUrl != null) return byUrl

    return findNonConflictingByMediaInDao(dao, rocheFeedId, feedUrl, mapped, guidVal, mediaIndex)
}

private suspend fun findNonConflictingByUrlInDao(
    dao: RocheDao,
    rocheFeedId: String,
    feedUrl: String,
    url: String,
    incomingFeedGuid: String?,
): String? {
    val detId = deterministicItemId(feedUrl, url)
    val candidate =
        dao.getEntryById(detId)?.let { resolveLiveEntryId(dao, detId) }
            ?: resolveDedupEntryIdInDao(dao, url)
            ?: return null
    val conflict = entryHasConflictingFeedGuidInDao(dao, candidate, rocheFeedId, incomingFeedGuid)
    return if (conflict) null else candidate
}

private suspend fun findNonConflictingByMediaInDao(
    dao: RocheDao,
    rocheFeedId: String,
    feedUrl: String,
    mapped: FfiAntennaPodMappedEpisode,
    incomingFeedGuid: String?,
    mediaIndex: FeedMediaUrlIndex,
): String? {
    val mediaUrl =
        mapped.audioUrl?.takeIf { it.isNotBlank() }
            ?: mapped.videoUrl?.takeIf { it.isNotBlank() }
            ?: return null
    val scoped = mediaIndex.findByMediaUrl(rocheFeedId, mediaUrl)
    if (
        scoped != null &&
            !entryHasConflictingFeedGuidInDao(dao, scoped, rocheFeedId, incomingFeedGuid)
    ) {
        return scoped
    }
    return if (!mapped.hasSharedUrl && mediaUrl != mapped.url) {
        findNonConflictingByUrlInDao(dao, rocheFeedId, feedUrl, mediaUrl, incomingFeedGuid)
    } else {
        null
    }
}

private suspend fun chooseNewEpisodeIdInDao(
    dao: RocheDao,
    feedUrl: String,
    mapped: FfiAntennaPodMappedEpisode,
): Pair<String, Boolean> {
    if (!mapped.hasSharedUrl) {
        val urlCand = deterministicItemId(feedUrl, mapped.url)
        if (dao.getEntryById(urlCand) == null) {
            return urlCand to false
        }
    }
    val guidCand = mapped.guid?.let { deterministicFeedGuidItemId(feedUrl, it) }
    val resolved =
        if (guidCand != null && dao.getEntryById(guidCand) == null) {
            guidCand
        } else {
            UUID.randomUUID().toString()
        }
    return resolved to true
}

private suspend fun loadExistingEpisodeSnapshot(
    dao: RocheDao,
    entryId: String,
    rocheFeedId: String,
): ExistingEpisodeSnapshot? {
    val entry = dao.getEntryById(entryId) ?: return null
    val content = dao.getEntryContentById(entryId)
    val state = dao.getEntryStateById(entryId)
    val isConsumed = dao.hasConsumedLogForEntry(entryId)
    val linkedToFeed = dao.hasCollectionMembership(rocheFeedId, entryId) > 0
    val hasChapters = parseMetadataJsonChapters(entry.metadataJson).isNotEmpty()
    return ExistingEpisodeSnapshot(
        entry = entry,
        content = content,
        state = state,
        isConsumed = isConsumed,
        linkedToFeed = linkedToFeed,
        hasChapters = hasChapters,
    )
}

internal fun needsTextBackfill(existing: String?, incoming: String?): Boolean =
    existing.isNullOrBlank() && !incoming.isNullOrBlank()

private fun computeMonotonicEpisodeState(
    snap: ExistingEpisodeSnapshot,
    mapped: FfiAntennaPodMappedEpisode,
    nowIso: String,
): MonotonicEpisodeState {
    val curProgress = snap.state?.progress ?: 0.0
    val (nextInbox, nextReadAt, nextProgress) =
        resolveMonotonicInboxAndProgress(snap, mapped, curProgress, nowIso)
    val nextInterTs =
        maxIsoTimestamp(snap.state?.interactionUpdatedAt, mapped.interactionUpdatedAtMs)
    val stateChanged =
        hasEpisodeStateChanged(snap.state, nextInbox, nextReadAt, nextProgress, nextInterTs)
    return MonotonicEpisodeState(
        inboxState = nextInbox,
        readAt = nextReadAt,
        progress = nextProgress,
        interactionUpdatedAt = nextInterTs,
        stateChanged = stateChanged,
    )
}

private fun resolveMonotonicInboxAndProgress(
    snap: ExistingEpisodeSnapshot,
    mapped: FfiAntennaPodMappedEpisode,
    curProgress: Double,
    nowIso: String,
): Triple<String, String?, Double> {
    val curInbox = snap.state?.inboxState ?: INBOX_STATE_NONE
    val mappedReadAt = mapped.readAtMs?.let(::epochMsToUtcIso)
    return when {
        snap.isConsumed -> {
            val keepInbox =
                if (curInbox == INBOX_STATE_UNREAD) ANTENNAPOD_INBOX_STATE_DISMISSED else curInbox
            Triple(keepInbox, snap.state?.readAt ?: mappedReadAt ?: nowIso, maxOf(curProgress, 1.0))
        }
        mapped.isFinished -> {
            val keepInbox =
                if (curInbox == INBOX_STATE_UNREAD) ANTENNAPOD_INBOX_STATE_DISMISSED else curInbox
            Triple(keepInbox, snap.state?.readAt ?: mappedReadAt ?: nowIso, 1.0)
        }
        else -> {
            val keepInbox = snap.state?.inboxState ?: mapped.inboxState
            Triple(keepInbox, snap.state?.readAt, maxOf(curProgress, mapped.progress))
        }
    }
}

private fun hasEpisodeStateChanged(
    existing: EntryStateEntity?,
    nextInbox: String,
    nextReadAt: String?,
    nextProgress: Double,
    nextInterTs: String?,
): Boolean {
    if (existing == null) return true
    val inboxOrReadChanged = existing.inboxState != nextInbox || existing.readAt != nextReadAt
    val progressOrInterChanged =
        abs(nextProgress - existing.progress) > PROGRESS_EPSILON ||
            existing.interactionUpdatedAt != nextInterTs
    return inboxOrReadChanged || progressOrInterChanged
}

private fun backfillEpisodeMetadataJson(
    existingMetadataJson: String,
    mapped: FfiAntennaPodMappedEpisode,
): String? =
    podcastBackfillMetadataJson(
        existingMetadataJson = existingMetadataJson,
        meta = mapped.podcastMeta,
        playedDurationMs = mapped.playedDurationMs,
        replaceVideoUrl = false,
    )

private fun resolvePromotedEpisodeContentType(
    existing: EntryContentEntity?,
    mapped: FfiAntennaPodMappedEpisode,
): String? {
    val effectiveAudio = existing?.audioUrl?.takeIf { it.isNotBlank() } ?: mapped.audioUrl
    val effectiveVideo = existing?.videoUrl?.takeIf { it.isNotBlank() } ?: mapped.videoUrl
    return when {
        !effectiveAudio.isNullOrBlank() -> "audio"
        !effectiveVideo.isNullOrBlank() -> "video"
        else -> null
    }
}

private fun shouldPromoteEpisodeKind(
    entry: EntryEntity,
    mapped: FfiAntennaPodMappedEpisode,
): Boolean =
    isPlayableMappedEpisode(mapped) &&
        (entry.kind == ENTRY_KIND_ARTICLE || entry.kind == ENTRY_KIND_VIDEO)

private fun contentBackfillChanges(
    existing: EntryContentEntity?,
    mapped: FfiAntennaPodMappedEpisode,
): Boolean {
    val mappedDur = mapped.durationSecs?.let(::formatDurationSecondsLabel)
    val promotedCt = resolvePromotedEpisodeContentType(existing, mapped)
    val contentTypePromotes = promotedCt != null && existing?.contentType != promotedCt
    return contentTypePromotes ||
        needsTextBackfill(existing?.contentHtml, mapped.contentHtml) ||
        needsTextBackfill(existing?.audioUrl, mapped.audioUrl) ||
        needsTextBackfill(existing?.videoUrl, mapped.videoUrl) ||
        needsTextBackfill(existing?.duration, mappedDur)
}

private fun entryFieldsNeedBackfill(
    entry: EntryEntity,
    mapped: FfiAntennaPodMappedEpisode,
): Boolean =
    needsTextBackfill(entry.summary, mapped.summary) ||
        needsTextBackfill(entry.thumbnailUrl, mapped.thumbnailUrl) ||
        entry.publishedAt.isNullOrBlank() && mapped.publishedAtMs != null

internal suspend fun upsertEpisodeInTx(
    dao: RocheDao,
    rocheFeedId: String,
    feedUrl: String,
    mapped: FfiAntennaPodMappedEpisode,
    nowIso: String,
    nodeId: String,
    mediaIndex: FeedMediaUrlIndex,
    acc: AntennaPodReportAccumulator,
): MappedEpisodeLink {
    val playable = isPlayableMappedEpisode(mapped)
    val existingId = findExistingEpisodeIdInDao(dao, rocheFeedId, feedUrl, mapped, mediaIndex)
    if (existingId != null) {
        val snap = loadExistingEpisodeSnapshot(dao, existingId, rocheFeedId)
        if (snap != null) {
            val inboxAfter =
                updateExistingEpisodeInTx(dao, snap, rocheFeedId, mapped, nowIso, nodeId, acc)
            return MappedEpisodeLink(
                rocheEntryId = existingId,
                finishedAfter = snap.isConsumed || mapped.isFinished,
                inboxAfter = inboxAfter,
                playable = playable,
            )
        }
    }
    val detId = insertNewEpisodeInTx(dao, rocheFeedId, feedUrl, mapped, nowIso, nodeId, acc)
    mediaIndex.recordNew(rocheFeedId, detId, mapped.audioUrl, mapped.videoUrl)
    return MappedEpisodeLink(
        rocheEntryId = detId,
        finishedAfter = mapped.isFinished,
        inboxAfter = mapped.inboxState,
        playable = playable,
    )
}

private suspend fun updateExistingEpisodeInTx(
    dao: RocheDao,
    snap: ExistingEpisodeSnapshot,
    rocheFeedId: String,
    mapped: FfiAntennaPodMappedEpisode,
    nowIso: String,
    nodeId: String,
    acc: AntennaPodReportAccumulator,
): String {
    val entryId = snap.entry.id
    val markDirty = isSyncableItemUrl(snap.entry.url ?: mapped.url)
    val guidBackfilled = backfillFeedGuidIfMissing(dao, entryId, rocheFeedId, mapped.guid)
    val linkedNow =
        linkExistingEpisodeToFeedIfMissing(dao, snap, rocheFeedId, nowIso, nodeId, markDirty)
    val entryMetaUpdated =
        updateExistingEntryMetaInTx(dao, snap, mapped, nowIso, nodeId, markDirty, acc)
    val contentUpdated = updateExistingContentInTx(dao, snap, mapped)
    if ((guidBackfilled || contentUpdated) && !entryMetaUpdated) {
        touchEntryForSyncInTx(dao, snap.entry, nowIso, nodeId, markDirty)
    }
    val monotonic = computeMonotonicEpisodeState(snap, mapped, nowIso)
    val stateUpdated = applyMonotonicStateInTx(dao, snap, monotonic, nowIso, nodeId, markDirty)
    val finishedChanged =
        applyFinishedEffectsInTx(dao, snap, mapped, nowIso, nodeId, markDirty, acc)
    val changed =
        guidBackfilled ||
            linkedNow ||
            entryMetaUpdated ||
            contentUpdated ||
            stateUpdated ||
            finishedChanged
    if (changed) {
        acc.episodesUpdated++
    }
    return monotonic.inboxState
}

private suspend fun linkExistingEpisodeToFeedIfMissing(
    dao: RocheDao,
    snap: ExistingEpisodeSnapshot,
    rocheFeedId: String,
    nowIso: String,
    nodeId: String,
    markDirty: Boolean,
): Boolean {
    if (snap.linkedToFeed) return false
    if (markDirty) {
        dao.deleteTombstone(
            TOMBSTONE_ENTITY_COLLECTION_ENTRY,
            collectionEntryNaturalKey(rocheFeedId, snap.entry.id),
        )
    }
    val ceHlc = PersistedHlcClock.tickInTx(dao, nodeId)
    dao.upsertCollectionEntry(
        CollectionEntryEntity(
            collectionId = rocheFeedId,
            entryId = snap.entry.id,
            position = null,
            addedAt = nowIso,
            hlc = ceHlc,
            isLocalDirty = markDirty,
        )
    )
    return true
}

private suspend fun touchEntryForSyncInTx(
    dao: RocheDao,
    entry: EntryEntity,
    nowIso: String,
    nodeId: String,
    markDirty: Boolean,
) {
    val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
    dao.upsertEntryPreservingMatchKey(
        entry.copy(
            updatedAt = nowIso,
            hlc = hlc,
            isLocalDirty = markDirty || entry.isLocalDirty,
        )
    )
}

private suspend fun applyFinishedEffectsInTx(
    dao: RocheDao,
    snap: ExistingEpisodeSnapshot,
    mapped: FfiAntennaPodMappedEpisode,
    nowIso: String,
    nodeId: String,
    markDirty: Boolean,
    acc: AntennaPodReportAccumulator,
): Boolean {
    if (!mapped.isFinished) return false
    var changed = false
    if (!snap.isConsumed) {
        val finIso = mapped.readAtMs?.let(::epochMsToUtcIso) ?: nowIso
        insertAutoConsumedLogInTx(dao, snap.entry.id, finIso, nowIso, nodeId, markDirty)
        acc.finishedLogged++
        changed = true
    }
    val (removedIdx, _) = dao.removeAudioQueueEntryInTx(snap.entry.id, nodeId)
    if (removedIdx >= 0) {
        changed = true
    }
    return changed
}

private suspend fun updateExistingEntryMetaInTx(
    dao: RocheDao,
    snap: ExistingEpisodeSnapshot,
    mapped: FfiAntennaPodMappedEpisode,
    nowIso: String,
    nodeId: String,
    markDirty: Boolean,
    acc: AntennaPodReportAccumulator,
): Boolean {
    val nextMeta = backfillEpisodeMetadataJson(snap.entry.metadataJson, mapped)
    val mappedChaptersCount = mapped.podcastMeta.chapters.size
    if (!snap.hasChapters && mappedChaptersCount > 0) {
        acc.chaptersImported += mappedChaptersCount
    }
    val promoteKind = shouldPromoteEpisodeKind(snap.entry, mapped)
    if (!promoteKind && nextMeta == null && !entryFieldsNeedBackfill(snap.entry, mapped)) {
        return false
    }
    val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
    val publishedIso = mapped.publishedAtMs?.let(::epochMsToUtcIso)
    val nextPublished = snap.entry.publishedAt?.takeIf { it.isNotBlank() } ?: publishedIso
    dao.upsertEntryPreservingMatchKey(
        snap.entry.copy(
            kind = if (promoteKind) ENTRY_KIND_PODCAST_EPISODE else snap.entry.kind,
            summary =
                snap.entry.summary?.takeIf { it.isNotBlank() }
                    ?: mapped.summary?.take(MAX_SQLITE_SUMMARY_CHARS),
            thumbnailUrl =
                snap.entry.thumbnailUrl?.takeIf { it.isNotBlank() } ?: mapped.thumbnailUrl,
            publishedAt = nextPublished,
            releaseYear = snap.entry.releaseYear ?: extractYearPrefix(nextPublished),
            metadataJson = nextMeta ?: snap.entry.metadataJson,
            updatedAt = nowIso,
            hlc = hlc,
            isLocalDirty = markDirty || snap.entry.isLocalDirty,
        )
    )
    return true
}

private suspend fun updateExistingContentInTx(
    dao: RocheDao,
    snap: ExistingEpisodeSnapshot,
    mapped: FfiAntennaPodMappedEpisode,
): Boolean {
    if (!contentBackfillChanges(snap.content, mapped)) return false
    val promotedCt = resolvePromotedEpisodeContentType(snap.content, mapped)
    val base =
        snap.content
            ?: EntryContentEntity(
                entryId = snap.entry.id,
                contentType = promotedCt ?: mapped.contentType,
            )
    val mappedDur = mapped.durationSecs?.let(::formatDurationSecondsLabel)
    dao.upsertEntryContent(
        base.copy(
            contentType = promotedCt ?: base.contentType,
            contentHtml =
                base.contentHtml?.takeIf { it.isNotBlank() }
                    ?: mapped.contentHtml?.take(MAX_SQLITE_HTML_CHARS),
            audioUrl = base.audioUrl?.takeIf { it.isNotBlank() } ?: mapped.audioUrl,
            videoUrl = base.videoUrl?.takeIf { it.isNotBlank() } ?: mapped.videoUrl,
            duration = base.duration?.takeIf { it.isNotBlank() } ?: mappedDur,
        )
    )
    return true
}

private suspend fun applyMonotonicStateInTx(
    dao: RocheDao,
    snap: ExistingEpisodeSnapshot,
    monotonic: MonotonicEpisodeState,
    nowIso: String,
    nodeId: String,
    markDirty: Boolean,
): Boolean {
    if (!monotonic.stateChanged) return false
    val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
    val base = snap.state
    dao.upsertEntryState(
        EntryStateEntity(
            entryId = snap.entry.id,
            inboxState = monotonic.inboxState,
            readAt = monotonic.readAt,
            progress = monotonic.progress,
            interactionUpdatedAt = monotonic.interactionUpdatedAt,
            updatedAt = nowIso,
            isCachedOffline = base?.isCachedOffline ?: false,
            hlc = hlc,
            isLocalDirty = markDirty || base?.isLocalDirty == true,
        )
    )
    return true
}

private suspend fun insertNewEpisodeInTx(
    dao: RocheDao,
    rocheFeedId: String,
    feedUrl: String,
    mapped: FfiAntennaPodMappedEpisode,
    nowIso: String,
    nodeId: String,
    acc: AntennaPodReportAccumulator,
): String {
    val (entryId, omitUrlIdentity) = chooseNewEpisodeIdInDao(dao, feedUrl, mapped)
    val markDirty = isSyncableItemUrl(mapped.url)
    if (markDirty) {
        clearNewEpisodeTombstonesInTx(
            dao = dao,
            rocheFeedId = rocheFeedId,
            feedUrl = feedUrl,
            entryId = entryId,
            itemUrl = mapped.url,
            clearUrlTombstones = !omitUrlIdentity,
        )
    }
    val publishedIso = mapped.publishedAtMs?.let(::epochMsToUtcIso)
    val entryHlc = PersistedHlcClock.tickInTx(dao, nodeId)
    dao.upsertEntryPreservingMatchKey(
        buildNewEpisodeEntry(
            entryId = entryId,
            mapped = mapped,
            omitUrlIdentity = omitUrlIdentity,
            publishedIso = publishedIso,
            nowIso = nowIso,
            entryHlc = entryHlc,
            markDirty = markDirty,
        )
    )
    val readAtIso =
        insertNewEpisodeContentAndStateInTx(dao, entryId, mapped, nowIso, nodeId, markDirty)
    attachNewEpisodeIdentifiersAndLinks(
        dao = dao,
        entryId = entryId,
        rocheFeedId = rocheFeedId,
        mapped = mapped,
        omitUrlIdentity = omitUrlIdentity,
        nowIso = nowIso,
        nodeId = nodeId,
        markDirty = markDirty,
    )
    if (mapped.isFinished) {
        insertAutoConsumedLogInTx(dao, entryId, readAtIso ?: nowIso, nowIso, nodeId, markDirty)
        acc.finishedLogged++
    }
    acc.episodesCreated++
    acc.chaptersImported += mapped.podcastMeta.chapters.size
    return entryId
}

private suspend fun insertNewEpisodeContentAndStateInTx(
    dao: RocheDao,
    entryId: String,
    mapped: FfiAntennaPodMappedEpisode,
    nowIso: String,
    nodeId: String,
    markDirty: Boolean,
): String? {
    dao.upsertEntryContent(
        EntryContentEntity(
            entryId = entryId,
            contentType = mapped.contentType,
            contentHtml = mapped.contentHtml?.take(MAX_SQLITE_HTML_CHARS),
            audioUrl = mapped.audioUrl,
            videoUrl = mapped.videoUrl,
            duration = mapped.durationSecs?.let(::formatDurationSecondsLabel),
        )
    )
    val readAtIso =
        mapped.readAtMs?.let(::epochMsToUtcIso) ?: if (mapped.isFinished) nowIso else null
    val stateHlc = PersistedHlcClock.tickInTx(dao, nodeId)
    dao.upsertEntryState(
        EntryStateEntity(
            entryId = entryId,
            inboxState = mapped.inboxState,
            readAt = readAtIso,
            progress = mapped.progress,
            interactionUpdatedAt = mapped.interactionUpdatedAtMs?.let(::epochMsToUtcIso),
            updatedAt = nowIso,
            hlc = stateHlc,
            isLocalDirty = markDirty,
        )
    )
    return readAtIso
}

private fun buildNewEpisodeEntry(
    entryId: String,
    mapped: FfiAntennaPodMappedEpisode,
    omitUrlIdentity: Boolean,
    publishedIso: String?,
    nowIso: String,
    entryHlc: String,
    markDirty: Boolean,
): EntryEntity =
    EntryEntity(
        id = entryId,
        kind = ENTRY_KIND_PODCAST_EPISODE,
        title = mapped.title,
        creatorsJson = encodeCreatorsJson(mapped.creators),
        url = mapped.url,
        publishedAt = publishedIso,
        releaseYear = extractYearPrefix(publishedIso),
        summary = mapped.summary?.take(MAX_SQLITE_SUMMARY_CHARS),
        thumbnailUrl = mapped.thumbnailUrl,
        metadataJson = mapped.metadataJson.ifBlank { "{}" },
        createdAt = nowIso,
        updatedAt = nowIso,
        hlc = entryHlc,
        isLocalDirty = markDirty,
        urlMatchKey = if (omitUrlIdentity) null else canonicalizeUrlMatchKey(mapped.url),
    )

private suspend fun clearNewEpisodeTombstonesInTx(
    dao: RocheDao,
    rocheFeedId: String,
    feedUrl: String,
    entryId: String,
    itemUrl: String,
    clearUrlTombstones: Boolean,
) {
    if (clearUrlTombstones) {
        dao.deleteTombstone(TOMBSTONE_ENTITY_ITEM, itemNaturalKey(feedUrl, itemUrl))
        dao.deleteTombstone(TOMBSTONE_ENTITY_ITEM, itemNaturalKey(null, itemUrl))
    }
    dao.deleteTombstone(
        TOMBSTONE_ENTITY_COLLECTION_ENTRY,
        collectionEntryNaturalKey(rocheFeedId, entryId),
    )
}

private suspend fun attachNewEpisodeIdentifiersAndLinks(
    dao: RocheDao,
    entryId: String,
    rocheFeedId: String,
    mapped: FfiAntennaPodMappedEpisode,
    omitUrlIdentity: Boolean,
    nowIso: String,
    nodeId: String,
    markDirty: Boolean,
) {
    if (!omitUrlIdentity) {
        val canonUrl = canonicalizeSyncUrl(mapped.url)
        if (canonUrl.isNotEmpty()) {
            dao.insertEntryIdentifierIgnore(EntryIdentifierEntity("url", canonUrl, entryId))
        }
        extractArxivIdentifier(mapped.url)?.let { arxiv ->
            dao.insertEntryIdentifierIgnore(EntryIdentifierEntity(SCHEME_ARXIV, arxiv, entryId))
        }
    }
    mapped.guid?.let { guid ->
        feedGuidIdentifierValue(rocheFeedId, guid)?.let { fgVal ->
            dao.insertEntryIdentifierIgnore(EntryIdentifierEntity(SCHEME_FEED_GUID, fgVal, entryId))
        }
    }
    val ceHlc = PersistedHlcClock.tickInTx(dao, nodeId)
    dao.upsertCollectionEntry(
        CollectionEntryEntity(
            collectionId = rocheFeedId,
            entryId = entryId,
            position = null,
            addedAt = nowIso,
            hlc = ceHlc,
            isLocalDirty = markDirty,
        )
    )
}

private suspend fun backfillFeedGuidIfMissing(
    dao: RocheDao,
    entryId: String,
    rocheFeedId: String,
    rawGuid: String?,
): Boolean {
    val fgVal = rawGuid?.let { feedGuidIdentifierValue(rocheFeedId, it) } ?: return false
    if (dao.getEntryIdByIdentifier(SCHEME_FEED_GUID, fgVal) != null) return false
    dao.insertEntryIdentifierIgnore(EntryIdentifierEntity(SCHEME_FEED_GUID, fgVal, entryId))
    return dao.getEntryIdByIdentifier(SCHEME_FEED_GUID, fgVal) == entryId
}

private suspend fun insertAutoConsumedLogInTx(
    dao: RocheDao,
    entryId: String,
    finishedIso: String,
    nowIso: String,
    nodeId: String,
    markDirty: Boolean,
) {
    val logId = deterministicAutoLogId(entryId)
    if (markDirty) {
        dao.deleteTombstone(TOMBSTONE_ENTITY_CONSUMPTION_LOG, logId)
    }
    val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
    dao.insertConsumptionLogIgnore(
        ConsumptionLogEntity(
            id = logId,
            entryId = entryId,
            ts = finishedIso,
            status = ConsumptionStatus.CONSUMED.wireValue,
            notes = null,
            createdAt = nowIso,
            hlc = hlc,
            isLocalDirty = markDirty,
        )
    )
}

internal suspend fun resolveLiveEntryId(dao: RocheDao, rawId: String): String? {
    val canonId = followMergedIdInDao(dao, rawId) ?: rawId
    return canonId.takeIf { dao.getEntryById(it) != null }
}

private fun maxIsoTimestamp(existingIso: String?, incomingMs: Long?): String? {
    val existingMs = existingIso?.let(::parseIsoInstant)?.toEpochMilli()
    return when {
        existingMs != null && incomingMs != null ->
            if (incomingMs > existingMs) epochMsToUtcIso(incomingMs) else existingIso
        existingIso != null -> existingIso
        incomingMs != null -> epochMsToUtcIso(incomingMs)
        else -> null
    }
}
