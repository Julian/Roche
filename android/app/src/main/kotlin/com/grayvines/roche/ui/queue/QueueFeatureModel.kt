package com.grayvines.roche.ui.queue

import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.InboxRepository
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.playback.PodcastPlaybackOrchestrator
import com.grayvines.roche.playback.PodcastPlayerController
import com.grayvines.roche.ui.shell.SNACKBAR_TITLE_LIMIT
import com.grayvines.roche.ui.shell.UndoActionEvent
import com.grayvines.roche.ui.shell.UndoActionKind
import kotlinx.coroutines.flow.first

@Suppress("LongParameterList")
internal class QueueFeatureModel(
    private val inbox: InboxRepository,
    private val settingsRepository: SettingsRepository,
    private val playerController: PodcastPlayerController,
    private val playbackOrchestrator: PodcastPlaybackOrchestrator,
    private val latestEntries: suspend () -> List<InboxEntry>,
    private val onCloseContextSheet: () -> Unit,
    private val onShowStatusMessage: (String) -> Unit,
    private val onShowUndoAction: (UndoActionEvent) -> Unit,
    private val onRefreshOfflineSizes: () -> Unit,
) {
    suspend fun toggleMembership(entryId: String) {
        val inQueue = entryId in settingsRepository.settings.first().queueItemIds
        if (inQueue) {
            removeFromQueue(entryId, showBanner = true)
        } else {
            addToQueue(entryId, playNext = false)
        }
    }

    suspend fun addToQueue(entryId: String, playNext: Boolean) {
        val targetEntry = latestEntries().firstOrNull { it.id == entryId }
        if (targetEntry == null || !targetEntry.isPlayableAudio) {
            onCloseContextSheet()
            return
        }
        val activeAudioId = playerController.state.value.currentEntryId
        settingsRepository.update { current ->
            val withoutTarget = current.queueItemIds.filterNot { it == entryId }.toMutableList()
            if (playNext) {
                val insertIndex =
                    if (activeAudioId != null && withoutTarget.firstOrNull() == activeAudioId) {
                        1
                    } else {
                        0
                    }
                withoutTarget.add(insertIndex.coerceAtMost(withoutTarget.size), entryId)
            } else {
                withoutTarget.add(entryId)
            }
            current.copy(queueItemIds = withoutTarget)
        }
        playbackOrchestrator.syncActivePlayerQueueState(playerController)
        onCloseContextSheet()
        onShowStatusMessage(if (playNext) "Queued to play next" else "Added to Audio Up Next")
    }

    suspend fun removeFromQueue(entryId: String, showBanner: Boolean) {
        var previousIndex = -1
        settingsRepository.update { current ->
            previousIndex = current.queueItemIds.indexOf(entryId)
            current.copy(queueItemIds = current.queueItemIds.filterNot { it == entryId })
        }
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
        settingsRepository.update { current ->
            val list = current.queueItemIds.toMutableList()
            val idx = list.indexOf(entryId)
            if (idx > 0) {
                val prev = list[idx - 1]
                list[idx - 1] = entryId
                list[idx] = prev
            }
            current.copy(queueItemIds = list)
        }
        playbackOrchestrator.syncActivePlayerQueueState(playerController)
    }

    suspend fun moveToTop(entryId: String) {
        val activeAudioId = playerController.state.value.currentEntryId
        settingsRepository.update { current ->
            val withoutTarget = current.queueItemIds.filterNot { it == entryId }.toMutableList()
            val targetIdx =
                if (activeAudioId != null && withoutTarget.firstOrNull() == activeAudioId) {
                    1
                } else {
                    0
                }
            withoutTarget.add(targetIdx.coerceAtMost(withoutTarget.size), entryId)
            current.copy(queueItemIds = withoutTarget)
        }
        playbackOrchestrator.syncActivePlayerQueueState(playerController)
        onShowStatusMessage("Moved to top of Audio Up Next")
    }

    suspend fun reorder(orderedVisibleIds: List<String>) {
        settingsRepository.update { current ->
            val next = applyVisibleQueueReorder(current.queueItemIds, orderedVisibleIds)
            if (next == current.queueItemIds) current else current.copy(queueItemIds = next)
        }
        playbackOrchestrator.syncActivePlayerQueueState(playerController)
    }

    suspend fun restoreQueueItemAtIndex(entryId: String, previousIndex: Int) {
        settingsRepository.update { current ->
            val next = current.queueItemIds.filterNot { it == entryId }.toMutableList()
            next.add(previousIndex.coerceIn(0, next.size), entryId)
            current.copy(queueItemIds = next)
        }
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
