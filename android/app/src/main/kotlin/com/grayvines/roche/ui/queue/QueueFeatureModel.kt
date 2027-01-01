package com.grayvines.roche.ui.queue

import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.core.stripInlineMathDelimiters
import com.grayvines.roche.data.AudioQueueStore
import com.grayvines.roche.data.InboxRepository
import com.grayvines.roche.data.local.AudioQueuePlacement
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.PLAYED_OFFLINE_THRESHOLD
import com.grayvines.roche.playback.PodcastPlaybackOrchestrator
import com.grayvines.roche.playback.PodcastPlayerController
import com.grayvines.roche.ui.shell.SNACKBAR_TITLE_LIMIT
import com.grayvines.roche.ui.shell.UndoActionEvent
import com.grayvines.roche.ui.shell.UndoActionKind

internal class QueueFeatureModel(
    private val inbox: InboxRepository,
    private val audioQueue: AudioQueueStore,
    private val playerController: PodcastPlayerController,
    private val playbackOrchestrator: PodcastPlaybackOrchestrator,
    private val onShowStatusMessage: (String) -> Unit,
    private val onShowUndoAction: (UndoActionEvent) -> Unit,
    private val onRefreshOfflineSizes: () -> Unit,
) {
    suspend fun toggleMembership(entryId: String) {
        val inQueue = entryId in audioQueue.getQueueEntryIds()
        if (inQueue) {
            removeFromQueue(entryId, showBanner = true)
        } else {
            addToQueue(entryId, playNext = false)
        }
    }

    suspend fun addToQueue(entryId: String, playNext: Boolean) {
        val targetEntry = inbox.loadInboxEntry(entryId)
        val ineligible =
            targetEntry == null ||
                !targetEntry.isPlayableAudio ||
                targetEntry.isArchived ||
                targetEntry.isFinished
        if (ineligible) {
            return
        }
        val activeAudioId = playerController.state.value.currentEntryId
        audioQueue.enqueue(
            entryId = entryId,
            placement = if (playNext) AudioQueuePlacement.NEXT else AudioQueuePlacement.END,
            activeEntryId = activeAudioId,
        )
        playbackOrchestrator.syncActivePlayerQueueState(playerController)
        onShowStatusMessage(if (playNext) "Queued to play next" else "Added to Audio Up Next")
    }

    suspend fun removeFromQueue(entryId: String, showBanner: Boolean) {
        val (previousIndex, _) = audioQueue.remove(entryId)
        playbackOrchestrator.syncActivePlayerQueueState(playerController)
        if (showBanner && previousIndex >= 0) {
            val titlePart =
                inbox
                    .loadInboxEntry(entryId)
                    ?.title
                    ?.let(::stripInlineMathDelimiters)
                    ?.take(SNACKBAR_TITLE_LIMIT)
                    ?.let { " · $it" }
                    .orEmpty()
            onShowUndoAction(
                UndoActionEvent(
                    message = "Removed from Audio Up Next$titlePart",
                    kind = UndoActionKind.RestoreQueueItem(entryId, previousIndex),
                )
            )
        } else if (showBanner) {
            onShowStatusMessage("Removed from Audio Up Next")
        }
    }

    suspend fun moveToTop(entryId: String) {
        val beforeIds = audioQueue.getQueueEntryIds()
        val afterIds = audioQueue.enqueue(entryId = entryId, placement = AudioQueuePlacement.TOP)
        playbackOrchestrator.syncActivePlayerQueueState(playerController)
        if (afterIds != beforeIds) {
            onShowStatusMessage("Moved to top of Audio Up Next")
        }
    }

    suspend fun moveToEnd(entryId: String) {
        audioQueue.moveToEnd(entryId)
        playbackOrchestrator.syncActivePlayerQueueState(playerController)
        onShowStatusMessage("Moved to end of Audio Up Next")
    }

    suspend fun reorder(orderedVisibleIds: List<String>) {
        val currentIds = audioQueue.getQueueEntryIds()
        val next = applyVisibleQueueReorder(currentIds, orderedVisibleIds)
        if (next != currentIds) {
            audioQueue.reorder(next)
            playbackOrchestrator.syncActivePlayerQueueState(playerController)
        }
    }

    suspend fun clearQueue() {
        val previousIds = audioQueue.clear()
        playbackOrchestrator.syncActivePlayerQueueState(playerController)
        if (previousIds.isNotEmpty()) {
            val count = previousIds.size
            val noun = if (count == 1) "episode" else "episodes"
            onShowUndoAction(
                UndoActionEvent(
                    message = "Cleared $count $noun from Audio Up Next",
                    kind = UndoActionKind.RestoreAudioQueue(previousIds),
                )
            )
        }
    }

    suspend fun restoreQueueItemAtIndex(entryId: String, previousIndex: Int) {
        audioQueue.restoreItemAtIndex(entryId, previousIndex)
        playbackOrchestrator.syncActivePlayerQueueState(playerController)
    }

    suspend fun restoreAudioQueue(previousEntryIds: List<String>) {
        audioQueue.restoreQueue(previousEntryIds)
        playbackOrchestrator.syncActivePlayerQueueState(playerController)
    }

    suspend fun evictPlayedOffline() {
        val playedEntries =
            inbox.loadOfflineCachedEntries().filter { isPlayedOrReadOfflineEntry(it) }
        val initialActiveId = playerController.state.value.currentEntryId
        val targets = playedEntries.filter { isEvictablePlayedOfflineEntry(it, initialActiveId) }
        var skippedActive = playedEntries.size > targets.size
        if (targets.isEmpty()) {
            onShowStatusMessage(formatEvictEmptyMessage(skippedActive))
            return
        }
        var removedCount = 0
        for (entry in targets) {
            if (
                !isEvictablePlayedOfflineEntry(entry, playerController.state.value.currentEntryId)
            ) {
                skippedActive = true
                continue
            }
            runSuspendCatching { inbox.removeOfflineCache(entry.id) }
                .onSuccess { removedCount += 1 }
        }
        if (removedCount == 0) {
            onShowStatusMessage(formatEvictEmptyMessage(skippedActive))
        } else {
            onRefreshOfflineSizes()
            val noun = if (removedCount == 1) "copy" else "copies"
            val suffix = if (skippedActive) " (kept active episode)" else ""
            onShowStatusMessage("Removed $removedCount played/read offline $noun$suffix")
        }
    }
}

internal fun formatEvictEmptyMessage(skippedActive: Boolean): String =
    if (skippedActive) {
        "Skipped the currently active episode"
    } else {
        "No played or read offline copies to remove"
    }

internal fun applyVisibleQueueReorder(
    currentQueueIds: List<String>,
    orderedVisibleIds: List<String>,
): List<String> {
    val currentSet = currentQueueIds.toHashSet()
    val validReordered = orderedVisibleIds.distinct().filter { it in currentSet }
    if (validReordered.size <= 1) return currentQueueIds
    val reorderedSet = validReordered.toHashSet()
    val iterator = validReordered.iterator()
    return currentQueueIds.map { existingId ->
        if (existingId in reorderedSet && iterator.hasNext()) {
            iterator.next()
        } else {
            existingId
        }
    }
}

internal fun isPlayedOrReadOfflineEntry(entry: InboxEntry): Boolean =
    if (entry.isPlayableAudio) {
        entry.isArchived || entry.isFinished || entry.readProgress >= PLAYED_OFFLINE_THRESHOLD
    } else {
        entry.isArchived || entry.isFinished || entry.isRead
    }

internal fun isEvictablePlayedOfflineEntry(
    entry: InboxEntry,
    activeAudioEntryId: String?,
): Boolean {
    val normalizedActiveId = activeAudioEntryId?.trim()?.takeIf { it.isNotEmpty() }
    return isPlayedOrReadOfflineEntry(entry) &&
        (normalizedActiveId == null || entry.id != normalizedActiveId)
}
