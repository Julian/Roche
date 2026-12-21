package com.grayvines.roche.data

import com.grayvines.roche.core.LocalMutationNotifier
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.updateFeedPodcastSettingsGraph
import com.grayvines.roche.model.NewEpisodesAction
import com.grayvines.roche.model.PodcastFeedSettings
import com.grayvines.roche.model.VolumeBoost

private fun FeedSourceEntity.toPodcastFeedSettings(): PodcastFeedSettings =
    PodcastFeedSettings(
        autoDownloadEpisodes = autoDownloadEpisodes,
        customPlaybackSpeed = customPlaybackSpeed,
        skipIntroSecs = skipIntroSecs,
        skipEndingSecs = skipEndingSecs,
        skipSilence = skipSilence,
        volumeBoost = VolumeBoost.fromWireValueOrNull(volumeBoost),
        newEpisodesAction = NewEpisodesAction.fromWireValue(newEpisodesAction),
        includeFilter = includeFilter,
        excludeFilter = excludeFilter,
        minDurationSecs = minDurationSecs,
    )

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
        val existing = dao.getFeedSourceById(feedId)
        if (existing == null) {
            false
        } else {
            dao.updateFeedPodcastSettingsGraph(
                feedId = feedId,
                settings = transform(existing.toPodcastFeedSettings()),
                markDirty = isSyncablePublicUrl(existing.feedUrl),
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
