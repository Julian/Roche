package com.grayvines.roche.data.feeds

import com.grayvines.roche.core.matchesPodcastEpisodeFilter
import com.grayvines.roche.core.parseDurationToSecondsLong
import com.grayvines.roche.data.local.AudioQueuePlacement
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.enqueueAudioEntriesInTx
import com.grayvines.roche.model.NewEpisodesAction
import com.grayvines.roche.model.PodcastFeedSettings
import com.grayvines.roche.model.VolumeBoost

internal const val MAX_AUTO_QUEUE_PER_POLL = 25

internal fun FeedRow.toPodcastFeedSettings(): PodcastFeedSettings =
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

internal fun shouldSkipPodcastCandidate(
    feed: FeedRow,
    candidate: ParsedFeedCandidateItem,
): Boolean {
    if (!feed.feedType.equals(FEED_TYPE_PODCAST, ignoreCase = true)) return false
    val durationSecs = parseDurationToSecondsLong(candidate.duration)
    return !matchesPodcastEpisodeFilter(
        settings = feed.toPodcastFeedSettings(),
        title = candidate.title,
        durationSecs = durationSecs,
    )
}

internal fun isPlayableNewPodcastRow(feed: FeedRow, item: InboxItemRow): Boolean =
    feed.feedType.equals(FEED_TYPE_PODCAST, ignoreCase = true) &&
        (!item.audioUrl.isNullOrBlank() || !item.videoUrl.isNullOrBlank())

internal suspend fun applyNewPodcastActionInTx(
    dao: RocheDao,
    feed: FeedRow,
    newlyInsertedPodcastItems: List<InboxItemRow>,
    isFirstPoll: Boolean,
    nodeId: String,
): Boolean {
    if (isFirstPoll || !feed.feedType.equals(FEED_TYPE_PODCAST, ignoreCase = true)) return false
    val action = NewEpisodesAction.fromWireValue(feed.newEpisodesAction)
    if (action == NewEpisodesAction.INBOX || newlyInsertedPodcastItems.isEmpty()) return false
    val newestCapped =
        newlyInsertedPodcastItems
            .sortedWith(
                compareByDescending<InboxItemRow> { it.publishedAt ?: it.createdAt }
                    .thenByDescending { it.createdAt }
                    .thenByDescending { it.id }
            )
            .take(MAX_AUTO_QUEUE_PER_POLL)
    val chronological =
        newestCapped.sortedWith(
            compareBy<InboxItemRow> { it.publishedAt ?: it.createdAt }
                .thenBy { it.createdAt }
                .thenBy { it.id }
        )
    val placement =
        when (action) {
            NewEpisodesAction.QUEUE_TOP -> AudioQueuePlacement.TOP
            NewEpisodesAction.QUEUE_BOTTOM -> AudioQueuePlacement.END
            NewEpisodesAction.INBOX -> return false
        }
    return dao.enqueueAudioEntriesInTx(
            entryIds = chronological.map { it.id },
            placement = placement,
            nodeId = nodeId,
        )
        .changed
}
