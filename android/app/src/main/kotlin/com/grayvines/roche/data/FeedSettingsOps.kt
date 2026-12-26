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
) {
    val dao = database.dao()
    val nodeId = syncManager.currentLocalPeerId()
    val changed = database.inWriteTx {
        val existing = dao.getFeedById(feedId)
        if (existing == null) {
            false
        } else {
            dao.updateFeedPodcastSettingsGraph(
                feedId = feedId,
                settings = transform(existing.toPodcastFeedSettings()),
                markDirty = isSyncablePublicUrl(existing.url),
                nodeId = nodeId,
            )
        }
    }
    if (changed) {
        mutationNotifier.notifyLocalMutation()
    }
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
