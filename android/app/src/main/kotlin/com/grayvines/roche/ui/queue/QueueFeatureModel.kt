package com.grayvines.roche.ui.queue

import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.AudioQueueStore
import com.grayvines.roche.data.InboxRepository
import com.grayvines.roche.data.local.AudioQueuePlacement
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.playback.PodcastPlaybackOrchestrator
import com.grayvines.roche.playback.PodcastPlayerController
import com.grayvines.roche.ui.shell.SNACKBAR_TITLE_LIMIT
import com.grayvines.roche.ui.shell.UndoActionEvent
import com.grayvines.roche.ui.shell.UndoActionKind

@Suppress("LongParameterList")
internal class QueueFeatureModel(
    private val inbox: InboxRepository,
    private val audioQueue: AudioQueueStore,
    private val playerController: PodcastPlayerController,
    private val playbackOrchestrator: PodcastPlaybackOrchestrator,
    private val latestEntries: suspend () -> List<InboxEntry>,
    private val onCloseContextSheet: () -> Unit,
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
        val targetEntry = latestEntries().firstOrNull { it.id == entryId }
        val ineligible =
            targetEntry == null ||
                !targetEntry.isPlayableAudio ||
                targetEntry.isArchived ||
                targetEntry.isFinished
        if (ineligible) {
            onCloseContextSheet()
            return
        }
        val activeAudioId = playerController.state.value.currentEntryId
        audioQueue.enqueue(
            entryId = entryId,
            placement = if (playNext) AudioQueuePlacement.NEXT else AudioQueuePlacement.END,
            activeEntryId = activeAudioId,
        )
        playbackOrchestrator.syncActivePlayerQueueState(playerController)
        onCloseContextSheet()
        onShowStatusMessage(if (playNext) "Queued to play next" else "Added to Audio Up Next")
    }

    suspend fun removeFromQueue(entryId: String, showBanner: Boolean) {
        val (previousIndex, _) = audioQueue.remove(entryId)
        playbackOrchestrator.syncActivePlayerQueueState(playerController)
        onCloseContextSheet()
        if (showBanner && previousIndex >= 0) {
            val titlePart =
                latestEntries()
                    .firstOrNull { it.id == entryId }
                    ?.title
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

    suspend fun moveUp(entryId: String) {
        val currentIds = audioQueue.getQueueEntryIds()
        val idx = currentIds.indexOf(entryId)
        if (idx > 0) {
            val reordered = currentIds.toMutableList()
            val prev = reordered[idx - 1]
            reordered[idx - 1] = entryId
            reordered[idx] = prev
            audioQueue.reorder(reordered)
            playbackOrchestrator.syncActivePlayerQueueState(playerController)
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
        val targets =
            latestEntries().filter { it.isCachedOffline && isPlayedOrReadOfflineEntry(it) }
        if (targets.isEmpty()) {
            onShowStatusMessage("No played or read offline copies to remove")
            return
        }
        var removedCount = 0
        for (entry in targets) {
            runSuspendCatching { inbox.removeOfflineCache(entry.id) }
                .onSuccess { removedCount += 1 }
        }
        onRefreshOfflineSizes()
        val noun = if (removedCount == 1) "copy" else "copies"
        onShowStatusMessage("Removed $removedCount played/read offline $noun")
    }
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
    entry.isArchived ||
        entry.isRead ||
        entry.isPlayableAudio && entry.readProgress >= PLAYED_OFFLINE_THRESHOLD

private const val PLAYED_OFFLINE_THRESHOLD = 0.90
