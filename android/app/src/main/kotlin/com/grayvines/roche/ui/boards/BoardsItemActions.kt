package com.grayvines.roche.ui.boards

import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.BoardRepository
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardPromoteAction
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.SNACKBAR_TITLE_LIMIT

internal class BoardItemPromoteEnv(
    val boardRepository: BoardRepository,
    val catalog: CatalogStore,
    val resolveCurrentItem: (String, String, BoardItemView?) -> BoardItemView?,
    val patchTrackedBoardItem: (String, String, Boolean, (BoardItemView) -> BoardItemView) -> Unit,
    val onShowStatusMessage: (String) -> Unit,
    val onOpenRankSession: suspend (String, String) -> Boolean,
)

internal suspend fun performToggleBoardItemStar(
    env: BoardItemPromoteEnv,
    action: MainAction.ToggleBoardItemStar,
) {
    val item = env.resolveCurrentItem(action.boardId, action.externalId, action.item)
    val linkedId = item?.linkedEntryId
    if (item?.isStarred == true && linkedId != null) {
        runSuspendCatching { env.catalog.removeCollectionEntry(STARRED_COLLECTION_ID, linkedId) }
            .onSuccess {
                env.patchTrackedBoardItem(action.boardId, action.externalId, true) {
                    it.copy(isStarred = false)
                }
                env.onShowStatusMessage("Removed star")
            }
            .onFailure { err ->
                env.onShowStatusMessage("Could not remove star (${err.message ?: "error"})")
            }
        return
    }
    env.boardRepository
        .promoteBoardItem(
            boardId = action.boardId,
            externalId = action.externalId,
            action = BoardPromoteAction.STAR,
            fallbackItem = item,
            extractedHtml = action.extractedHtml,
        )
        .onSuccess { res ->
            env.patchTrackedBoardItem(action.boardId, action.externalId, true) {
                it.copy(linkedEntryId = res.entryId, isStarred = true)
            }
            env.onShowStatusMessage("Starred")
        }
        .onFailure { err ->
            env.onShowStatusMessage("Could not star story (${err.message ?: "error"})")
        }
}

internal suspend fun performToggleBoardItemQueue(
    env: BoardItemPromoteEnv,
    action: MainAction.ToggleBoardItemQueue,
) {
    val item = env.resolveCurrentItem(action.boardId, action.externalId, action.item)
    val linkedId = item?.linkedEntryId
    if (item?.isInQueue == true && linkedId != null) {
        runSuspendCatching { removeBoardEntryFromWants(env.catalog, linkedId) }
            .onSuccess {
                env.patchTrackedBoardItem(action.boardId, action.externalId, true) {
                    it.copy(isInQueue = false)
                }
                env.onShowStatusMessage("Removed from Queue")
            }
            .onFailure { err ->
                env.onShowStatusMessage("Could not remove from Queue (${err.message ?: "error"})")
            }
        return
    }
    env.boardRepository
        .promoteBoardItem(
            boardId = action.boardId,
            externalId = action.externalId,
            action = BoardPromoteAction.QUEUE,
            fallbackItem = item,
            extractedHtml = action.extractedHtml,
        )
        .onSuccess { res ->
            env.patchTrackedBoardItem(action.boardId, action.externalId, true) {
                it.copy(linkedEntryId = res.entryId, isInQueue = true)
            }
            env.onShowStatusMessage("Added to ${res.queueTitle ?: "Queue"}")
        }
        .onFailure { err ->
            env.onShowStatusMessage("Could not queue story (${err.message ?: "error"})")
        }
}

internal suspend fun performFinishBoardItem(
    env: BoardItemPromoteEnv,
    action: MainAction.FinishBoardItem,
) {
    val item = env.resolveCurrentItem(action.boardId, action.externalId, action.item)
    if (item?.isFinished == true) {
        if (action.rankImmediately) {
            item.linkedEntryId?.let { id ->
                openBoardRankSessionForEntry(
                    env.catalog,
                    id,
                    true,
                    env.onOpenRankSession,
                    env.onShowStatusMessage,
                )
            }
        }
        return
    }
    env.boardRepository
        .promoteBoardItem(
            boardId = action.boardId,
            externalId = action.externalId,
            action = BoardPromoteAction.FINISH,
            fallbackItem = item,
            extractedHtml = action.extractedHtml,
        )
        .onSuccess { res ->
            env.patchTrackedBoardItem(action.boardId, action.externalId, true) {
                it.copy(linkedEntryId = res.entryId, isFinished = true, isInQueue = false)
            }
            if (action.rankImmediately) {
                openBoardRankSessionForEntry(
                    env.catalog,
                    res.entryId,
                    false,
                    env.onOpenRankSession,
                    env.onShowStatusMessage,
                )
            } else if (!action.silent) {
                env.onShowStatusMessage("Marked finished · Saved to Diary")
            }
        }
        .onFailure { err ->
            if (!action.silent) {
                env.onShowStatusMessage("Could not finish story (${err.message ?: "error"})")
            }
        }
}

internal suspend fun performUnfinishBoardItem(
    env: BoardItemPromoteEnv,
    action: MainAction.UnfinishBoardItem,
) {
    env.boardRepository
        .unfinishBoardItem(action.boardId, action.externalId, action.entryId)
        .onSuccess {
            env.patchTrackedBoardItem(action.boardId, action.externalId, true) {
                it.copy(isFinished = false)
            }
            env.onShowStatusMessage("Undid Finished")
        }
        .onFailure { err ->
            env.onShowStatusMessage("Could not undo finish (${err.message ?: "error"})")
        }
}

internal suspend fun performPromoteBoardItemToList(
    env: BoardItemPromoteEnv,
    action: MainAction.PromoteBoardItemToList,
) {
    val item = env.resolveCurrentItem(action.boardId, action.externalId, action.item)
    env.boardRepository
        .promoteBoardItem(
            boardId = action.boardId,
            externalId = action.externalId,
            action = BoardPromoteAction.LIST,
            fallbackItem = item,
            extractedHtml = action.extractedHtml,
            listId = action.listId,
        )
        .onSuccess { res ->
            env.patchTrackedBoardItem(action.boardId, action.externalId, true) {
                it.copy(linkedEntryId = res.entryId)
            }
            env.onShowStatusMessage("Added to \"${action.listTitle.take(SNACKBAR_TITLE_LIMIT)}\"")
        }
        .onFailure { err ->
            env.onShowStatusMessage("Could not add to list (${err.message ?: "error"})")
        }
}
