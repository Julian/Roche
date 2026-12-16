package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.ENTRY_KIND_PODCAST_EPISODE
import com.grayvines.roche.core.SCHEME_FEED_GUID
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.feedGuidIdentifierValue
import com.grayvines.roche.core.formatDurationSecondsLabel
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.RocheDao
import uniffi.roche_core_ffi.FfiAntennaPodMappedEpisode

internal class PreviewVirtualEntry(
    var snap: ExistingEpisodeSnapshot,
    val guids: MutableSet<String>,
) {
    fun conflictsWith(rocheFeedId: String, incomingFeedGuid: String?): Boolean =
        hasConflictingFeedGuid(guids, rocheFeedId, incomingFeedGuid)
}

internal class PreviewBatchOverlay {
    val byGuid = HashMap<String, String>()
    val byCanonUrl = HashMap<String, String>()
    val byFeedMedia = HashMap<Pair<String, String>, String>()
    val virtualEntries = HashMap<String, PreviewVirtualEntry>()
    val reservedNewIds = HashSet<String>()
    val newlyFinishedIds = HashSet<String>()

    fun findInBatch(
        rocheFeedId: String,
        mapped: FfiAntennaPodMappedEpisode,
        feedGuidVal: String?,
    ): String? {
        val byGuidMatch = feedGuidVal?.let { byGuid[it] }
        if (byGuidMatch != null) return byGuidMatch

        val byUrlMatch =
            if (!mapped.hasSharedUrl) {
                lookupNonConflicting(
                    byCanonUrl[canonicalizeSyncUrl(mapped.url)],
                    rocheFeedId,
                    feedGuidVal,
                )
            } else {
                null
            }
        if (byUrlMatch != null) return byUrlMatch

        return findMediaInBatch(rocheFeedId, mapped, feedGuidVal)
    }

    private fun findMediaInBatch(
        rocheFeedId: String,
        mapped: FfiAntennaPodMappedEpisode,
        feedGuidVal: String?,
    ): String? {
        val mediaUrl =
            mapped.audioUrl?.takeIf { it.isNotBlank() }
                ?: mapped.videoUrl?.takeIf { it.isNotBlank() }
                ?: return null
        val scoped =
            lookupNonConflicting(
                byFeedMedia[rocheFeedId to canonicalizeSyncUrl(mediaUrl)]
                    ?: byFeedMedia[rocheFeedId to mediaUrl.trim()],
                rocheFeedId,
                feedGuidVal,
            )
        if (scoped != null) return scoped
        return if (!mapped.hasSharedUrl && mediaUrl != mapped.url) {
            lookupNonConflicting(
                byCanonUrl[canonicalizeSyncUrl(mediaUrl)],
                rocheFeedId,
                feedGuidVal,
            )
        } else {
            null
        }
    }

    private fun lookupNonConflicting(
        candidateId: String?,
        rocheFeedId: String,
        feedGuidVal: String?,
    ): String? {
        val id = candidateId ?: return null
        val virt = virtualEntries[id]
        return if (virt != null && virt.conflictsWith(rocheFeedId, feedGuidVal)) null else id
    }

    fun registerNew(
        entryId: String,
        rocheFeedId: String,
        mapped: FfiAntennaPodMappedEpisode,
        feedGuidVal: String?,
        nowIso: String,
    ) {
        reservedNewIds.add(entryId)
        val guids = HashSet<String>()
        if (feedGuidVal != null) {
            byGuid[feedGuidVal] = entryId
            guids.add(feedGuidVal)
        }
        if (!mapped.hasSharedUrl) {
            val canonUrl = canonicalizeSyncUrl(mapped.url)
            if (canonUrl.isNotEmpty() && canonUrl !in byCanonUrl) {
                byCanonUrl[canonUrl] = entryId
            }
        }
        recordMediaKeys(rocheFeedId, entryId, mapped.audioUrl, mapped.videoUrl)
        virtualEntries[entryId] =
            PreviewVirtualEntry(
                snap = buildVirtualNewSnapshot(entryId, mapped, nowIso),
                guids = guids,
            )
    }

    fun recordMediaKeys(
        rocheFeedId: String,
        entryId: String,
        audioUrl: String?,
        videoUrl: String?,
    ) {
        val raw =
            audioUrl?.trim()?.takeIf { it.isNotEmpty() }
                ?: videoUrl?.trim()?.takeIf { it.isNotEmpty() }
        if (raw != null) {
            val canon = canonicalizeSyncUrl(raw)
            val canonKey = rocheFeedId to canon
            if (canon.isNotEmpty() && canonKey !in byFeedMedia) {
                byFeedMedia[canonKey] = entryId
            }
            val rawKey = rocheFeedId to raw
            if (rawKey !in byFeedMedia) {
                byFeedMedia[rawKey] = entryId
            }
        }
    }
}

internal suspend fun previewSingleEpisodeWithOverlay(
    dao: RocheDao,
    rocheFeedId: String,
    feedUrl: String,
    mapped: FfiAntennaPodMappedEpisode,
    nowIso: String,
    mediaIndex: FeedMediaUrlIndex,
    overlay: PreviewBatchOverlay,
    acc: AntennaPodReportAccumulator,
): MappedEpisodeLink {
    val playable = isPlayableMappedEpisode(mapped)
    val feedGuidVal = mapped.guid?.let { feedGuidIdentifierValue(rocheFeedId, it) }
    val existingId =
        findExistingEpisodeIdInDao(dao, rocheFeedId, feedUrl, mapped, mediaIndex)
            ?: overlay.findInBatch(rocheFeedId, mapped, feedGuidVal)

    if (existingId != null) {
        val virt = loadOrGetVirtualEntry(dao, existingId, rocheFeedId, overlay)
        if (virt != null) {
            return previewExistingVirtualEpisode(
                dao = dao,
                existingId = existingId,
                rocheFeedId = rocheFeedId,
                mapped = mapped,
                feedGuidVal = feedGuidVal,
                nowIso = nowIso,
                playable = playable,
                virt = virt,
                overlay = overlay,
                acc = acc,
            )
        }
    }

    val newId = chooseNewEpisodeIdInDao(dao, feedUrl, mapped, overlay.reservedNewIds)
    acc.episodesCreated++
    acc.chaptersImported += mapped.chaptersCount.toInt()
    if (mapped.isFinished) {
        acc.finishedLogged++
    }
    overlay.registerNew(newId, rocheFeedId, mapped, feedGuidVal, nowIso)
    return MappedEpisodeLink(
        rocheEntryId = newId,
        finishedAfter = mapped.isFinished,
        inboxAfter = mapped.inboxState,
        playable = playable,
    )
}

private suspend fun loadOrGetVirtualEntry(
    dao: RocheDao,
    existingId: String,
    rocheFeedId: String,
    overlay: PreviewBatchOverlay,
): PreviewVirtualEntry? =
    overlay.virtualEntries[existingId]
        ?: loadVirtualEntryFromDao(dao, existingId, rocheFeedId, overlay)

private suspend fun loadVirtualEntryFromDao(
    dao: RocheDao,
    existingId: String,
    rocheFeedId: String,
    overlay: PreviewBatchOverlay,
): PreviewVirtualEntry? {
    val snap = loadExistingEpisodeSnapshot(dao, existingId, rocheFeedId) ?: return null
    val guids =
        dao.getIdentifiersForEntry(existingId)
            .filter { it.scheme.equals(SCHEME_FEED_GUID, ignoreCase = true) }
            .mapTo(HashSet()) { it.value }
    return PreviewVirtualEntry(snap = snap, guids = guids).also {
        overlay.virtualEntries[existingId] = it
    }
}

private suspend fun previewExistingVirtualEpisode(
    dao: RocheDao,
    existingId: String,
    rocheFeedId: String,
    mapped: FfiAntennaPodMappedEpisode,
    feedGuidVal: String?,
    nowIso: String,
    playable: Boolean,
    virt: PreviewVirtualEntry,
    overlay: PreviewBatchOverlay,
    acc: AntennaPodReportAccumulator,
): MappedEpisodeLink {
    val snap = virt.snap
    val monotonic = computeMonotonicEpisodeState(snap, mapped, nowIso)
    val nextMeta = backfillEpisodeMetadataJson(snap.entry.metadataJson, mapped)
    val guidChanged = wouldBackfillGuidInPreview(dao, feedGuidVal, virt, overlay)
    val finishedNewly = mapped.isFinished && !snap.isConsumed
    val prunedFromQueue = mapped.isFinished && snap.inAudioQueue
    val episodeChanged =
        hasVirtualEpisodeChange(
            snap = snap,
            mapped = mapped,
            monotonic = monotonic,
            hasMetaBackfill = nextMeta != null,
            guidChanged = guidChanged,
            finishedOrPruned = finishedNewly || prunedFromQueue,
        )
    if (episodeChanged) acc.episodesUpdated++
    if (!snap.hasChapters && mapped.chaptersCount > 0uL) {
        acc.chaptersImported += mapped.chaptersCount.toInt()
    }
    if (finishedNewly) acc.finishedLogged++
    if (finishedNewly || prunedFromQueue) overlay.newlyFinishedIds.add(existingId)
    advanceVirtualEntryState(
        virt = virt,
        existingId = existingId,
        rocheFeedId = rocheFeedId,
        mapped = mapped,
        monotonic = monotonic,
        nextMeta = nextMeta,
        guidChanged = guidChanged,
        feedGuidVal = feedGuidVal,
        nowIso = nowIso,
        overlay = overlay,
    )
    return MappedEpisodeLink(
        rocheEntryId = existingId,
        finishedAfter = virt.snap.isConsumed,
        inboxAfter = monotonic.inboxState,
        playable = playable,
    )
}

private fun hasVirtualEpisodeChange(
    snap: ExistingEpisodeSnapshot,
    mapped: FfiAntennaPodMappedEpisode,
    monotonic: MonotonicEpisodeState,
    hasMetaBackfill: Boolean,
    guidChanged: Boolean,
    finishedOrPruned: Boolean,
): Boolean {
    val stateOrMetaChanged = monotonic.stateChanged || hasMetaBackfill || finishedOrPruned
    val contentOrLinkChanged =
        !snap.linkedToFeed ||
            guidChanged ||
            contentBackfillChanges(snap.content, mapped) ||
            entryFieldsNeedBackfill(snap.entry, mapped)
    return stateOrMetaChanged || contentOrLinkChanged
}

private suspend fun wouldBackfillGuidInPreview(
    dao: RocheDao,
    feedGuidVal: String?,
    virt: PreviewVirtualEntry,
    overlay: PreviewBatchOverlay,
): Boolean {
    if (feedGuidVal == null) return false
    if (feedGuidVal in virt.guids || feedGuidVal in overlay.byGuid) return false
    return dao.getEntryIdByIdentifier(SCHEME_FEED_GUID, feedGuidVal) == null
}

private fun advanceVirtualEntryState(
    virt: PreviewVirtualEntry,
    existingId: String,
    rocheFeedId: String,
    mapped: FfiAntennaPodMappedEpisode,
    monotonic: MonotonicEpisodeState,
    nextMeta: String?,
    guidChanged: Boolean,
    feedGuidVal: String?,
    nowIso: String,
    overlay: PreviewBatchOverlay,
) {
    val prev = virt.snap
    val nextEntry = mergeVirtualEntryMeta(prev.entry, mapped, nextMeta)
    val nextContent = mergeVirtualContent(existingId, prev.content, mapped)
    val nextState =
        EntryStateEntity(
            entryId = existingId,
            inboxState = monotonic.inboxState,
            readAt = monotonic.readAt,
            progress = monotonic.progress,
            interactionUpdatedAt = monotonic.interactionUpdatedAt,
            updatedAt = nowIso,
            isCachedOffline = prev.state?.isCachedOffline ?: false,
        )
    virt.snap =
        prev.copy(
            entry = nextEntry,
            content = nextContent,
            state = nextState,
            isConsumed = prev.isConsumed || mapped.isFinished,
            linkedToFeed = true,
            hasChapters = prev.hasChapters || mapped.chaptersCount > 0uL,
            inAudioQueue = prev.inAudioQueue && !mapped.isFinished,
        )
    overlay.recordMediaKeys(rocheFeedId, existingId, nextContent.audioUrl, nextContent.videoUrl)
    if (guidChanged && feedGuidVal != null) {
        virt.guids.add(feedGuidVal)
        overlay.byGuid[feedGuidVal] = existingId
    }
}

private fun mergeVirtualEntryMeta(
    entry: EntryEntity,
    mapped: FfiAntennaPodMappedEpisode,
    nextMeta: String?,
): EntryEntity =
    entry.copy(
        summary = entry.summary?.takeIf { it.isNotBlank() } ?: mapped.summary,
        thumbnailUrl = entry.thumbnailUrl?.takeIf { it.isNotBlank() } ?: mapped.thumbnailUrl,
        publishedAt =
            entry.publishedAt?.takeIf { it.isNotBlank() }
                ?: mapped.publishedAtMs?.let(::epochMsToUtcIso),
        metadataJson = nextMeta ?: entry.metadataJson,
    )

private fun mergeVirtualContent(
    entryId: String,
    existing: EntryContentEntity?,
    mapped: FfiAntennaPodMappedEpisode,
): EntryContentEntity {
    val base = existing ?: EntryContentEntity(entryId = entryId, contentType = mapped.contentType)
    val mappedDur = mapped.durationSecs?.let(::formatDurationSecondsLabel)
    return base.copy(
        contentHtml = base.contentHtml?.takeIf { it.isNotBlank() } ?: mapped.contentHtml,
        audioUrl = base.audioUrl?.takeIf { it.isNotBlank() } ?: mapped.audioUrl,
        videoUrl = base.videoUrl?.takeIf { it.isNotBlank() } ?: mapped.videoUrl,
        duration = base.duration?.takeIf { it.isNotBlank() } ?: mappedDur,
    )
}

internal fun buildVirtualNewSnapshot(
    entryId: String,
    mapped: FfiAntennaPodMappedEpisode,
    nowIso: String,
): ExistingEpisodeSnapshot {
    val publishedIso = mapped.publishedAtMs?.let(::epochMsToUtcIso)
    val readAtIso =
        mapped.readAtMs?.let(::epochMsToUtcIso) ?: if (mapped.isFinished) nowIso else null
    return ExistingEpisodeSnapshot(
        entry =
            EntryEntity(
                id = entryId,
                kind = ENTRY_KIND_PODCAST_EPISODE,
                title = mapped.title,
                url = mapped.url,
                publishedAt = publishedIso,
                summary = mapped.summary,
                thumbnailUrl = mapped.thumbnailUrl,
                metadataJson = mapped.metadataJson.ifBlank { "{}" },
                createdAt = nowIso,
                updatedAt = nowIso,
            ),
        content =
            EntryContentEntity(
                entryId = entryId,
                contentType = mapped.contentType,
                contentHtml = mapped.contentHtml,
                audioUrl = mapped.audioUrl,
                videoUrl = mapped.videoUrl,
                duration = mapped.durationSecs?.let(::formatDurationSecondsLabel),
            ),
        state =
            EntryStateEntity(
                entryId = entryId,
                inboxState = mapped.inboxState,
                readAt = readAtIso,
                progress = mapped.progress,
                interactionUpdatedAt = mapped.interactionUpdatedAtMs?.let(::epochMsToUtcIso),
                updatedAt = nowIso,
            ),
        isConsumed = mapped.isFinished,
        linkedToFeed = true,
        hasChapters = mapped.chaptersCount > 0uL,
        inAudioQueue = false,
    )
}
