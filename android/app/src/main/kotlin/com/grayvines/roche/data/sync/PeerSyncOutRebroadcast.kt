package com.grayvines.roche.data.sync

import com.grayvines.roche.core.compareHlc
import com.grayvines.roche.data.local.RebroadcastCueEntity
import com.grayvines.roche.data.local.RebroadcastLinkEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.remote.SyncRebroadcastCueDto
import com.grayvines.roche.data.remote.SyncRebroadcastLinkDto

private const val MAX_SYNC_REBROADCAST_LINKS = 8_000
private const val MAX_SYNC_REBROADCAST_CUES = 4_000
private const val COMPOSITE_KEY_SEP = '\u001F'
internal const val REBROADCAST_LINK_JSON_EST_BYTES = 256
internal const val REBROADCAST_CUE_JSON_EST_BYTES = 224

internal fun estimateRebroadcastLinkWireBytes(
    reasonsJson: String,
    updateReasonsJson: String,
    escapeFactor: Long,
): Long =
    REBROADCAST_LINK_JSON_EST_BYTES.toLong() +
        (reasonsJson.length.toLong() + updateReasonsJson.length.toLong()) * escapeFactor

internal fun estimateRebroadcastCueWireBytes(
    cuesJson: String,
    updateReasonsJson: String,
    originalAirHint: String?,
    escapeFactor: Long,
): Long =
    REBROADCAST_CUE_JSON_EST_BYTES.toLong() +
        (cuesJson.length.toLong() +
            updateReasonsJson.length.toLong() +
            (originalAirHint?.length ?: 0).toLong()) * escapeFactor

internal fun collectRebroadcastRefIds(
    rebroadcastLinks: List<RebroadcastLinkEntity>,
    rebroadcastCues: List<RebroadcastCueEntity>,
): Set<String> = buildSet {
    for (link in rebroadcastLinks) {
        add(link.originalEntryId)
        add(link.rebroadcastEntryId)
    }
    for (cue in rebroadcastCues) {
        add(cue.entryId)
    }
}

internal data class RebroadcastLinkSliceSelection(
    val sent: List<RebroadcastLinkEntity> = emptyList(),
    val deferredKeys: Set<Pair<String, String>> = emptySet(),
    val skippedDirtyHlcByKey: Map<Pair<String, String>, String> = emptyMap(),
)

internal data class RebroadcastCueSliceSelection(
    val sent: List<RebroadcastCueEntity> = emptyList(),
    val deferredIds: Set<String> = emptySet(),
    val skippedDirtyHlcById: Map<String, String> = emptyMap(),
)

internal data class FilteredRebroadcastSlices(
    val rebroadcastLinks: List<RebroadcastLinkEntity> = emptyList(),
    val rebroadcastCues: List<RebroadcastCueEntity> = emptyList(),
    val deferredRebroadcastLinkKeys: Set<Pair<String, String>> = emptySet(),
    val deferredRebroadcastCueIds: Set<String> = emptySet(),
)

internal data class LoadedInitialRebroadcasts(
    val rebroadcastLinks: List<RebroadcastLinkEntity>,
    val rebroadcastCues: List<RebroadcastCueEntity>,
    val overflow: UnloadedInitialOverflow,
)

internal suspend fun loadInitialRebroadcastsForSnapshot(
    dao: RocheDao,
    loadedEntryIds: Set<String>,
    baseOverflow: UnloadedInitialOverflow,
): LoadedInitialRebroadcasts {
    val allLinks = dao.getAllRebroadcastLinks()
    val loadedLinks = ArrayList<RebroadcastLinkEntity>(allLinks.size)
    val deferredLinkKeys = LinkedHashSet<Pair<String, String>>()
    for (link in allLinks) {
        val oLoaded = link.originalEntryId in loadedEntryIds
        val rLoaded = link.rebroadcastEntryId in loadedEntryIds
        if (oLoaded && rLoaded) {
            loadedLinks.add(link)
        } else {
            val oSyncable = oLoaded || link.originalEntryId in baseOverflow.entryIds
            val rSyncable = rLoaded || link.rebroadcastEntryId in baseOverflow.entryIds
            if (oSyncable && rSyncable) {
                deferredLinkKeys.add(link.originalEntryId to link.rebroadcastEntryId)
            }
        }
    }

    val allCues = dao.getAllRebroadcastCues()
    val loadedCues = ArrayList<RebroadcastCueEntity>(allCues.size)
    val deferredCueIds = LinkedHashSet<String>()
    for (cue in allCues) {
        if (cue.entryId in loadedEntryIds) {
            loadedCues.add(cue)
        } else if (cue.entryId in baseOverflow.entryIds) {
            deferredCueIds.add(cue.entryId)
        }
    }

    return LoadedInitialRebroadcasts(
        rebroadcastLinks = loadedLinks,
        rebroadcastCues = loadedCues,
        overflow =
            baseOverflow.copy(
                rebroadcastLinkKeys = deferredLinkKeys,
                rebroadcastCueIds = deferredCueIds,
            ),
    )
}

internal fun selectOutgoingRebroadcastLinks(
    links: List<RebroadcastLinkEntity>,
    excludedEntryIds: Set<String>,
    isInitial: Boolean,
): RebroadcastLinkSliceSelection {
    val eligible = ArrayList<RebroadcastLinkEntity>()
    val skippedDirty = LinkedHashMap<Pair<String, String>, String>()
    for (link in links) {
        val key = link.originalEntryId to link.rebroadcastEntryId
        if (
            link.originalEntryId in excludedEntryIds || link.rebroadcastEntryId in excludedEntryIds
        ) {
            if (link.isLocalDirty) skippedDirty[key] = link.hlc
        } else if (isInitial || link.isLocalDirty) {
            eligible.add(link)
        }
    }
    val sorted =
        eligible.sortedWith(
            compareByDescending<RebroadcastLinkEntity> { it.isLocalDirty }
                .thenComparator { a, b -> compareHlc(a.hlc, b.hlc) }
        )
    val sent = sorted.take(MAX_SYNC_REBROADCAST_LINKS)
    val deferred =
        sorted.drop(MAX_SYNC_REBROADCAST_LINKS).mapTo(LinkedHashSet()) {
            it.originalEntryId to it.rebroadcastEntryId
        }
    return RebroadcastLinkSliceSelection(sent, deferred, skippedDirty)
}

internal fun selectOutgoingRebroadcastCues(
    cues: List<RebroadcastCueEntity>,
    excludedEntryIds: Set<String>,
    isInitial: Boolean,
): RebroadcastCueSliceSelection {
    val eligible = ArrayList<RebroadcastCueEntity>()
    val skippedDirty = LinkedHashMap<String, String>()
    for (cue in cues) {
        if (cue.entryId in excludedEntryIds) {
            if (cue.isLocalDirty) skippedDirty[cue.entryId] = cue.hlc
        } else if (isInitial || cue.isLocalDirty) {
            eligible.add(cue)
        }
    }
    val sorted =
        eligible.sortedWith(
            compareByDescending<RebroadcastCueEntity> { it.isLocalDirty }
                .thenComparator { a, b -> compareHlc(a.hlc, b.hlc) }
        )
    val sent = sorted.take(MAX_SYNC_REBROADCAST_CUES)
    val deferred = sorted.drop(MAX_SYNC_REBROADCAST_CUES).mapTo(LinkedHashSet()) { it.entryId }
    return RebroadcastCueSliceSelection(sent, deferred, skippedDirty)
}

internal fun filterRebroadcastsByOverflow(
    rebroadcastLinks: List<RebroadcastLinkEntity>,
    rebroadcastCues: List<RebroadcastCueEntity>,
    nonQuarantineOverflowIds: Set<String>,
    quarantineOverflowIds: Set<String>,
): FilteredRebroadcastSlices {
    if (nonQuarantineOverflowIds.isEmpty() && quarantineOverflowIds.isEmpty()) {
        return FilteredRebroadcastSlices(
            rebroadcastLinks = rebroadcastLinks,
            rebroadcastCues = rebroadcastCues,
        )
    }
    val (keptLinks, deferredLinkKeys) =
        partitionRebroadcastLinksByOverflow(
            rebroadcastLinks,
            nonQuarantineOverflowIds,
            quarantineOverflowIds,
        )
    val (keptCues, deferredCueIds) =
        partitionRebroadcastCuesByOverflow(
            rebroadcastCues,
            nonQuarantineOverflowIds,
            quarantineOverflowIds,
        )
    return FilteredRebroadcastSlices(
        rebroadcastLinks = keptLinks,
        rebroadcastCues = keptCues,
        deferredRebroadcastLinkKeys = deferredLinkKeys,
        deferredRebroadcastCueIds = deferredCueIds,
    )
}

private fun partitionRebroadcastLinksByOverflow(
    rebroadcastLinks: List<RebroadcastLinkEntity>,
    nonQuarantineOverflowIds: Set<String>,
    quarantineOverflowIds: Set<String>,
): Pair<List<RebroadcastLinkEntity>, Set<Pair<String, String>>> {
    val kept = ArrayList<RebroadcastLinkEntity>(rebroadcastLinks.size)
    val deferred = LinkedHashSet<Pair<String, String>>()
    for (link in rebroadcastLinks) {
        val o = link.originalEntryId
        val r = link.rebroadcastEntryId
        val blockedByQ = o in quarantineOverflowIds || r in quarantineOverflowIds
        val blockedByOv = o in nonQuarantineOverflowIds || r in nonQuarantineOverflowIds
        if (!blockedByQ && !blockedByOv) {
            kept.add(link)
        } else if (blockedByOv && !blockedByQ) {
            deferred.add(o to r)
        }
    }
    return kept to deferred
}

private fun partitionRebroadcastCuesByOverflow(
    rebroadcastCues: List<RebroadcastCueEntity>,
    nonQuarantineOverflowIds: Set<String>,
    quarantineOverflowIds: Set<String>,
): Pair<List<RebroadcastCueEntity>, Set<String>> {
    val kept = ArrayList<RebroadcastCueEntity>(rebroadcastCues.size)
    val deferred = LinkedHashSet<String>()
    for (cue in rebroadcastCues) {
        val blockedByQ = cue.entryId in quarantineOverflowIds
        val blockedByOv = cue.entryId in nonQuarantineOverflowIds
        if (!blockedByQ && !blockedByOv) {
            kept.add(cue)
        } else if (blockedByOv && !blockedByQ) {
            deferred.add(cue.entryId)
        }
    }
    return kept to deferred
}

internal fun toWireRebroadcastLinkDtos(
    rows: List<RebroadcastLinkEntity>
): List<SyncRebroadcastLinkDto> = rows.map {
    SyncRebroadcastLinkDto(
        originalEntryId = it.originalEntryId,
        rebroadcastEntryId = it.rebroadcastEntryId,
        status = it.status,
        origin = it.origin,
        confidence = it.confidence,
        matchTier = it.matchTier,
        reasonsJson = it.reasonsJson,
        hasUpdates = it.hasUpdates,
        updateReasonsJson = it.updateReasonsJson,
        createdAt = it.createdAt,
        updatedAt = it.updatedAt,
        hlc = it.hlc,
    )
}

internal fun toWireRebroadcastCueDtos(
    rows: List<RebroadcastCueEntity>
): List<SyncRebroadcastCueDto> = rows.map {
    SyncRebroadcastCueDto(
        entryId = it.entryId,
        status = it.status,
        cuesJson = it.cuesJson,
        hasUpdates = it.hasUpdates,
        updateReasonsJson = it.updateReasonsJson,
        originalAirHint = it.originalAirHint,
        createdAt = it.createdAt,
        updatedAt = it.updatedAt,
        hlc = it.hlc,
    )
}

internal suspend fun batchClearRebroadcastLinksDirty(
    dao: RocheDao,
    expectedHlcByKey: Map<Pair<String, String>, String>,
) {
    if (expectedHlcByKey.isEmpty()) return
    val keys =
        expectedHlcByKey.entries.map { (pair, hlc) ->
            "${pair.first}$COMPOSITE_KEY_SEP${pair.second}$COMPOSITE_KEY_SEP$hlc"
        }
    for (chunk in keys.chunked(SYNC_BIND_CHUNK_SIZE)) {
        dao.markRebroadcastLinksCleanByCompositeKeys(chunk)
    }
}

internal suspend fun batchClearRebroadcastCuesDirty(
    dao: RocheDao,
    expectedHlcById: Map<String, String>,
) {
    if (expectedHlcById.isEmpty()) return
    val keys = expectedHlcById.entries.map { (id, hlc) -> "$id$COMPOSITE_KEY_SEP$hlc" }
    for (chunk in keys.chunked(SYNC_BIND_CHUNK_SIZE)) {
        dao.markRebroadcastCuesCleanByCompositeKeys(chunk)
    }
}

internal suspend fun markDeferredRebroadcastsDirty(
    dao: RocheDao,
    deferredLinkKeys: Set<Pair<String, String>>,
    deferredCueIds: Set<String>,
) {
    if (deferredLinkKeys.isNotEmpty()) {
        val pairKeys = deferredLinkKeys.map { (o, r) -> "$o$COMPOSITE_KEY_SEP$r" }
        for (chunk in pairKeys.chunked(SYNC_BIND_CHUNK_SIZE)) {
            dao.markRebroadcastLinksDirtyByPairKeys(chunk)
        }
    }
    if (deferredCueIds.isNotEmpty()) {
        for (chunk in deferredCueIds.chunked(SYNC_BIND_CHUNK_SIZE)) {
            dao.markRebroadcastCuesDirtyByEntryIds(chunk)
        }
    }
}
