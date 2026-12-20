package com.grayvines.roche.data

import com.grayvines.roche.data.local.RepositoryStampRow

internal data class ShellStamp(
    val entriesStamp: Long,
    val statesStamp: Long,
    val membersStamp: Long,
    val feedsStamp: Long,
    val logsStamp: Long,
)

internal data class HomeStamp(
    val entriesStamp: Long,
    val statesStamp: Long,
    val contentsStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val generatorsStamp: Long,
    val feedsStamp: Long,
    val logsStamp: Long,
    val identsStamp: Long,
)

internal data class FeedsStamp(
    val entriesStamp: Long,
    val statesStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val feedsStamp: Long,
    val logsStamp: Long,
)

internal data class QueueStamp(
    val entriesStamp: Long,
    val statesStamp: Long,
    val contentsStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val logsStamp: Long,
    val feedsStamp: Long,
)

internal data class StarredStamp(
    val entriesStamp: Long,
    val statesStamp: Long,
    val contentsStamp: Long,
    val membersStamp: Long,
    val logsStamp: Long,
    val feedsStamp: Long,
    val identsStamp: Long,
)

internal data class OfflineStamp(
    val entriesStamp: Long,
    val statesStamp: Long,
    val contentsStamp: Long,
    val membersStamp: Long,
    val feedsStamp: Long,
    val logsStamp: Long,
)

internal data class ReaderStamp(
    val entriesStamp: Long,
    val statesStamp: Long,
    val contentsStamp: Long,
    val membersStamp: Long,
    val feedsStamp: Long,
    val logsStamp: Long,
    val identsStamp: Long,
    val boardsStamp: Long,
    val boardItemsStamp: Long,
)

internal data class PlaybackStamp(
    val entriesStamp: Long,
    val statesStamp: Long,
    val contentsStamp: Long,
    val membersStamp: Long,
    val feedsStamp: Long,
    val logsStamp: Long,
)

internal fun RepositoryStampRow.toShellStamp(): ShellStamp =
    ShellStamp(entriesStamp, statesStamp, membersStamp, feedsStamp, logsStamp)

internal fun RepositoryStampRow.toHomeStamp(): HomeStamp =
    HomeStamp(
        entriesStamp = entriesStamp,
        statesStamp = statesStamp,
        contentsStamp = contentsStamp,
        specsStamp = specsStamp,
        membersStamp = membersStamp,
        generatorsStamp = generatorsStamp,
        feedsStamp = feedsStamp,
        logsStamp = logsStamp,
        identsStamp = identsStamp,
    )

internal fun RepositoryStampRow.toFeedsStamp(): FeedsStamp =
    FeedsStamp(entriesStamp, statesStamp, specsStamp, membersStamp, feedsStamp, logsStamp)

internal fun RepositoryStampRow.toInboxStamp(): InboxInputStamp = toInboxInputStamp()

internal fun RepositoryStampRow.toQueueStamp(): QueueStamp =
    QueueStamp(
        entriesStamp = entriesStamp,
        statesStamp = statesStamp,
        contentsStamp = contentsStamp,
        specsStamp = specsStamp,
        membersStamp = membersStamp,
        logsStamp = logsStamp,
        feedsStamp = feedsStamp,
    )

internal fun RepositoryStampRow.toStarredStamp(): StarredStamp =
    StarredStamp(
        entriesStamp = entriesStamp,
        statesStamp = statesStamp,
        contentsStamp = contentsStamp,
        membersStamp = membersStamp,
        logsStamp = logsStamp,
        feedsStamp = feedsStamp,
        identsStamp = identsStamp,
    )

internal fun RepositoryStampRow.toOfflineStamp(): OfflineStamp =
    OfflineStamp(entriesStamp, statesStamp, contentsStamp, membersStamp, feedsStamp, logsStamp)

internal fun RepositoryStampRow.toReaderStamp(): ReaderStamp =
    ReaderStamp(
        entriesStamp = entriesStamp,
        statesStamp = statesStamp,
        contentsStamp = contentsStamp,
        membersStamp = membersStamp,
        feedsStamp = feedsStamp,
        logsStamp = logsStamp,
        identsStamp = identsStamp,
        boardsStamp = boardsStamp,
        boardItemsStamp = boardItemsStamp,
    )

internal fun RepositoryStampRow.toSearchStamp(): RepositoryStampRow =
    copy(boardsStamp = 0L, boardItemsStamp = 0L, boardItemStatesStamp = 0L)

internal fun RepositoryStampRow.toSettingsStamp(): RepositoryStampRow =
    copy(boardItemStatesStamp = 0L, comparisonsStamp = 0L)

internal fun RepositoryStampRow.toPlaybackStamp(): PlaybackStamp =
    PlaybackStamp(entriesStamp, statesStamp, contentsStamp, membersStamp, feedsStamp, logsStamp)
