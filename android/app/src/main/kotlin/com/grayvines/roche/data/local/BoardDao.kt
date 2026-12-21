package com.grayvines.roche.data.local

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Transaction
import androidx.room3.Update
import com.grayvines.roche.core.canonicalizeUrlMatchKeysBatch
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit

@Dao
interface BoardDao {
    @Query("SELECT * FROM boards ORDER BY $BOARD_ORDER_BY_TITLE_ASC, id ASC")
    suspend fun getAllBoards(): List<BoardEntity>

    @Query("SELECT EXISTS(SELECT 1 FROM boards WHERE isActive = 1 LIMIT 1)")
    suspend fun hasActiveBoards(): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM boards WHERE id = :id LIMIT 1)")
    suspend fun boardExists(id: String): Boolean

    @Query("SELECT boardId AS id, COUNT(*) AS unreadCount FROM board_items GROUP BY boardId")
    suspend fun getBoardItemCounts(): List<IdUnreadCountRow>

    @Query("SELECT * FROM boards WHERE isActive = 1 ORDER BY $BOARD_ORDER_BY_TITLE_ASC, id ASC")
    suspend fun getActiveBoards(): List<BoardEntity>

    @Query("SELECT * FROM boards WHERE id = :id LIMIT 1")
    suspend fun getBoardById(id: String): BoardEntity?

    @Query("SELECT * FROM boards WHERE id IN (:ids)")
    suspend fun getBoardsByIds(ids: List<String>): List<BoardEntity>

    @Query(
        "SELECT * FROM boards " +
            "WHERE LOWER(adapterType) = LOWER(:adapterType) " +
            "AND LOWER(sourceKey) = LOWER(:sourceKey) LIMIT 1"
    )
    suspend fun getBoardBySourceKey(adapterType: String, sourceKey: String): BoardEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertBoardIgnore(board: BoardEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertBoardsIgnore(boards: List<BoardEntity>): List<Long>

    @Update suspend fun updateBoard(board: BoardEntity)

    @Update suspend fun updateBoards(boards: List<BoardEntity>)

    @Transaction
    suspend fun upsertBoard(board: BoardEntity) {
        if (insertBoardIgnore(board) == -1L) {
            updateBoard(board)
        }
    }

    @Query("DELETE FROM boards WHERE id = :id") suspend fun deleteBoardById(id: String)

    @Query(
        "UPDATE boards SET isLocalDirty = 0 " +
            "WHERE id = :id AND hlc = :expectedHlc " +
            "AND snapshotHlc = :expectedSnapshotHlc " +
            "AND COALESCE(lastPolledAt, '') = :expectedLastPolledAt " +
            "AND COALESCE(lastError, '') = :expectedLastError " +
            "AND consecutiveFailures = :expectedConsecutiveFailures"
    )
    suspend fun clearBoardDirtyIfSameHlc(
        id: String,
        expectedHlc: String,
        expectedSnapshotHlc: String,
        expectedLastPolledAt: String,
        expectedLastError: String,
        expectedConsecutiveFailures: Int,
    )

    @Query("UPDATE boards SET isLocalDirty = 0 WHERE isLocalDirty = 1 AND id IN (:ids)")
    suspend fun clearBoardsDirtyByIds(ids: List<String>)

    @Query("UPDATE boards SET isSnapshotDirty = 0 WHERE isSnapshotDirty = 1 AND id IN (:ids)")
    suspend fun clearBoardSnapshotsDirtyByIds(ids: List<String>)

    @Query("SELECT * FROM board_items ORDER BY boardId ASC, rank ASC")
    suspend fun getAllBoardItems(): List<BoardItemEntity>

    @Query("SELECT * FROM board_items WHERE boardId = :boardId ORDER BY rank ASC")
    suspend fun getBoardItemsForBoard(boardId: String): List<BoardItemEntity>

    @Query("SELECT * FROM board_items WHERE boardId IN (:boardIds) ORDER BY boardId ASC, rank ASC")
    suspend fun getBoardItemsByBoardIds(boardIds: List<String>): List<BoardItemEntity>

    @Query(
        "SELECT * FROM board_items WHERE boardId = :boardId AND externalId = :externalId LIMIT 1"
    )
    suspend fun getBoardItem(boardId: String, externalId: String): BoardItemEntity?

    @Query("SELECT * FROM board_items WHERE urlMatchKey IN (:matchKeys)")
    suspend fun getBoardItemsByUrlMatchKeys(matchKeys: List<String>): List<BoardItemEntity>

    @Query(
        "SELECT bi.* FROM board_items bi " +
            "INNER JOIN boards b ON b.id = bi.boardId " +
            "WHERE b.isActive = 1 AND b.adapterType = 'hacker_news' " +
            "AND bi.externalId IN (:externalIds)"
    )
    suspend fun getActiveHnBoardItemsByIds(externalIds: List<String>): List<BoardItemEntity>

    @Query(
        "SELECT EXISTS (" +
            "SELECT 1 FROM board_items bi " +
            "INNER JOIN board_item_states bis " +
            "  ON bis.boardId = bi.boardId AND bis.externalId = bi.externalId " +
            "INNER JOIN boards b ON b.id = bi.boardId " +
            "WHERE b.isActive = 1 AND bi.urlMatchKey = :matchKey " +
            "AND bis.dismissedAt IS NOT NULL AND bis.dismissedAt != ''" +
            ")"
    )
    suspend fun isUrlMatchKeyDismissedOnActiveBoard(matchKey: String): Boolean

    @Query(
        "SELECT bis.* FROM board_item_states bis " +
            "INNER JOIN board_items bi " +
            "  ON bi.boardId = bis.boardId AND bi.externalId = bis.externalId " +
            "WHERE bi.urlMatchKey = :matchKey " +
            "AND bis.dismissedAt IS NOT NULL AND bis.dismissedAt != ''"
    )
    suspend fun getDismissedBoardStatesByUrlMatchKey(matchKey: String): List<BoardItemStateEntity>

    @Query(
        "SELECT bis.* FROM board_item_states bis " +
            "INNER JOIN board_items bi " +
            "  ON bi.boardId = bis.boardId AND bi.externalId = bis.externalId " +
            "INNER JOIN boards b ON b.id = bi.boardId " +
            "WHERE b.adapterType = 'hacker_news' AND bi.externalId IN (:externalIds) " +
            "AND bis.dismissedAt IS NOT NULL AND bis.dismissedAt != ''"
    )
    suspend fun getDismissedHnBoardStatesByExternalIds(
        externalIds: List<String>
    ): List<BoardItemStateEntity>

    @Query("SELECT COUNT(*) FROM board_items WHERE boardId = :boardId")
    suspend fun countBoardItems(boardId: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBoardItems(items: List<BoardItemEntity>)

    @Query("DELETE FROM board_items WHERE boardId = :boardId")
    suspend fun deleteBoardItemsForBoard(boardId: String)

    suspend fun replaceBoardItemsDirect(
        boardId: String,
        items: List<BoardItemEntity>,
        snapshotFetchedAt: String,
    ) {
        deleteBoardItemsForBoard(boardId)
        if (items.isNotEmpty()) {
            val matchKeys = canonicalizeUrlMatchKeysBatch(items.map { it.url })
            val normalized = items.mapIndexed { idx, item ->
                item.copy(urlMatchKey = matchKeys[idx])
            }
            insertBoardItems(normalized)
            val externalIds = normalized.map { it.externalId }.distinct()
            for (chunk in externalIds.chunked(SQLITE_DELETE_CHUNK_SIZE)) {
                touchBoardStatesInSnapshot(boardId, chunk, snapshotFetchedAt)
            }
        }
    }

    @Transaction
    suspend fun replaceBoardItemsInTx(
        boardId: String,
        items: List<BoardItemEntity>,
        snapshotFetchedAt: String,
    ) {
        replaceBoardItemsDirect(boardId, items, snapshotFetchedAt)
    }

    @Query("SELECT EXISTS(SELECT 1 FROM board_item_states)")
    suspend fun hasAnyBoardItemStates(): Boolean

    @Query("SELECT * FROM board_item_states")
    suspend fun getAllBoardItemStates(): List<BoardItemStateEntity>

    @Query("SELECT * FROM board_item_states WHERE isLocalDirty = 1")
    suspend fun getDirtyBoardItemStates(): List<BoardItemStateEntity>

    @Query("SELECT * FROM board_item_states WHERE boardId = :boardId")
    suspend fun getBoardItemStatesForBoard(boardId: String): List<BoardItemStateEntity>

    @Query("SELECT * FROM board_item_states WHERE boardId IN (:boardIds)")
    suspend fun getBoardItemStatesByBoardIds(boardIds: List<String>): List<BoardItemStateEntity>

    @Query(
        "SELECT * FROM board_item_states " +
            "WHERE boardId = :boardId AND externalId = :externalId LIMIT 1"
    )
    suspend fun getBoardItemState(boardId: String, externalId: String): BoardItemStateEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertBoardItemState(state: BoardItemStateEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertBoardItemStates(states: List<BoardItemStateEntity>)

    @Update suspend fun updateBoardItemStates(states: List<BoardItemStateEntity>)

    @Query(
        "SELECT * FROM board_item_states " +
            "WHERE isLocalDirty = 1 AND boardId = :boardId AND externalId IN (:externalIds)"
    )
    suspend fun getDirtyBoardItemStatesForBoard(
        boardId: String,
        externalIds: List<String>,
    ): List<BoardItemStateEntity>

    @Query(
        "UPDATE board_item_states SET isLocalDirty = 0 " +
            "WHERE isLocalDirty = 1 AND boardId = :boardId AND externalId IN (:externalIds)"
    )
    suspend fun clearBoardItemStatesDirtyForBoard(boardId: String, externalIds: List<String>)

    @Query(
        "UPDATE board_item_states SET isLocalDirty = 1 " +
            "WHERE isLocalDirty = 0 AND boardId = :boardId AND externalId IN (:externalIds)"
    )
    suspend fun markBoardItemStatesDirtyForBoard(boardId: String, externalIds: List<String>)

    @Query(
        "UPDATE board_item_states " +
            "SET lastSeenInSnapshotAt = CASE " +
            "WHEN julianday(lastSeenInSnapshotAt) IS NULL " +
            "OR julianday(lastSeenInSnapshotAt) < julianday(:fetchedAt) " +
            "THEN :fetchedAt ELSE lastSeenInSnapshotAt END " +
            "WHERE boardId = :boardId AND externalId IN (:externalIds)"
    )
    suspend fun touchBoardStatesInSnapshot(
        boardId: String,
        externalIds: List<String>,
        fetchedAt: String,
    )

    @Query(
        "DELETE FROM board_item_states " +
            "WHERE lastSeenInSnapshotAt >= '0001' AND lastSeenInSnapshotAt < :upperBoundIso " +
            "AND julianday(lastSeenInSnapshotAt) < julianday(:cutoffIso) " +
            "AND julianday(updatedAt) < julianday(:cutoffIso) " +
            "AND NOT EXISTS (" +
            "SELECT 1 FROM board_items bi " +
            "WHERE bi.boardId = board_item_states.boardId " +
            "AND bi.externalId = board_item_states.externalId)"
    )
    suspend fun pruneExpiredBoardItemStatesInRange(cutoffIso: String, upperBoundIso: String): Int

    suspend fun pruneExpiredBoardItemStates(cutoffIso: String): Int =
        pruneExpiredBoardItemStatesInRange(
            cutoffIso = cutoffIso,
            upperBoundIso = computeBoardPruneUpperBoundIso(cutoffIso),
        )
}

private const val BOARD_PRUNE_OFFSET_BUFFER_HOURS = 15L
private const val BOARD_PRUNE_FALLBACK_UPPER_BOUND = "9999-12-31T23:59:59Z"

internal fun computeBoardPruneUpperBoundIso(cutoffIso: String): String = runCatching {
    OffsetDateTime.parse(cutoffIso)
        .toInstant()
        .plus(BOARD_PRUNE_OFFSET_BUFFER_HOURS, ChronoUnit.HOURS)
        .toString()
}
    .getOrDefault(BOARD_PRUNE_FALLBACK_UPPER_BOUND)
