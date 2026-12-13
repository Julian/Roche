@file:Suppress("MatchingDeclarationName")

package com.grayvines.roche.data.local

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.ENTRY_KIND_PODCAST_EPISODE
import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.UP_NEXT_SLUG
import com.grayvines.roche.core.UP_NEXT_TITLE
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.isSyncableItemUrl
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.model.CollectionRole

enum class AudioQueuePlacement {
    END,
    NEXT,
    TOP,
}

internal data class AudioQueueMutationResult(
    val changed: Boolean,
    val queueEntryIds: List<String>,
)

internal suspend fun RocheDao.getAudioQueueEntryIds(): List<String> =
    getCollectionMemberships(UP_NEXT_COLLECTION_ID).map { it.entryId }

internal suspend fun RocheDao.ensureUpNextSpecExists() {
    val existingSpec = getCollectionSpecById(UP_NEXT_COLLECTION_ID)
    val existingEntry = getEntryById(UP_NEXT_COLLECTION_ID)
    if (existingSpec != null && existingEntry != null) return
    val seedHlc =
        HlcTimestamp.fromIsoOrEpoch("1970-01-01T00:00:00Z", DEFAULT_LOCAL_HLC_NODE).encode()
    if (existingEntry == null) {
        upsertEntry(buildSeededCollectionEntry(UP_NEXT_COLLECTION_ID, UP_NEXT_TITLE, seedHlc))
    }
    if (existingSpec == null) {
        upsertCollectionSpec(
            CollectionSpecEntity(
                collectionId = UP_NEXT_COLLECTION_ID,
                slug = UP_NEXT_SLUG,
                role = CollectionRole.SYSTEM.wireValue,
            )
        )
        insertEntryIdentifierIgnore(
            EntryIdentifierEntity("slug", UP_NEXT_SLUG, UP_NEXT_COLLECTION_ID)
        )
    }
}

internal suspend fun RocheDao.enqueueAudioEntryInTx(
    entryId: String,
    placement: AudioQueuePlacement = AudioQueuePlacement.END,
    activeEntryId: String? = null,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
): AudioQueueMutationResult {
    val resolvedId = followMergedIdInDao(this, entryId) ?: entryId
    val existingRows = getCollectionMemberships(UP_NEXT_COLLECTION_ID)
    val currentIds = existingRows.map { it.entryId }
    val resolvedActive = activeEntryId?.let { followMergedIdInDao(this, it) ?: it }
    val isSelfActiveNextNoOp =
        placement == AudioQueuePlacement.NEXT &&
            resolvedId in currentIds &&
            resolvedActive == resolvedId
    val skipEnqueue =
        !isEligibleForAudioQueueInTx(resolvedId) ||
            placement == AudioQueuePlacement.END && resolvedId in currentIds ||
            isSelfActiveNextNoOp
    if (skipEnqueue) return AudioQueueMutationResult(changed = false, queueEntryIds = currentIds)
    val targetIds = computeEnqueuedOrder(currentIds, resolvedId, placement, resolvedActive)
    ensureUpNextSpecExists()
    val changed =
        applyAudioQueueOrderInTx(
            existingRows = existingRows,
            targetIds = targetIds,
            clearTombstoneIds = setOf(resolvedId),
            nodeId = nodeId,
        )
    return AudioQueueMutationResult(changed = changed, queueEntryIds = targetIds)
}

internal suspend fun RocheDao.enqueueAudioEntriesInTx(
    entryIds: List<String>,
    placement: AudioQueuePlacement = AudioQueuePlacement.END,
    activeEntryId: String? = null,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
): AudioQueueMutationResult {
    val existingRows = getCollectionMemberships(UP_NEXT_COLLECTION_ID)
    val currentIds = existingRows.map { it.entryId }
    val eligibleIds = resolveLiveAudioEntryIdsInTx(entryIds)
    if (eligibleIds.isEmpty()) {
        return AudioQueueMutationResult(changed = false, queueEntryIds = currentIds)
    }
    val resolvedActive = activeEntryId?.let { followMergedIdInDao(this, it) ?: it }
    val targetIds =
        computeBatchEnqueuedOrder(
            currentIds = currentIds,
            eligibleIds = eligibleIds,
            placement = placement,
            activeEntryId = resolvedActive,
        )
    if (targetIds == currentIds && existingRows.none { it.position == null }) {
        return AudioQueueMutationResult(changed = false, queueEntryIds = currentIds)
    }
    ensureUpNextSpecExists()
    val changed =
        applyAudioQueueOrderInTx(
            existingRows = existingRows,
            targetIds = targetIds,
            clearTombstoneIds = eligibleIds.toSet(),
            nodeId = nodeId,
        )
    return AudioQueueMutationResult(changed = changed, queueEntryIds = targetIds)
}

internal suspend fun RocheDao.reorderAudioQueueInTx(
    orderedEntryIds: List<String>,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
): AudioQueueMutationResult {
    val existingRows = getCollectionMemberships(UP_NEXT_COLLECTION_ID)
    val currentIds = existingRows.map { it.entryId }
    val existingSet = currentIds.toHashSet()
    val resolvedOrder = orderedEntryIds.map { followMergedIdInDao(this, it) ?: it }
    val leading = resolvedOrder.distinct().filter { it in existingSet }
    val leadingSet = leading.toHashSet()
    val targetIds =
        if (currentIds.size <= 1) {
            currentIds
        } else {
            leading + currentIds.filterNot { it in leadingSet }
        }
    val hasNullPositions = existingRows.any { it.position == null }
    val changed =
        if (targetIds != currentIds || hasNullPositions) {
            applyAudioQueueOrderInTx(
                existingRows = existingRows,
                targetIds = targetIds,
                clearTombstoneIds = emptySet(),
                nodeId = nodeId,
            )
        } else {
            false
        }
    return AudioQueueMutationResult(changed = changed, queueEntryIds = targetIds)
}

internal suspend fun RocheDao.removeAudioQueueEntryInTx(
    entryId: String,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
): Pair<Int, List<String>> {
    val resolvedId = followMergedIdInDao(this, entryId) ?: entryId
    val existingRows = getCollectionMemberships(UP_NEXT_COLLECTION_ID)
    val previousIndex = existingRows.indexOfFirst { it.entryId == resolvedId }
    if (previousIndex < 0) return -1 to existingRows.map { it.entryId }
    val entry = getEntryById(resolvedId)
    val isSyncable = entry?.url?.let(::isSyncableItemUrl) != false
    val hlc = PersistedHlcClock.tickInTx(this, nodeId)
    deleteMemberWithTombstoneInTx(
        collectionId = UP_NEXT_COLLECTION_ID,
        entryId = resolvedId,
        nowIso = nowUtcIso(),
        hlc = hlc,
        recordTombstone = isSyncable,
    )
    return previousIndex to existingRows.map { it.entryId }.filterNot { it == resolvedId }
}

internal suspend fun RocheDao.moveAudioQueueEntryToEndInTx(
    entryId: String,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
): AudioQueueMutationResult {
    val resolvedId = followMergedIdInDao(this, entryId) ?: entryId
    val existingRows = getCollectionMemberships(UP_NEXT_COLLECTION_ID)
    val currentIds = existingRows.map { it.entryId }
    if (resolvedId !in currentIds || currentIds.lastOrNull() == resolvedId) {
        return AudioQueueMutationResult(changed = false, queueEntryIds = currentIds)
    }
    val targetIds = currentIds.filterNot { it == resolvedId } + resolvedId
    val changed =
        applyAudioQueueOrderInTx(
            existingRows = existingRows,
            targetIds = targetIds,
            clearTombstoneIds = emptySet(),
            nodeId = nodeId,
        )
    return AudioQueueMutationResult(changed = changed, queueEntryIds = targetIds)
}

internal suspend fun RocheDao.clearAudioQueueInTx(
    nodeId: String = DEFAULT_LOCAL_HLC_NODE
): List<String> {
    val existingRows = getCollectionMemberships(UP_NEXT_COLLECTION_ID)
    if (existingRows.isEmpty()) return emptyList()
    val nowIso = nowUtcIso()
    val removedIds = existingRows.map { it.entryId }
    for (row in existingRows) {
        val entry = getEntryById(row.entryId)
        val isSyncable = entry?.url?.let(::isSyncableItemUrl) != false
        val hlc = PersistedHlcClock.tickInTx(this, nodeId)
        deleteMemberWithTombstoneInTx(
            collectionId = UP_NEXT_COLLECTION_ID,
            entryId = row.entryId,
            nowIso = nowIso,
            hlc = hlc,
            recordTombstone = isSyncable,
        )
    }
    return removedIds
}

internal suspend fun RocheDao.restoreAudioQueueInTx(
    orderedEntryIds: List<String>,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
): AudioQueueMutationResult {
    val existingRows = getCollectionMemberships(UP_NEXT_COLLECTION_ID)
    val currentIds = existingRows.map { it.entryId }
    val validRestored = resolveLiveAudioEntryIdsInTx(orderedEntryIds)
    if (validRestored.isEmpty()) {
        return AudioQueueMutationResult(changed = false, queueEntryIds = currentIds)
    }
    val restoredSet = validRestored.toHashSet()
    val targetIds = validRestored + currentIds.filterNot { it in restoredSet }
    ensureUpNextSpecExists()
    val changed =
        applyAudioQueueOrderInTx(
            existingRows = existingRows,
            targetIds = targetIds,
            clearTombstoneIds = restoredSet,
            nodeId = nodeId,
        )
    return AudioQueueMutationResult(changed = changed, queueEntryIds = targetIds)
}

internal suspend fun RocheDao.restoreAudioQueueItemInTx(
    entryId: String,
    previousIndex: Int,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
): AudioQueueMutationResult {
    val resolvedId = followMergedIdInDao(this, entryId) ?: entryId
    val existingRows = getCollectionMemberships(UP_NEXT_COLLECTION_ID)
    val currentIds = existingRows.map { it.entryId }
    if (!isEligibleForAudioQueueInTx(resolvedId)) {
        return AudioQueueMutationResult(changed = false, queueEntryIds = currentIds)
    }
    val next = currentIds.filterNot { it == resolvedId }.toMutableList()
    next.add(previousIndex.coerceIn(0, next.size), resolvedId)
    ensureUpNextSpecExists()
    val changed =
        applyAudioQueueOrderInTx(
            existingRows = existingRows,
            targetIds = next,
            clearTombstoneIds = setOf(resolvedId),
            nodeId = nodeId,
        )
    return AudioQueueMutationResult(changed = changed, queueEntryIds = next)
}

internal suspend fun RocheDao.mergeLegacyAudioQueueInTx(
    legacyIds: List<String>,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
): AudioQueueMutationResult {
    val existingRows = getCollectionMemberships(UP_NEXT_COLLECTION_ID)
    val currentIds = existingRows.map { it.entryId }
    val currentSet = currentIds.toHashSet()
    val toAppend = resolveLiveAudioEntryIdsInTx(legacyIds).filterNot { it in currentSet }
    if (toAppend.isEmpty()) {
        return AudioQueueMutationResult(changed = false, queueEntryIds = currentIds)
    }
    val targetIds = currentIds + toAppend
    ensureUpNextSpecExists()
    val changed =
        applyAudioQueueOrderInTx(
            existingRows = existingRows,
            targetIds = targetIds,
            clearTombstoneIds = toAppend.toSet(),
            nodeId = nodeId,
        )
    return AudioQueueMutationResult(changed = changed, queueEntryIds = targetIds)
}

internal suspend fun RocheDao.applyAudioQueueOrderInTx(
    existingRows: List<CollectionEntryEntity>,
    targetIds: List<String>,
    clearTombstoneIds: Set<String>,
    nodeId: String,
): Boolean {
    val nowIso = nowUtcIso()
    val existingById = existingRows.associateBy { it.entryId }
    var tombstoneCleared = false
    for (clearId in clearTombstoneIds) {
        val natKey = collectionEntryNaturalKey(UP_NEXT_COLLECTION_ID, clearId)
        if (getTombstone(TOMBSTONE_ENTITY_COLLECTION_ENTRY, natKey) != null) {
            deleteTombstone(TOMBSTONE_ENTITY_COLLECTION_ENTRY, natKey)
            tombstoneCleared = true
        }
    }
    val upserts = ArrayList<CollectionEntryEntity>()
    for ((index, entryId) in targetIds.withIndex()) {
        val desiredPos = (index + 1).toDouble()
        val existing = existingById[entryId]
        if (existing == null || existing.position != desiredPos) {
            val entry = getEntryById(entryId)
            val isSyncable = entry?.url?.let(::isSyncableItemUrl) != false
            val hlc = PersistedHlcClock.tickInTx(this, nodeId)
            upserts.add(
                CollectionEntryEntity(
                    collectionId = UP_NEXT_COLLECTION_ID,
                    entryId = entryId,
                    position = desiredPos,
                    addedAt = existing?.addedAt ?: nowIso,
                    hlc = hlc,
                    isLocalDirty = isSyncable,
                )
            )
        }
    }
    if (upserts.isNotEmpty()) {
        upsertCollectionEntries(upserts)
    }
    return tombstoneCleared || upserts.isNotEmpty()
}

internal suspend fun RocheDao.isEligibleForAudioQueueInTx(resolvedId: String): Boolean {
    val entry = getEntryById(resolvedId)
    val content = getEntryContentById(resolvedId)
    val playable =
        entry != null &&
            entry.mergedIntoId.isNullOrEmpty() &&
            isPlayableAudioContent(entry.kind, content)
    return playable && !isArchivedOrFinishedInTx(resolvedId)
}

private suspend fun RocheDao.isArchivedOrFinishedInTx(entryId: String): Boolean {
    val state = getEntryStateById(entryId)
    val stateArchived =
        state != null &&
            (state.inboxState.equals("dismissed", ignoreCase = true) ||
                state.inboxState.equals("deleted", ignoreCase = true) ||
                state.inboxState.equals("archived", ignoreCase = true) ||
                state.inboxState.equals("none", ignoreCase = true) &&
                    !state.readAt.isNullOrBlank() &&
                    !hasWantQueueMembershipInTx(entryId))
    return stateArchived ||
        getConsumptionLogsForEntry(entryId).any { it.status.equals("consumed", ignoreCase = true) }
}

private suspend fun RocheDao.hasWantQueueMembershipInTx(entryId: String): Boolean {
    val specsById = getAllCollectionSpecs().associateBy { it.collectionId }
    return getCollectionEntriesForEntry(entryId).any { mem ->
        mem.collectionId == WANT_TO_READ_COLLECTION_ID ||
            specsById[mem.collectionId]
                ?.role
                .equals(CollectionRole.WANT.wireValue, ignoreCase = true)
    }
}

private suspend fun RocheDao.resolveLiveAudioEntryIdsInTx(rawIds: List<String>): List<String> {
    val resolved = LinkedHashSet<String>(rawIds.size)
    for (rawId in rawIds) {
        val canonicalId = followMergedIdInDao(this, rawId) ?: rawId
        if (isEligibleForAudioQueueInTx(canonicalId)) {
            resolved.add(canonicalId)
        }
    }
    return resolved.toList()
}

internal fun isPlayableAudioContent(entryKind: String, content: EntryContentEntity?): Boolean =
    content != null &&
        (content.contentType.equals("audio", ignoreCase = true) ||
            !content.audioUrl.isNullOrBlank() ||
            entryKind.equals(ENTRY_KIND_PODCAST_EPISODE, ignoreCase = true) &&
                !content.videoUrl.isNullOrBlank())

private fun computeBatchEnqueuedOrder(
    currentIds: List<String>,
    eligibleIds: List<String>,
    placement: AudioQueuePlacement,
    activeEntryId: String?,
): List<String> {
    val eligibleSet = eligibleIds.toHashSet()
    val currentSet = currentIds.toHashSet()
    return when (placement) {
        AudioQueuePlacement.END -> currentIds + eligibleIds.filterNot { it in currentSet }
        AudioQueuePlacement.TOP -> eligibleIds + currentIds.filterNot { it in eligibleSet }
        AudioQueuePlacement.NEXT ->
            computeBatchNextOrder(currentIds, eligibleIds, eligibleSet, currentSet, activeEntryId)
    }
}

private fun computeBatchNextOrder(
    currentIds: List<String>,
    eligibleIds: List<String>,
    eligibleSet: Set<String>,
    currentSet: Set<String>,
    activeEntryId: String?,
): List<String> {
    if (eligibleIds.size == 1 && eligibleIds[0] == activeEntryId && activeEntryId in currentSet) {
        return currentIds
    }
    val withoutBatch = currentIds.filterNot { it in eligibleSet }.toMutableList()
    val activeIdx = if (activeEntryId != null) withoutBatch.indexOf(activeEntryId) else -1
    val insertIdx = if (activeIdx >= 0) activeIdx + 1 else 0
    withoutBatch.addAll(insertIdx.coerceAtMost(withoutBatch.size), eligibleIds)
    return withoutBatch
}

private fun computeEnqueuedOrder(
    currentIds: List<String>,
    targetId: String,
    placement: AudioQueuePlacement,
    activeEntryId: String?,
): List<String> {
    val withoutTarget = currentIds.filterNot { it == targetId }.toMutableList()
    when (placement) {
        AudioQueuePlacement.END -> {
            withoutTarget.add(targetId)
        }
        AudioQueuePlacement.TOP -> {
            withoutTarget.add(0, targetId)
        }
        AudioQueuePlacement.NEXT -> {
            val activeIdx = if (activeEntryId != null) withoutTarget.indexOf(activeEntryId) else -1
            val insertIdx = if (activeIdx >= 0) activeIdx + 1 else 0
            withoutTarget.add(insertIdx.coerceAtMost(withoutTarget.size), targetId)
        }
    }
    return withoutTarget
}
