package com.grayvines.roche.playback

import com.grayvines.roche.model.InboxEntry

internal fun findNextQueuedAudioEntry(
    entries: List<InboxEntry>,
    queueItemIds: List<String>,
    excludeEntryId: String?,
): InboxEntry? {
    if (queueItemIds.isEmpty()) return null
    val entriesById = entries.associateBy { it.id }
    return findNextQueuedAudioEntry(entriesById, queueItemIds, excludeEntryId)
}

internal fun findNextQueuedAudioEntry(
    entriesById: Map<String, InboxEntry>,
    queueItemIds: List<String>,
    excludeEntryId: String?,
): InboxEntry? {
    if (queueItemIds.isEmpty()) return null
    val idx = excludeEntryId?.let { queueItemIds.indexOf(it) } ?: -1
    val orderedIds =
        if (idx >= 0) {
            queueItemIds.drop(idx + 1).asSequence() + queueItemIds.take(idx).asSequence()
        } else {
            queueItemIds.asSequence().filter { it != excludeEntryId }
        }
    return orderedIds
        .mapNotNull { entriesById[it] }
        .firstOrNull { !it.isArchived && !it.isFinished && it.isPlayableAudio }
}

internal fun hasNextQueuedAudio(
    entries: List<InboxEntry>,
    queueItemIds: List<String>,
    excludeEntryId: String?,
): Boolean = findNextQueuedAudioEntry(entries, queueItemIds, excludeEntryId) != null
