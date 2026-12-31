@file:Suppress("MagicNumber")

package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.ENTRY_KIND_ARTICLE
import com.grayvines.roche.core.ENTRY_KIND_PODCAST_EPISODE
import com.grayvines.roche.core.ENTRY_KIND_VIDEO
import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.SCHEME_ARXIV
import com.grayvines.roche.core.SCHEME_FEED_GUID
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_CONSUMPTION_LOG
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ENTRY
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
import com.grayvines.roche.core.isEntryUserEdited
import com.grayvines.roche.core.isSyncableItemUrl
import com.grayvines.roche.core.itemNaturalKey
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.core.parseMetadataJsonObject
import com.grayvines.roche.data.boards.BOARD_DEDUP_CONTAINER_KINDS
import com.grayvines.roche.data.boards.collectDedupEntryIdsInDao
import com.grayvines.roche.data.boards.pickBestDedupEntryInDao
import com.grayvines.roche.data.catalog.removeFromWantQueuesInDao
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
import com.grayvines.roche.data.local.getLiveLinkedComponentSiblingIds
import com.grayvines.roche.data.local.listSatisfyingRebroadcastIds
import com.grayvines.roche.data.local.removeAudioQueueEntryInTx
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.playback.parseMetadataJsonChapters
import java.time.Instant
import java.util.UUID
import kotlin.math.abs
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import uniffi.roche_core_ffi.FfiAntennaPodMappedEpisode
import uniffi.roche_core_ffi.antennapodEntryHasConflictingFeedGuid
import uniffi.roche_core_ffi.antennapodIsFallbackGuid
import uniffi.roche_core_ffi.podcastBackfillMetadataJson

internal const val ANTENNAPOD_INBOX_STATE_DISMISSED = "dismissed"
private const val INBOX_STATE_UNREAD = "unread"
private const val INBOX_STATE_NONE = "none"
private const val CONTENT_TYPE_ARTICLE = "article"
private const val CONTENT_TYPE_AUDIO = "audio"
private const val CONTENT_TYPE_VIDEO = "video"
private const val CONTENT_TYPE_PDF = "pdf"
private const val PROGRESS_EPSILON = 1e-6

internal data class EpisodeUpsertContext(
    val rocheFeedId: String,
    val feedUrl: String,
    val effectiveFeedType: FeedType,
    val nowIso: String,
    val nodeId: String,
    val mediaIndex: FeedMediaUrlIndex,
    val wasCreatedNew: MutableSet<String>,
    val acc: AntennaPodReportAccumulator,
)

private data class ExistingEpisodeSnapshot(
    val entry: EntryEntity,
    val content: EntryContentEntity?,
    val state: EntryStateEntity?,
    val isConsumed: Boolean,
    val linkedToFeed: Boolean,
    val hasChapters: Boolean,
    val hasPlayedDuration: Boolean,
)

private data class UnfinishSuppression(
    val suppressUntilMs: Long? = null,
    val hasLiveNonConsumedAutoLog: Boolean = false,
)

private data class UnfinishDecision(
    val allowFinish: Boolean,
    val suppressState: Boolean,
)

private data class MonotonicEpisodeState(
    val inboxState: String,
    val readAt: String?,
    val progress: Double,
    val interactionUpdatedAt: String?,
    val stateChanged: Boolean,
)

private data class NewEpisodeIdChoice(
    val entryId: String,
    val omitUrlIdentity: Boolean,
)

internal class FeedMediaUrlIndex(private val dao: RocheDao) {
    private val byFeed = HashMap<String, MutableMap<String, MutableList<String>>>()

    suspend fun findCandidates(rocheFeedId: String, mediaUrl: String): List<String> {
        val map = loadForFeed(rocheFeedId)
        val canon = canonicalizeSyncUrl(mediaUrl)
        val raw = mediaUrl.trim()
        val ordered = LinkedHashSet<String>()
        map[canon]?.let(ordered::addAll)
        map[raw]?.let(ordered::addAll)
        val live = ArrayList<String>(ordered.size)
        for (candidate in ordered) {
            resolveLiveNonContainerEntryId(dao, candidate)?.let(live::add)
        }
        return live
    }

    fun recordMedia(rocheFeedId: String, entryId: String, audioUrl: String?, videoUrl: String?) {
        val map = byFeed[rocheFeedId] ?: return
        indexMediaUrl(map, audioUrl, entryId)
        indexMediaUrl(map, videoUrl, entryId)
    }

    private suspend fun loadForFeed(rocheFeedId: String): MutableMap<String, MutableList<String>> {
        byFeed[rocheFeedId]?.let {
            return it
        }
        val map = HashMap<String, MutableList<String>>()
        val memberIds = dao.getCollectionMemberships(rocheFeedId).map { it.entryId }
        for (chunk in memberIds.chunked(SQLITE_DELETE_CHUNK_SIZE)) {
            val liveIds =
                dao.getEntriesByIds(chunk)
                    .filter { it.mergedIntoId.isNullOrBlank() }
                    .mapTo(HashSet()) { it.id }
            val contentsById = dao.getEntryContentsByIds(chunk).associateBy { it.entryId }
            for (memberId in chunk) {
                val content = if (memberId in liveIds) contentsById[memberId] else null
                if (content != null) {
                    indexMediaUrl(map, content.audioUrl, content.entryId)
                    indexMediaUrl(map, content.videoUrl, content.entryId)
                }
            }
        }
        byFeed[rocheFeedId] = map
        return map
    }

    private fun indexMediaUrl(
        map: MutableMap<String, MutableList<String>>,
        rawUrl: String?,
        entryId: String,
    ) {
        val clean = rawUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val canon = canonicalizeSyncUrl(clean)
        if (canon.isNotEmpty()) {
            appendUnique(map, canon, entryId)
        }
        appendUnique(map, clean, entryId)
    }

    private fun appendUnique(
        map: MutableMap<String, MutableList<String>>,
        key: String,
        entryId: String,
    ) {
        val bucket = map.getOrPut(key) { ArrayList(2) }
        if (entryId !in bucket) {
            bucket.add(entryId)
        }
    }
}

internal fun epochMsToUtcIso(ms: Long): String = formatUtcMillisIso(Instant.ofEpochMilli(ms))

private fun isPlayableMappedEpisode(ep: FfiAntennaPodMappedEpisode): Boolean =
    !ep.audioUrl.isNullOrBlank() || !ep.videoUrl.isNullOrBlank()

internal fun hasConflictingFeedGuid(
    existingGuids: Collection<String>,
    rocheFeedId: String,
    incomingFeedGuid: String?,
    fallbackFeedGuid: String? = null,
): Boolean =
    antennapodEntryHasConflictingFeedGuid(
        existingGuids = existingGuids.toList(),
        rocheFeedId = rocheFeedId,
        realFeedGuid = incomingFeedGuid,
        fallbackFeedGuid = fallbackFeedGuid,
    )

private suspend fun entryHasConflictingFeedGuidInDao(
    dao: RocheDao,
    entryId: String,
    rocheFeedId: String,
    realFeedGuid: String?,
    fallbackFeedGuid: String?,
): Boolean {
    val existingGuids =
        dao.getIdentifiersForEntry(entryId)
            .filter { it.scheme.equals(SCHEME_FEED_GUID, ignoreCase = true) }
            .map { it.value }
    return hasConflictingFeedGuid(existingGuids, rocheFeedId, realFeedGuid, fallbackFeedGuid)
}

private suspend fun findExistingEpisodeIdInDao(
    dao: RocheDao,
    rocheFeedId: String,
    feedUrl: String,
    prep: PreparedAntennaPodEpisode,
    mediaIndex: FeedMediaUrlIndex,
): String? {
    val mapped = prep.mapped
    val realGuidVal = mapped.guid?.let { feedGuidIdentifierValue(rocheFeedId, it) }
    val fallbackGuidVal =
        if (realGuidVal == null) {
            prep.fallbackGuid?.let { feedGuidIdentifierValue(rocheFeedId, it) }
        } else {
            null
        }
    val byGuid =
        findByGuidOrFallbackInDao(
            dao,
            rocheFeedId,
            feedUrl,
            realGuidVal,
            prep.fallbackGuid,
            fallbackGuidVal,
        )
    if (byGuid != null) return byGuid

    val byUrl =
        if (!mapped.hasSharedUrl) {
            findNonConflictingByUrlInDao(
                dao,
                rocheFeedId,
                feedUrl,
                mapped.url,
                realGuidVal,
                fallbackGuidVal,
            )
        } else {
            null
        }
    return byUrl
        ?: findNonConflictingByMediaInDao(
            dao,
            rocheFeedId,
            feedUrl,
            prep,
            realGuidVal,
            fallbackGuidVal,
            mediaIndex,
        )
}

private suspend fun findByGuidOrFallbackInDao(
    dao: RocheDao,
    rocheFeedId: String,
    feedUrl: String,
    realGuidVal: String?,
    rawFallbackGuid: String?,
    fallbackGuidVal: String?,
): String? {
    if (realGuidVal != null) {
        val raw = dao.getEntryIdByIdentifier(SCHEME_FEED_GUID, realGuidVal)
        return raw?.let { resolveLiveNonContainerEntryId(dao, it) }
    }
    val byIdent =
        fallbackGuidVal
            ?.let { dao.getEntryIdByIdentifier(SCHEME_FEED_GUID, it) }
            ?.let { resolveLiveNonContainerEntryId(dao, it) }
    if (byIdent != null) return byIdent

    val fbDetId = rawFallbackGuid?.let { deterministicFeedGuidItemId(feedUrl, it) } ?: return null
    val liveDet = resolveLiveNonContainerEntryId(dao, fbDetId) ?: return null
    val conflicts =
        entryHasConflictingFeedGuidInDao(dao, liveDet, rocheFeedId, null, fallbackGuidVal)
    return if (conflicts) null else liveDet
}

private suspend fun findNonConflictingByUrlInDao(
    dao: RocheDao,
    rocheFeedId: String,
    feedUrl: String,
    url: String,
    realFeedGuid: String?,
    fallbackFeedGuid: String?,
): String? {
    val detId = deterministicItemId(feedUrl, url)
    val liveDet = resolveLiveNonContainerEntryId(dao, detId)
    if (
        liveDet != null &&
            !entryHasConflictingFeedGuidInDao(
                dao,
                liveDet,
                rocheFeedId,
                realFeedGuid,
                fallbackFeedGuid,
            )
    ) {
        return liveDet
    }
    val candidates = collectDedupEntryIdsInDao(dao, url)
    if (candidates.isEmpty()) return null
    val nonConflicting = candidates.filter { cand ->
        !entryHasConflictingFeedGuidInDao(
            dao,
            cand,
            rocheFeedId,
            realFeedGuid,
            fallbackFeedGuid,
        )
    }
    return pickBestDedupEntryInDao(dao, nonConflicting)
}

private suspend fun findNonConflictingByMediaInDao(
    dao: RocheDao,
    rocheFeedId: String,
    feedUrl: String,
    prep: PreparedAntennaPodEpisode,
    realFeedGuid: String?,
    fallbackFeedGuid: String?,
    mediaIndex: FeedMediaUrlIndex,
): String? {
    if (prep.hasSharedMediaUrl) return null
    val mapped = prep.mapped
    val mediaUrl =
        mapped.audioUrl?.takeIf { it.isNotBlank() }
            ?: mapped.videoUrl?.takeIf { it.isNotBlank() }
            ?: return null
    for (cand in mediaIndex.findCandidates(rocheFeedId, mediaUrl)) {
        if (
            !entryHasConflictingFeedGuidInDao(
                dao,
                cand,
                rocheFeedId,
                realFeedGuid,
                fallbackFeedGuid,
            )
        ) {
            return cand
        }
    }
    return if (!mapped.hasSharedUrl && mediaUrl != mapped.url) {
        findNonConflictingByUrlInDao(
            dao,
            rocheFeedId,
            feedUrl,
            mediaUrl,
            realFeedGuid,
            fallbackFeedGuid,
        )
    } else {
        null
    }
}

private suspend fun chooseNewEpisodeIdInDao(
    dao: RocheDao,
    feedUrl: String,
    prep: PreparedAntennaPodEpisode,
): NewEpisodeIdChoice {
    val mapped = prep.mapped
    val urlChoice =
        if (!mapped.hasSharedUrl) {
            deterministicItemId(feedUrl, mapped.url)
                .takeIf { dao.getEntryById(it) == null }
                ?.let { NewEpisodeIdChoice(it, omitUrlIdentity = false) }
        } else {
            null
        }
    return urlChoice
        ?: mapped.guid
            ?.let { deterministicFeedGuidItemId(feedUrl, it) }
            ?.takeIf { dao.getEntryById(it) == null }
            ?.let { NewEpisodeIdChoice(it, omitUrlIdentity = true) }
        ?: prep.fallbackGuid
            ?.let { deterministicFeedGuidItemId(feedUrl, it) }
            ?.takeIf { dao.getEntryById(it) == null }
            ?.let { NewEpisodeIdChoice(it, omitUrlIdentity = true) }
        ?: NewEpisodeIdChoice(UUID.randomUUID().toString(), omitUrlIdentity = true)
}

private suspend fun isGroupConsumedInDao(dao: RocheDao, entryId: String): Boolean {
    if (dao.hasConsumedLogForEntry(entryId)) return true
    val peerIds =
        dao.getLiveLinkedComponentSiblingIds(entryId) + dao.listSatisfyingRebroadcastIds(entryId)
    return peerIds.any { dao.hasConsumedLogForEntry(it) }
}

private suspend fun loadExistingEpisodeSnapshot(
    dao: RocheDao,
    entryId: String,
    rocheFeedId: String,
): ExistingEpisodeSnapshot? {
    val entry = dao.getEntryById(entryId) ?: return null
    val content = dao.getEntryContentById(entryId)
    val state = dao.getEntryStateById(entryId)
    val isConsumed = isGroupConsumedInDao(dao, entryId)
    val linkedToFeed = dao.hasCollectionMembership(rocheFeedId, entryId) > 0
    val hasChapters = parseMetadataJsonChapters(entry.metadataJson).isNotEmpty()
    val hasPlayedDuration = hasPlayedDurationInMetadata(entry.metadataJson)
    return ExistingEpisodeSnapshot(
        entry = entry,
        content = content,
        state = state,
        isConsumed = isConsumed,
        linkedToFeed = linkedToFeed,
        hasChapters = hasChapters,
        hasPlayedDuration = hasPlayedDuration,
    )
}

private fun hasPlayedDurationInMetadata(metadataJson: String?): Boolean {
    val obj = parseMetadataJsonObject(metadataJson) ?: return false
    val playedMs = (obj["played_duration_ms"] as? JsonPrimitive)?.longOrNull ?: return false
    return playedMs > 0L
}

private fun maxOptMs(current: Long?, candidate: Long?): Long? =
    when {
        current != null && candidate != null -> maxOf(current, candidate)
        current != null -> current
        else -> candidate
    }

private fun consumptionLogWallMs(log: ConsumptionLogEntity): Long? {
    val tsMs = parseIsoInstant(log.ts)?.toEpochMilli()
    val createdMs = parseIsoInstant(log.createdAt)?.toEpochMilli()
    val hlcMs = HlcTimestamp.parse(log.hlc)?.wallMs
    return maxOptMs(maxOptMs(tsMs, createdMs), hlcMs)
}

private suspend fun findAutoTombstoneMsInDao(dao: RocheDao, entryId: String): Long? {
    val tomb =
        dao.getTombstone(TOMBSTONE_ENTITY_CONSUMPTION_LOG, deterministicAutoLogId(entryId))
            ?: return null
    val deletedMs = parseIsoInstant(tomb.deletedAt)?.toEpochMilli()
    val hlcMs = HlcTimestamp.parse(tomb.hlc)?.wallMs
    return maxOptMs(deletedMs, hlcMs)
}

private suspend fun findUnfinishSuppressionInDao(
    dao: RocheDao,
    entryId: String,
): UnfinishSuppression {
    val groupIds = buildList {
        add(entryId)
        addAll(dao.getLiveLinkedComponentSiblingIds(entryId))
    }
    var suppressUntilMs: Long? = null
    var hasLiveNonConsumedAutoLog = false
    for (gid in groupIds) {
        suppressUntilMs = maxOptMs(suppressUntilMs, findAutoTombstoneMsInDao(dao, gid))
        val autoLog = dao.getConsumptionLogById(deterministicAutoLogId(gid))
        if (
            autoLog != null &&
                ConsumptionStatus.fromWireValue(autoLog.status) != ConsumptionStatus.CONSUMED
        ) {
            if (gid == entryId) hasLiveNonConsumedAutoLog = true
            suppressUntilMs = maxOptMs(suppressUntilMs, consumptionLogWallMs(autoLog))
        }
        for (log in dao.getConsumptionLogsForEntry(gid)) {
            if (ConsumptionStatus.fromWireValue(log.status) == ConsumptionStatus.ABANDONED) {
                suppressUntilMs = maxOptMs(suppressUntilMs, consumptionLogWallMs(log))
            }
        }
    }
    return UnfinishSuppression(
        suppressUntilMs = suppressUntilMs,
        hasLiveNonConsumedAutoLog = hasLiveNonConsumedAutoLog,
    )
}

private fun isTimestampSuppressed(suppressUntilMs: Long?, eventMs: Long?): Boolean =
    suppressUntilMs != null && (eventMs == null || eventMs <= suppressUntilMs)

private suspend fun resolveUnfinishDecision(
    dao: RocheDao,
    snap: ExistingEpisodeSnapshot,
    mapped: FfiAntennaPodMappedEpisode,
    wasCreatedNew: Set<String>,
): UnfinishDecision {
    val needsCheck = snap.entry.id !in wasCreatedNew && !snap.isConsumed
    val suppression =
        if (needsCheck) findUnfinishSuppressionInDao(dao, snap.entry.id) else UnfinishSuppression()
    val suppressFinish =
        needsCheck &&
            mapped.isFinished &&
            (suppression.hasLiveNonConsumedAutoLog ||
                isTimestampSuppressed(suppression.suppressUntilMs, mapped.readAtMs))
    val suppressStaleProgress =
        needsCheck &&
            !mapped.isFinished &&
            isTimestampSuppressed(suppression.suppressUntilMs, mapped.interactionUpdatedAtMs)
    return UnfinishDecision(
        allowFinish = mapped.isFinished && !suppressFinish,
        suppressState = suppressFinish || suppressStaleProgress,
    )
}

internal fun needsTextBackfill(existing: String?, incoming: String?): Boolean =
    existing.isNullOrBlank() && !incoming.isNullOrBlank()

private fun isRocheRewoundUnfinished(
    snap: ExistingEpisodeSnapshot,
    mapped: FfiAntennaPodMappedEpisode,
): Boolean {
    val curProgress = snap.state?.progress ?: 0.0
    val existingInterMs = snap.state?.interactionUpdatedAt?.let(::parseIsoInstant)?.toEpochMilli()
    val mappedInterMs = mapped.interactionUpdatedAtMs
    val hasPriorPlayback = curProgress > 0.0 || snap.state?.readAt != null || snap.hasPlayedDuration
    return hasPriorPlayback &&
        existingInterMs != null &&
        (mappedInterMs == null || mappedInterMs <= existingInterMs)
}

private fun computeMonotonicEpisodeState(
    snap: ExistingEpisodeSnapshot,
    mapped: FfiAntennaPodMappedEpisode,
    decision: UnfinishDecision,
    rocheRewound: Boolean,
    nowIso: String,
): MonotonicEpisodeState {
    val curInbox = snap.state?.inboxState ?: INBOX_STATE_NONE
    val curProgress = snap.state?.progress ?: 0.0
    val preserveGroupConsumedSibling = snap.isConsumed && !mapped.isFinished && snap.state != null
    if (decision.suppressState || preserveGroupConsumedSibling) {
        return MonotonicEpisodeState(
            inboxState = curInbox,
            readAt = snap.state?.readAt,
            progress = curProgress,
            interactionUpdatedAt = snap.state?.interactionUpdatedAt,
            stateChanged = false,
        )
    }
    val (nextInbox, nextReadAt, nextProgress) =
        resolveMonotonicInboxAndProgress(snap, mapped, decision.allowFinish, rocheRewound, nowIso)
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
    allowFinish: Boolean,
    rocheRewound: Boolean,
    nowIso: String,
): Triple<String, String?, Double> {
    val curProgress = snap.state?.progress ?: 0.0
    val existingInbox = snap.state?.inboxState
    val dismissedInbox =
        if (existingInbox == null || existingInbox == INBOX_STATE_UNREAD) {
            ANTENNAPOD_INBOX_STATE_DISMISSED
        } else {
            existingInbox
        }
    val finishedReadAt = snap.state?.readAt ?: mapped.readAtMs?.let(::epochMsToUtcIso) ?: nowIso
    return when {
        snap.isConsumed -> Triple(dismissedInbox, finishedReadAt, maxOf(curProgress, 1.0))
        allowFinish -> Triple(dismissedInbox, finishedReadAt, 1.0)
        else ->
            Triple(
                existingInbox ?: mapped.inboxState,
                snap.state?.readAt,
                if (rocheRewound) curProgress else maxOf(curProgress, mapped.progress),
            )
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

private fun resolvePromotedEpisodeContentType(
    existing: EntryContentEntity?,
    mapped: FfiAntennaPodMappedEpisode,
    effectiveFeedType: FeedType,
    entryUserEdited: Boolean,
): String? {
    if (effectiveFeedType != FeedType.PODCAST || entryUserEdited) return null
    if (existing?.contentType.equals(CONTENT_TYPE_PDF, ignoreCase = true)) return null
    val hasAudio = !existing?.audioUrl.isNullOrBlank() || !mapped.audioUrl.isNullOrBlank()
    return when {
        hasAudio -> CONTENT_TYPE_AUDIO
        !mapped.videoUrl.isNullOrBlank() -> CONTENT_TYPE_VIDEO
        else -> null
    }
}

private fun shouldPromoteEpisodeKind(
    entry: EntryEntity,
    mapped: FfiAntennaPodMappedEpisode,
    effectiveFeedType: FeedType,
    entryUserEdited: Boolean,
): Boolean =
    effectiveFeedType == FeedType.PODCAST &&
        !entryUserEdited &&
        isPlayableMappedEpisode(mapped) &&
        (entry.kind == ENTRY_KIND_ARTICLE || entry.kind == ENTRY_KIND_VIDEO)

private fun contentBackfillChanges(
    existing: EntryContentEntity?,
    mapped: FfiAntennaPodMappedEpisode,
    effectiveFeedType: FeedType,
    entryUserEdited: Boolean,
): Boolean {
    val mappedDur = mapped.durationSecs?.let(::formatDurationSecondsLabel)
    val promotedCt =
        resolvePromotedEpisodeContentType(existing, mapped, effectiveFeedType, entryUserEdited)
    val contentTypePromotes = promotedCt != null && existing?.contentType != promotedCt
    return contentTypePromotes ||
        needsTextBackfill(existing?.contentHtml, mapped.contentHtml) ||
        needsTextBackfill(existing?.audioUrl, mapped.audioUrl) ||
        needsTextBackfill(existing?.videoUrl, mapped.videoUrl) ||
        needsTextBackfill(existing?.duration, mappedDur)
}

internal suspend fun upsertEpisodeInTx(
    dao: RocheDao,
    ctx: EpisodeUpsertContext,
    prep: PreparedAntennaPodEpisode,
): String {
    val existingId =
        findExistingEpisodeIdInDao(dao, ctx.rocheFeedId, ctx.feedUrl, prep, ctx.mediaIndex)
    if (existingId != null) {
        val snap = loadExistingEpisodeSnapshot(dao, existingId, ctx.rocheFeedId)
        if (snap != null) {
            updateExistingEpisodeInTx(dao, ctx, snap, prep.mapped)
            return existingId
        }
    }
    val detId = insertNewEpisodeInTx(dao, ctx, prep)
    ctx.mediaIndex.recordMedia(ctx.rocheFeedId, detId, prep.mapped.audioUrl, prep.mapped.videoUrl)
    return detId
}

private suspend fun updateExistingEpisodeInTx(
    dao: RocheDao,
    ctx: EpisodeUpsertContext,
    snap: ExistingEpisodeSnapshot,
    mapped: FfiAntennaPodMappedEpisode,
) {
    val entryId = snap.entry.id
    val markDirty = isSyncableItemUrl(snap.entry.url ?: mapped.url)
    val decision = resolveUnfinishDecision(dao, snap, mapped, ctx.wasCreatedNew)
    val rocheRewound =
        !snap.isConsumed && !decision.allowFinish && isRocheRewoundUnfinished(snap, mapped)
    val guidBackfilled = backfillFeedGuidIfMissing(dao, entryId, ctx.rocheFeedId, mapped.guid)
    val linkedNow = linkExistingEpisodeToFeedIfMissing(dao, ctx, snap, mapped, markDirty)
    val entryUserEdited = isEntryUserEdited(snap.entry.metadataJson)
    val entryMetaUpdated =
        updateExistingEntryMetaInTx(
            dao = dao,
            ctx = ctx,
            snap = snap,
            mapped = mapped,
            suppressPlayedDuration = decision.suppressState || rocheRewound,
            entryUserEdited = entryUserEdited,
            markDirty = markDirty,
        )
    val contentUpdated =
        updateExistingContentInTx(dao, ctx, snap, mapped, entryUserEdited, markDirty)
    if ((guidBackfilled || contentUpdated) && !entryMetaUpdated) {
        touchEntryForSyncInTx(dao, snap.entry, ctx.nowIso, ctx.nodeId, markDirty)
    }
    val monotonic = computeMonotonicEpisodeState(snap, mapped, decision, rocheRewound, ctx.nowIso)
    val stateUpdated =
        applyMonotonicStateInTx(dao, snap, monotonic, ctx.nowIso, ctx.nodeId, markDirty)
    val finishedChanged =
        applyFinishedEffectsInTx(dao, ctx, snap, mapped, decision.allowFinish, markDirty)
    val changed =
        guidBackfilled ||
            linkedNow ||
            entryMetaUpdated ||
            contentUpdated ||
            stateUpdated ||
            finishedChanged
    if (changed) {
        ctx.acc.episodesUpdated++
    }
}

private suspend fun clearItemUrlTombstonesInTx(
    dao: RocheDao,
    feedUrl: String,
    mappedUrl: String,
    existingUrl: String?,
    clearMappedUrl: Boolean,
) {
    val mappedCanon = canonicalizeSyncUrl(mappedUrl)
    val urls = buildList {
        if (clearMappedUrl && mappedUrl.isNotBlank()) add(mappedUrl)
        val cleanExisting = existingUrl?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanExisting != null && canonicalizeSyncUrl(cleanExisting) != mappedCanon) {
            add(cleanExisting)
        }
    }
    for (url in urls) {
        dao.deleteTombstone(TOMBSTONE_ENTITY_ITEM, itemNaturalKey(feedUrl, url))
        dao.deleteTombstone(TOMBSTONE_ENTITY_ITEM, itemNaturalKey(null, url))
    }
}

private suspend fun linkExistingEpisodeToFeedIfMissing(
    dao: RocheDao,
    ctx: EpisodeUpsertContext,
    snap: ExistingEpisodeSnapshot,
    mapped: FfiAntennaPodMappedEpisode,
    markDirty: Boolean,
): Boolean {
    if (snap.linkedToFeed) return false
    if (markDirty) {
        clearItemUrlTombstonesInTx(
            dao = dao,
            feedUrl = ctx.feedUrl,
            mappedUrl = mapped.url,
            existingUrl = snap.entry.url,
            clearMappedUrl = !mapped.hasSharedUrl,
        )
        dao.deleteTombstone(
            TOMBSTONE_ENTITY_COLLECTION_ENTRY,
            collectionEntryNaturalKey(ctx.rocheFeedId, snap.entry.id),
        )
    }
    val ceHlc = PersistedHlcClock.tickInTx(dao, ctx.nodeId)
    dao.upsertCollectionEntry(
        CollectionEntryEntity(
            collectionId = ctx.rocheFeedId,
            entryId = snap.entry.id,
            position = null,
            addedAt = ctx.nowIso,
            hlc = ceHlc,
            isLocalDirty = markDirty,
        )
    )
    ctx.mediaIndex.recordMedia(
        ctx.rocheFeedId,
        snap.entry.id,
        snap.content?.audioUrl?.takeIf { it.isNotBlank() },
        snap.content?.videoUrl?.takeIf { it.isNotBlank() },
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
    ctx: EpisodeUpsertContext,
    snap: ExistingEpisodeSnapshot,
    mapped: FfiAntennaPodMappedEpisode,
    allowFinish: Boolean,
    markDirty: Boolean,
): Boolean {
    if (!allowFinish || snap.isConsumed) return false
    val finIso = mapped.readAtMs?.let(::epochMsToUtcIso) ?: ctx.nowIso
    val insertedNew =
        insertAutoConsumedLogInTx(dao, snap.entry.id, finIso, ctx.nowIso, ctx.nodeId, markDirty)
    if (!insertedNew) return false
    ctx.acc.finishedLogged++
    dao.removeAudioQueueEntryInTx(snap.entry.id, ctx.nodeId)
    removeFromWantQueuesInDao(dao, snap.entry.id, ctx.nowIso, ctx.nodeId)
    return true
}

private data class EpisodeMetaBackfillPlan(
    val nextMeta: String?,
    val promoteKind: Boolean,
    val backfillSummary: Boolean,
    val backfillThumb: Boolean,
    val backfillPub: Boolean,
) {
    val needsWrite: Boolean
        get() = promoteKind || nextMeta != null || backfillSummary || backfillThumb || backfillPub
}

private fun computeEpisodeMetaBackfillPlan(
    snap: ExistingEpisodeSnapshot,
    mapped: FfiAntennaPodMappedEpisode,
    effectiveFeedType: FeedType,
    suppressPlayedDuration: Boolean,
    entryUserEdited: Boolean,
): EpisodeMetaBackfillPlan {
    val effectivePlayedMs = if (suppressPlayedDuration) null else mapped.playedDurationMs
    val nextMeta =
        podcastBackfillMetadataJson(
            existingMetadataJson = snap.entry.metadataJson,
            meta = mapped.podcastMeta,
            playedDurationMs = effectivePlayedMs,
            replaceVideoUrl = false,
        )
    return EpisodeMetaBackfillPlan(
        nextMeta = nextMeta,
        promoteKind =
            shouldPromoteEpisodeKind(snap.entry, mapped, effectiveFeedType, entryUserEdited),
        backfillSummary = !entryUserEdited && needsTextBackfill(snap.entry.summary, mapped.summary),
        backfillThumb =
            !entryUserEdited && needsTextBackfill(snap.entry.thumbnailUrl, mapped.thumbnailUrl),
        backfillPub =
            !entryUserEdited &&
                snap.entry.publishedAt.isNullOrBlank() &&
                mapped.publishedAtMs != null,
    )
}

private suspend fun updateExistingEntryMetaInTx(
    dao: RocheDao,
    ctx: EpisodeUpsertContext,
    snap: ExistingEpisodeSnapshot,
    mapped: FfiAntennaPodMappedEpisode,
    suppressPlayedDuration: Boolean,
    entryUserEdited: Boolean,
    markDirty: Boolean,
): Boolean {
    val plan =
        computeEpisodeMetaBackfillPlan(
            snap,
            mapped,
            ctx.effectiveFeedType,
            suppressPlayedDuration,
            entryUserEdited,
        )
    if (!snap.hasChapters && plan.nextMeta != null) {
        ctx.acc.chaptersImported += parseMetadataJsonChapters(plan.nextMeta).size
    }
    if (!plan.needsWrite) return false
    val hlc = PersistedHlcClock.tickInTx(dao, ctx.nodeId)
    val nextPublished =
        if (plan.backfillPub) {
            mapped.publishedAtMs?.let(::epochMsToUtcIso)
        } else {
            snap.entry.publishedAt
        }
    val nextSummary =
        if (plan.backfillSummary) {
            mapped.summary?.take(MAX_SQLITE_SUMMARY_CHARS)
        } else {
            snap.entry.summary
        }
    dao.upsertEntryPreservingMatchKey(
        snap.entry.copy(
            kind = if (plan.promoteKind) ENTRY_KIND_PODCAST_EPISODE else snap.entry.kind,
            summary = nextSummary,
            thumbnailUrl = if (plan.backfillThumb) mapped.thumbnailUrl else snap.entry.thumbnailUrl,
            publishedAt = nextPublished,
            releaseYear =
                if (plan.backfillPub) {
                    snap.entry.releaseYear ?: extractYearPrefix(nextPublished)
                } else {
                    snap.entry.releaseYear
                },
            metadataJson = plan.nextMeta ?: snap.entry.metadataJson,
            updatedAt = ctx.nowIso,
            hlc = hlc,
            isLocalDirty = markDirty || snap.entry.isLocalDirty,
        )
    )
    return true
}

private suspend fun updateExistingContentInTx(
    dao: RocheDao,
    ctx: EpisodeUpsertContext,
    snap: ExistingEpisodeSnapshot,
    mapped: FfiAntennaPodMappedEpisode,
    entryUserEdited: Boolean,
    markDirty: Boolean,
): Boolean {
    if (!contentBackfillChanges(snap.content, mapped, ctx.effectiveFeedType, entryUserEdited)) {
        return false
    }
    if (snap.content == null && markDirty) {
        clearItemUrlTombstonesInTx(
            dao = dao,
            feedUrl = ctx.feedUrl,
            mappedUrl = mapped.url,
            existingUrl = snap.entry.url,
            clearMappedUrl = !mapped.hasSharedUrl,
        )
    }
    val promotedCt =
        resolvePromotedEpisodeContentType(
            snap.content,
            mapped,
            ctx.effectiveFeedType,
            entryUserEdited,
        )
    val defaultNewCt =
        if (ctx.effectiveFeedType == FeedType.PODCAST) mapped.contentType else CONTENT_TYPE_ARTICLE
    val base =
        snap.content
            ?: EntryContentEntity(
                entryId = snap.entry.id,
                contentType = promotedCt ?: defaultNewCt,
            )
    val mappedDur = mapped.durationSecs?.let(::formatDurationSecondsLabel)
    val resolvedAudio = base.audioUrl?.takeIf { it.isNotBlank() } ?: mapped.audioUrl
    val resolvedVideo = base.videoUrl?.takeIf { it.isNotBlank() } ?: mapped.videoUrl
    dao.upsertEntryContent(
        base.copy(
            contentType = promotedCt ?: base.contentType,
            contentHtml =
                base.contentHtml?.takeIf { it.isNotBlank() }
                    ?: mapped.contentHtml?.take(MAX_SQLITE_HTML_CHARS),
            audioUrl = resolvedAudio,
            videoUrl = resolvedVideo,
            duration = base.duration?.takeIf { it.isNotBlank() } ?: mappedDur,
        )
    )
    ctx.mediaIndex.recordMedia(ctx.rocheFeedId, snap.entry.id, resolvedAudio, resolvedVideo)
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
    ctx: EpisodeUpsertContext,
    prep: PreparedAntennaPodEpisode,
): String {
    val mapped = prep.mapped
    val choice = chooseNewEpisodeIdInDao(dao, ctx.feedUrl, prep)
    val entryId = choice.entryId
    val markDirty = isSyncableItemUrl(mapped.url)
    if (markDirty) {
        clearNewEpisodeTombstonesInTx(
            dao = dao,
            rocheFeedId = ctx.rocheFeedId,
            feedUrl = ctx.feedUrl,
            entryId = entryId,
            itemUrl = mapped.url,
            clearUrlTombstones = !choice.omitUrlIdentity,
        )
    }
    val publishedIso = mapped.publishedAtMs?.let(::epochMsToUtcIso)
    val entryHlc = PersistedHlcClock.tickInTx(dao, ctx.nodeId)
    dao.upsertEntryPreservingMatchKey(
        buildNewEpisodeEntry(
            entryId = entryId,
            effectiveFeedType = ctx.effectiveFeedType,
            mapped = mapped,
            omitUrlIdentity = choice.omitUrlIdentity,
            publishedIso = publishedIso,
            nowIso = ctx.nowIso,
            entryHlc = entryHlc,
            markDirty = markDirty,
        )
    )
    ctx.wasCreatedNew.add(entryId)
    val readAtIso =
        insertNewEpisodeContentAndStateInTx(
            dao = dao,
            entryId = entryId,
            effectiveFeedType = ctx.effectiveFeedType,
            mapped = mapped,
            nowIso = ctx.nowIso,
            nodeId = ctx.nodeId,
            markDirty = markDirty,
        )
    attachNewEpisodeIdentifiersAndLinks(dao, ctx, entryId, prep, choice, markDirty)
    if (mapped.isFinished) {
        finalizeNewEpisodeFinishedInTx(dao, ctx, entryId, readAtIso ?: ctx.nowIso, markDirty)
    }
    ctx.acc.episodesCreated++
    ctx.acc.chaptersImported += mapped.podcastMeta.chapters.size
    return entryId
}

private suspend fun finalizeNewEpisodeFinishedInTx(
    dao: RocheDao,
    ctx: EpisodeUpsertContext,
    entryId: String,
    finishedIso: String,
    markDirty: Boolean,
) {
    val insertedNew =
        insertAutoConsumedLogInTx(dao, entryId, finishedIso, ctx.nowIso, ctx.nodeId, markDirty)
    if (insertedNew) {
        removeFromWantQueuesInDao(dao, entryId, ctx.nowIso, ctx.nodeId)
        ctx.acc.finishedLogged++
    }
}

private suspend fun insertNewEpisodeContentAndStateInTx(
    dao: RocheDao,
    entryId: String,
    effectiveFeedType: FeedType,
    mapped: FfiAntennaPodMappedEpisode,
    nowIso: String,
    nodeId: String,
    markDirty: Boolean,
): String? {
    val contentType =
        if (effectiveFeedType == FeedType.PODCAST) mapped.contentType else CONTENT_TYPE_ARTICLE
    dao.upsertEntryContent(
        EntryContentEntity(
            entryId = entryId,
            contentType = contentType,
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

private fun entryKindForFeedItem(effectiveFeedType: FeedType): String =
    if (effectiveFeedType == FeedType.PODCAST) {
        ENTRY_KIND_PODCAST_EPISODE
    } else {
        ENTRY_KIND_ARTICLE
    }

private fun buildNewEpisodeEntry(
    entryId: String,
    effectiveFeedType: FeedType,
    mapped: FfiAntennaPodMappedEpisode,
    omitUrlIdentity: Boolean,
    publishedIso: String?,
    nowIso: String,
    entryHlc: String,
    markDirty: Boolean,
): EntryEntity {
    val entryKind = entryKindForFeedItem(effectiveFeedType)
    return EntryEntity(
        id = entryId,
        kind = entryKind,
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
}

private suspend fun clearNewEpisodeTombstonesInTx(
    dao: RocheDao,
    rocheFeedId: String,
    feedUrl: String,
    entryId: String,
    itemUrl: String,
    clearUrlTombstones: Boolean,
) {
    dao.deleteTombstone(TOMBSTONE_ENTITY_ENTRY, entryId)
    clearItemUrlTombstonesInTx(
        dao = dao,
        feedUrl = feedUrl,
        mappedUrl = itemUrl,
        existingUrl = null,
        clearMappedUrl = clearUrlTombstones,
    )
    dao.deleteTombstone(
        TOMBSTONE_ENTITY_COLLECTION_ENTRY,
        collectionEntryNaturalKey(rocheFeedId, entryId),
    )
}

private suspend fun attachNewEpisodeIdentifiersAndLinks(
    dao: RocheDao,
    ctx: EpisodeUpsertContext,
    entryId: String,
    prep: PreparedAntennaPodEpisode,
    choice: NewEpisodeIdChoice,
    markDirty: Boolean,
) {
    val mapped = prep.mapped
    if (!choice.omitUrlIdentity) {
        val canonUrl = canonicalizeSyncUrl(mapped.url)
        if (canonUrl.isNotEmpty()) {
            dao.insertEntryIdentifierIgnore(EntryIdentifierEntity("url", canonUrl, entryId))
        }
        extractArxivIdentifier(mapped.url)?.let { arxiv ->
            dao.insertEntryIdentifierIgnore(EntryIdentifierEntity(SCHEME_ARXIV, arxiv, entryId))
        }
    }
    val rawGuidToStore = mapped.guid ?: prep.fallbackGuid
    rawGuidToStore?.let { guid ->
        feedGuidIdentifierValue(ctx.rocheFeedId, guid)?.let { fgVal ->
            dao.insertEntryIdentifierIgnore(EntryIdentifierEntity(SCHEME_FEED_GUID, fgVal, entryId))
        }
    }
    val ceHlc = PersistedHlcClock.tickInTx(dao, ctx.nodeId)
    dao.upsertCollectionEntry(
        CollectionEntryEntity(
            collectionId = ctx.rocheFeedId,
            entryId = entryId,
            position = null,
            addedAt = ctx.nowIso,
            hlc = ceHlc,
            isLocalDirty = markDirty,
        )
    )
}

internal suspend fun pruneStaleFallbackFeedGuidsInDao(
    dao: RocheDao,
    entryId: String,
    realFeedGuidValue: String,
): Boolean {
    if (antennapodIsFallbackGuid(realFeedGuidValue)) return false
    val colonIdx = realFeedGuidValue.indexOf(':')
    if (colonIdx <= 0) return false
    val feedId = realFeedGuidValue.substring(0, colonIdx)
    return dao.deleteFeedGuidsInRange(
        entryId = entryId,
        prefixInclusive = "$feedId:ap-fallback:",
        prefixExclusive = "$feedId:ap-fallback;",
    ) > 0
}

private suspend fun backfillFeedGuidIfMissing(
    dao: RocheDao,
    entryId: String,
    rocheFeedId: String,
    rawGuid: String?,
): Boolean {
    val fgVal = rawGuid?.let { feedGuidIdentifierValue(rocheFeedId, it) } ?: return false
    val existingOwner = dao.getEntryIdByIdentifier(SCHEME_FEED_GUID, fgVal)
    val inserted =
        if (existingOwner == null) {
            dao.insertEntryIdentifierIgnore(EntryIdentifierEntity(SCHEME_FEED_GUID, fgVal, entryId))
            dao.getEntryIdByIdentifier(SCHEME_FEED_GUID, fgVal) == entryId
        } else {
            false
        }
    val pruned =
        if (inserted || existingOwner == entryId) {
            pruneStaleFallbackFeedGuidsInDao(dao, entryId, fgVal)
        } else {
            false
        }
    return inserted || pruned
}

private suspend fun insertAutoConsumedLogInTx(
    dao: RocheDao,
    entryId: String,
    finishedIso: String,
    nowIso: String,
    nodeId: String,
    markDirty: Boolean,
): Boolean {
    val logId = deterministicAutoLogId(entryId)
    if (markDirty) {
        dao.deleteTombstone(TOMBSTONE_ENTITY_CONSUMPTION_LOG, logId)
    }
    val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
    val rowIds =
        dao.insertConsumptionLogsIgnoreBatch(
            listOf(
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
        )
    return rowIds.firstOrNull()?.let { it != -1L } == true
}

internal suspend fun resolveLiveNonContainerEntryId(dao: RocheDao, rawId: String): String? {
    val canonId = followMergedIdInDao(dao, rawId) ?: rawId
    val entry = dao.getEntryById(canonId) ?: return null
    return canonId.takeIf {
        entry.mergedIntoId.isNullOrBlank() && entry.kind !in BOARD_DEDUP_CONTAINER_KINDS
    }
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
