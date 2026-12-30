package com.grayvines.roche.data

import com.grayvines.roche.core.LocalMutationNotifier
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.feeds.toPodcastFeedSettings
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.updateFeedPodcastSettingsGraph
import com.grayvines.roche.model.PodcastFeedSettings

internal suspend fun updatePodcastFeedSettingsField(
    database: RocheDatabase,
    syncManager: SyncManager,
    mutationNotifier: LocalMutationNotifier,
    feedId: String,
    transform: (PodcastFeedSettings) -> PodcastFeedSettings,
): Result<PodcastFeedSettings> = runSuspendCatching {
    val dao = database.dao()
    val nodeId = syncManager.currentLocalPeerId()
    val (updated, changed) =
        database.inWriteTx {
            val existing = dao.getFeedById(feedId) ?: missingFeedError(feedId)
            val next = transform(existing.toPodcastFeedSettings())
            val didChange =
                dao.updateFeedPodcastSettingsGraph(
                    feedId = feedId,
                    settings = next,
                    markDirty = isSyncablePublicUrl(existing.url),
                    nodeId = nodeId,
                )
            next to didChange
        }
    if (changed) {
        mutationNotifier.notifyLocalMutation()
    }
    updated
}

internal suspend fun updateFeedFlagPref(
    database: RocheDatabase,
    syncManager: SyncManager,
    mutationNotifier: LocalMutationNotifier,
    feedId: String,
    value: Boolean,
    applyInTx: suspend (RocheDao, Boolean, String) -> Boolean,
): Result<Boolean> = runSuspendCatching {
    val dao = database.dao()
    val nodeId = syncManager.currentLocalPeerId()
    val changed = database.inWriteTx {
        val existing = dao.getFeedById(feedId) ?: missingFeedError(feedId)
        applyInTx(dao, isSyncablePublicUrl(existing.url), nodeId)
    }
    if (changed) {
        mutationNotifier.notifyLocalMutation()
    }
    value
}
