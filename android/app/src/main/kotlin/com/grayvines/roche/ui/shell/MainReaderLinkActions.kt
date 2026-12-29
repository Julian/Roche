package com.grayvines.roche.ui.shell

import com.grayvines.roche.core.FoundInSource
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.feeds.normalizeUserSubmittedUrl

private const val LABEL_QUEUE = "Queue"
private const val LABEL_VIDEO_QUEUE = "Video Queue"

private fun addedToQueueMessage(label: String): String = "Added to $label"

internal fun handleCloseReaderSideEffectsForHost(host: MainViewModel) {
    syncReaderFeatureWithBackStackForHost(host)
}

internal fun syncReaderFeatureWithBackStackForHost(host: MainViewModel) {
    host.cancelReaderOpenJob()
    val revealedReaderId = host.navController.current().selectedReaderEntryId
    if (revealedReaderId != null) {
        if (host.readerFeature.state.value.selectedReaderEntryId != revealedReaderId) {
            host.readerFeature.openReader(revealedReaderId)
        }
        host.readerFeature.hydrateEntryIfNeeded(revealedReaderId)
    } else {
        host.readerFeature.closeReader()
    }
}

internal suspend fun performQueueReaderLink(
    host: MainViewModel,
    action: MainAction.QueueReaderLink,
) {
    runSuspendCatching {
        val existingId = action.existingEntryId?.trim()?.takeIf { it.isNotEmpty() }
        if (existingId != null) {
            queueExistingReaderLink(host, existingId, action.foundIn)
        } else {
            queueNewReaderLink(host, action.url, action.foundIn)
        }
    }
        .onFailure { err ->
            host.showStatusMessage("Could not add to Queue (${err.message ?: "error"})")
        }
}

private suspend fun queueExistingReaderLink(
    host: MainViewModel,
    existingId: String,
    foundIn: FoundInSource?,
) {
    val result =
        host.repository.feeds.attachFoundInProvenance(
            entryId = existingId,
            foundIn = foundIn,
            addToQueue = true,
        )
    if (result == null) {
        host.showStatusMessage("Could not add to Queue")
        return
    }
    val collectionId = result.queueCollectionId ?: WANT_TO_READ_COLLECTION_ID
    val label = resolveQueueToastLabel(collectionId, result.queueTitle)
    if (result.addedToQueue) {
        host.showUndoAction(
            UndoActionEvent(
                message = addedToQueueMessage(label),
                kind =
                    UndoActionKind.UndoQueueInlineLink(
                        entryId = result.entryId,
                        collectionId = collectionId,
                        queueTitle = label,
                        wasNewlyInserted = false,
                    ),
            )
        )
    } else if (result.provenanceUpdated) {
        host.showStatusMessage("Noted source in $label")
    } else {
        host.showStatusMessage("Already in $label")
    }
}

private suspend fun queueNewReaderLink(
    host: MainViewModel,
    rawUrl: String,
    foundIn: FoundInSource?,
) {
    val cleanUrl = normalizeUserSubmittedUrl(rawUrl, rewriteYoutubeFeedUrls = false)
    if (cleanUrl.isBlank()) {
        host.showStatusMessage("Could not add invalid link")
        return
    }
    val saved =
        host.repository.feeds.addUrlToWantToRead(
            inputUrl = cleanUrl,
            titleOverride = null,
            tagCsv = "",
            foundIn = foundIn,
        )
    val collectionId = saved.queueCollectionId ?: WANT_TO_READ_COLLECTION_ID
    val label = resolveQueueToastLabel(collectionId, saved.queueTitle)
    val savedId = saved.entryId
    if (savedId != null) {
        host.showUndoAction(
            UndoActionEvent(
                message = addedToQueueMessage(label),
                kind =
                    UndoActionKind.UndoQueueInlineLink(
                        entryId = savedId,
                        collectionId = collectionId,
                        queueTitle = label,
                        wasNewlyInserted = saved.wasNewlyInserted,
                    ),
            )
        )
    } else {
        host.showStatusMessage(addedToQueueMessage(label))
    }
}

internal suspend fun performAttachReaderLinkProvenance(
    host: MainViewModel,
    action: MainAction.AttachReaderLinkProvenance,
) {
    runSuspendCatching {
        host.repository.feeds.attachFoundInProvenance(
            entryId = action.entryId,
            foundIn = action.foundIn,
            addToQueue = false,
        )
    }
        .onSuccess { result ->
            val msg =
                if (result?.provenanceUpdated == true) {
                    "Noted \"Found in\" source"
                } else {
                    "Source already noted"
                }
            host.showStatusMessage(msg)
        }
        .onFailure { err ->
            host.showStatusMessage("Could not save source (${err.message ?: "error"})")
        }
}

internal suspend fun executeUndoQueueInlineLink(
    host: MainViewModel,
    kind: UndoActionKind.UndoQueueInlineLink,
) {
    val undone =
        host.repository.feeds.undoInlineLinkQueue(
            entryId = kind.entryId,
            collectionId = kind.collectionId,
            wasNewlyInserted = kind.wasNewlyInserted,
        )
    if (undone) {
        if (kind.wasNewlyInserted && !host.repository.inbox.isLiveReaderEntry(kind.entryId)) {
            host.cleanupRemovedEntries(
                removedIds = setOf(kind.entryId),
                evictFromRecentCache = true,
                closeCatalogDetail = true,
            )
        }
        host.showStatusMessage("Removed from ${kind.queueTitle}")
    }
}

internal fun resolveQueueToastLabel(collectionId: String, rawQueueTitle: String?): String =
    if (
        collectionId != WANT_TO_READ_COLLECTION_ID &&
            rawQueueTitle?.contains("video", ignoreCase = true) == true
    ) {
        LABEL_VIDEO_QUEUE
    } else {
        LABEL_QUEUE
    }
