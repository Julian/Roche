package com.grayvines.roche.data

import com.grayvines.roche.data.boards.ProjectedBoardsSnapshot
import com.grayvines.roche.data.boards.RawBoardTables
import com.grayvines.roche.data.local.RepositoryStampRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

internal data class InboxInputStamp(
    val entriesStamp: Long,
    val identsStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val logsStamp: Long,
    val statesStamp: Long,
    val contentsStamp: Long,
    val feedsStamp: Long,
    val entryLinksStamp: Long = 0L,
)

internal data class BoardsInputStamp(
    val boardsStamp: Long,
    val boardItemsStamp: Long,
    val boardItemStatesStamp: Long,
    val entriesStamp: Long,
    val identsStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val logsStamp: Long,
    val statesStamp: Long,
    val feedsStamp: Long,
)

internal data class CachedBoardTablesState(
    val stamp: RepositoryStampRow,
    val tables: RawBoardTables,
)

internal data class CachedBoardsBase(
    val stamp: BoardsInputStamp,
    val projected: ProjectedBoardsSnapshot,
)

internal fun formatCatalogRevisionStamp(stamp: RepositoryStampRow): String =
    "${stamp.entriesStamp}|${stamp.identsStamp}|${stamp.specsStamp}|" +
        "${stamp.membersStamp}|${stamp.generatorsStamp}|${stamp.logsStamp}|${stamp.comparisonsStamp}"

internal fun RepositoryStampRow.toInboxInputStamp(): InboxInputStamp =
    InboxInputStamp(
        entriesStamp = entriesStamp,
        identsStamp = identsStamp,
        specsStamp = specsStamp,
        membersStamp = membersStamp,
        logsStamp = logsStamp,
        statesStamp = statesStamp,
        contentsStamp = contentsStamp,
        feedsStamp = feedsStamp,
        entryLinksStamp = entryLinksStamp,
    )

internal fun RepositoryStampRow.toBoardsInputStamp(): BoardsInputStamp =
    BoardsInputStamp(
        boardsStamp = boardsStamp,
        boardItemsStamp = boardItemsStamp,
        boardItemStatesStamp = boardItemStatesStamp,
        entriesStamp = entriesStamp,
        identsStamp = identsStamp,
        specsStamp = specsStamp,
        membersStamp = membersStamp,
        logsStamp = logsStamp,
        statesStamp = statesStamp,
        feedsStamp = feedsStamp,
    )

private class PendingEmission<T>(val value: T)

internal fun <T> Flow<Pair<T, Boolean>>.throttleDuringMultiPagePull(): Flow<T> = flow {
    var hasEmittedInitial = false
    var pending: PendingEmission<T>? = null
    collect { (value, multiPagePullActive) ->
        if (!hasEmittedInitial || !multiPagePullActive) {
            hasEmittedInitial = true
            pending = null
            emit(value)
        } else {
            pending = PendingEmission(value)
        }
    }
    pending?.let { emit(it.value) }
}

internal data class ShellStamp(
    val entriesStamp: Long,
    val statesStamp: Long,
    val membersStamp: Long,
    val feedsStamp: Long,
    val logsStamp: Long,
    val entryLinksStamp: Long = 0L,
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
    val comparisonsStamp: Long,
    val entryLinksStamp: Long = 0L,
)

internal data class FeedsStamp(
    val entriesStamp: Long,
    val statesStamp: Long,
    val contentsStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val feedsStamp: Long,
    val logsStamp: Long,
    val feedLinksStamp: Long = 0L,
    val entryLinksStamp: Long = 0L,
)

internal data class QueueStamp(
    val entriesStamp: Long,
    val statesStamp: Long,
    val contentsStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val logsStamp: Long,
    val feedsStamp: Long,
    val identsStamp: Long,
    val comparisonsStamp: Long,
    val entryLinksStamp: Long = 0L,
)

internal data class StarredStamp(
    val entriesStamp: Long,
    val statesStamp: Long,
    val contentsStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val logsStamp: Long,
    val feedsStamp: Long,
    val identsStamp: Long,
    val entryLinksStamp: Long = 0L,
)

internal data class OfflineStamp(
    val entriesStamp: Long,
    val statesStamp: Long,
    val contentsStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val feedsStamp: Long,
    val logsStamp: Long,
    val identsStamp: Long,
    val entryLinksStamp: Long = 0L,
)

internal data class ReaderStamp(
    val entriesStamp: Long,
    val statesStamp: Long,
    val contentsStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val feedsStamp: Long,
    val logsStamp: Long,
    val identsStamp: Long,
    val boardsStamp: Long,
    val boardItemsStamp: Long,
    val feedLinksStamp: Long = 0L,
    val entryLinksStamp: Long = 0L,
)

internal data class PlaybackStamp(
    val entriesStamp: Long,
    val statesStamp: Long,
    val contentsStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val feedsStamp: Long,
    val logsStamp: Long,
    val identsStamp: Long,
    val entryLinksStamp: Long = 0L,
)

internal data class EnabledDrawsStamp(
    val generatorsStamp: Long,
    val entriesStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val logsStamp: Long,
    val identsStamp: Long,
)

internal data class EntryContextModalStamp(
    val inboxStamp: InboxInputStamp,
    val boardsStamp: Long,
    val boardItemsStamp: Long,
)

internal data class ModalTargetEntryStamp(
    val entriesStamp: Long,
    val statesStamp: Long,
    val contentsStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val feedsStamp: Long,
    val logsStamp: Long,
    val identsStamp: Long,
    val entryLinksStamp: Long = 0L,
)

internal fun RepositoryStampRow.toShellStamp(): ShellStamp =
    ShellStamp(entriesStamp, statesStamp, membersStamp, feedsStamp, logsStamp, entryLinksStamp)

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
        comparisonsStamp = comparisonsStamp,
        entryLinksStamp = entryLinksStamp,
    )

internal fun RepositoryStampRow.toFeedsStamp(): FeedsStamp =
    FeedsStamp(
        entriesStamp = entriesStamp,
        statesStamp = statesStamp,
        contentsStamp = contentsStamp,
        specsStamp = specsStamp,
        membersStamp = membersStamp,
        feedsStamp = feedsStamp,
        logsStamp = logsStamp,
        feedLinksStamp = feedLinksStamp,
        entryLinksStamp = entryLinksStamp,
    )

internal fun RepositoryStampRow.toQueueStamp(): QueueStamp =
    QueueStamp(
        entriesStamp = entriesStamp,
        statesStamp = statesStamp,
        contentsStamp = contentsStamp,
        specsStamp = specsStamp,
        membersStamp = membersStamp,
        logsStamp = logsStamp,
        feedsStamp = feedsStamp,
        identsStamp = identsStamp,
        comparisonsStamp = comparisonsStamp,
        entryLinksStamp = entryLinksStamp,
    )

internal fun RepositoryStampRow.toStarredStamp(): StarredStamp =
    StarredStamp(
        entriesStamp = entriesStamp,
        statesStamp = statesStamp,
        contentsStamp = contentsStamp,
        specsStamp = specsStamp,
        membersStamp = membersStamp,
        logsStamp = logsStamp,
        feedsStamp = feedsStamp,
        identsStamp = identsStamp,
        entryLinksStamp = entryLinksStamp,
    )

internal fun RepositoryStampRow.toOfflineStamp(): OfflineStamp =
    OfflineStamp(
        entriesStamp = entriesStamp,
        statesStamp = statesStamp,
        contentsStamp = contentsStamp,
        specsStamp = specsStamp,
        membersStamp = membersStamp,
        feedsStamp = feedsStamp,
        logsStamp = logsStamp,
        identsStamp = identsStamp,
        entryLinksStamp = entryLinksStamp,
    )

internal fun RepositoryStampRow.toReaderStamp(): ReaderStamp =
    ReaderStamp(
        entriesStamp = entriesStamp,
        statesStamp = statesStamp,
        contentsStamp = contentsStamp,
        specsStamp = specsStamp,
        membersStamp = membersStamp,
        feedsStamp = feedsStamp,
        logsStamp = logsStamp,
        identsStamp = identsStamp,
        boardsStamp = boardsStamp,
        boardItemsStamp = boardItemsStamp,
        feedLinksStamp = feedLinksStamp,
        entryLinksStamp = entryLinksStamp,
    )

internal fun RepositoryStampRow.toSearchStamp(): RepositoryStampRow =
    copy(boardsStamp = 0L, boardItemsStamp = 0L, boardItemStatesStamp = 0L)

internal fun RepositoryStampRow.toSettingsStamp(): RepositoryStampRow =
    copy(boardItemStatesStamp = 0L, comparisonsStamp = 0L)

internal fun RepositoryStampRow.toPlaybackStamp(): PlaybackStamp =
    PlaybackStamp(
        entriesStamp = entriesStamp,
        statesStamp = statesStamp,
        contentsStamp = contentsStamp,
        specsStamp = specsStamp,
        membersStamp = membersStamp,
        feedsStamp = feedsStamp,
        logsStamp = logsStamp,
        identsStamp = identsStamp,
        entryLinksStamp = entryLinksStamp,
    )

internal fun RepositoryStampRow.toEnabledDrawsStamp(): EnabledDrawsStamp =
    EnabledDrawsStamp(
        generatorsStamp = generatorsStamp,
        entriesStamp = entriesStamp,
        specsStamp = specsStamp,
        membersStamp = membersStamp,
        logsStamp = logsStamp,
        identsStamp = identsStamp,
    )

internal fun RepositoryStampRow.toEntryContextModalStamp(): EntryContextModalStamp =
    EntryContextModalStamp(
        inboxStamp = toInboxInputStamp(),
        boardsStamp = boardsStamp,
        boardItemsStamp = boardItemsStamp,
    )

internal fun RepositoryStampRow.toModalTargetEntryStamp(): ModalTargetEntryStamp =
    ModalTargetEntryStamp(
        entriesStamp = entriesStamp,
        statesStamp = statesStamp,
        contentsStamp = contentsStamp,
        specsStamp = specsStamp,
        membersStamp = membersStamp,
        feedsStamp = feedsStamp,
        logsStamp = logsStamp,
        identsStamp = identsStamp,
        entryLinksStamp = entryLinksStamp,
    )
