@file:Suppress("TooManyFunctions", "StringLiteralDuplication")

package com.grayvines.roche.data.local

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID

@Dao
interface DiaryDao {
    // --- Consumption Log Queries & Aggregations ---

    @Query("SELECT * FROM consumption_log ORDER BY ts DESC")
    suspend fun getAllConsumptionLogs(): List<ConsumptionLogEntity>

    @Query("SELECT * FROM consumption_log WHERE isLocalDirty = 1 ORDER BY hlc ASC LIMIT :limit")
    suspend fun getDirtyLogsPage(limit: Int): List<ConsumptionLogEntity>

    @Query(
        "SELECT * FROM consumption_log " +
            "WHERE entryId IN (:entryIds) AND +isLocalDirty = 0 LIMIT :limit"
    )
    suspend fun getCleanLogsForEntries(
        entryIds: List<String>,
        limit: Int,
    ): List<ConsumptionLogEntity>

    @Query("SELECT DISTINCT entryId, status FROM consumption_log")
    suspend fun getDistinctEntryLogStatuses(): List<EntryStatusRow>

    @Query(
        "SELECT cl.entryId AS entryId, cl.status AS status, cl.notes AS notes " +
            "FROM (SELECT DISTINCT entryId FROM consumption_log) d " +
            "INNER JOIN consumption_log cl ON cl.rowid = (" +
            "SELECT cl2.rowid FROM consumption_log cl2 " +
            "WHERE cl2.entryId = d.entryId " +
            "ORDER BY cl2.ts DESC, cl2.id DESC LIMIT 1" +
            ")"
    )
    suspend fun getLatestLogsPerEntry(): List<LatestEntryLogRow>

    @Query(
        "SELECT EXISTS(SELECT 1 FROM consumption_log " +
            "WHERE entryId = :entryId AND status = 'consumed')"
    )
    suspend fun hasConsumedLogForEntry(entryId: String): Boolean

    @Query("SELECT DISTINCT status FROM consumption_log WHERE entryId = :entryId")
    suspend fun getStatusesForEntry(entryId: String): List<String>

    @Query("SELECT DISTINCT entryId, status FROM consumption_log WHERE entryId IN (:entryIds)")
    suspend fun getEntryStatusesByIds(entryIds: List<String>): List<EntryStatusRow>

    @Query(
        "SELECT DISTINCT entryId FROM consumption_log " +
            "WHERE entryId IN (:entryIds) AND status = 'consumed'"
    )
    suspend fun getConsumedEntryIdsIn(entryIds: List<String>): List<String>

    @Query(
        "SELECT e.kind AS kind, COUNT(*) AS count " +
            "FROM (SELECT DISTINCT entryId FROM consumption_log WHERE status = 'consumed') c " +
            "CROSS JOIN entries e ON e.id = c.entryId " +
            "WHERE $ACTIVE_ENTRY_WHERE " +
            "GROUP BY e.kind"
    )
    suspend fun getConsumedEntryCountsByKind(): List<KindCountRow>

    @Query(
        "SELECT e.id AS id, e.kind AS kind FROM entries e " +
            "WHERE e.id IN (:ids) AND $ACTIVE_ENTRY_WHERE " +
            "AND $CONSUMED_LOG_EXISTS_EXPR"
    )
    suspend fun getConsumedEntryKindsByIds(ids: List<String>): List<EntryKindRow>

    @Query(
        "SELECT e.id AS id, e.kind AS kind, e.title AS title FROM entries e " +
            "WHERE e.id IN (:ids) AND e.kind = :kind AND $ACTIVE_ENTRY_WHERE " +
            "AND $CONSUMED_LOG_EXISTS_EXPR"
    )
    suspend fun getConsumedKindStubsByIds(
        kind: String,
        ids: List<String>,
    ): List<ComparedMemberStubRow>

    @Query(
        "SELECT COUNT(*) FROM consumption_log cl " +
            "INNER JOIN entries e ON e.id = cl.entryId " +
            "WHERE $DIARY_VISIBLE_ENTRY_WHERE"
    )
    suspend fun countDiaryLogs(): Int

    @Query(
        "SELECT COUNT(*) FROM entries e " +
            "CROSS JOIN consumption_log cl ON cl.entryId = e.id " +
            "WHERE e.kind IN $DIARY_NON_SONG_KIND_IN AND $DIARY_ACTIVE_ENTRY_WHERE"
    )
    suspend fun countDiaryLogsNonSong(): Int

    @Query(
        "SELECT SUBSTR(cl.ts, 1, 4) AS year, COUNT(*) AS count " +
            "FROM consumption_log cl " +
            "CROSS JOIN entries e ON e.id = cl.entryId " +
            "WHERE $DIARY_VISIBLE_ENTRY_WHERE AND cl.ts GLOB '[0-9][0-9][0-9][0-9]*' " +
            "GROUP BY year ORDER BY year DESC"
    )
    suspend fun getDiaryYearCounts(): List<DiaryYearCountRow>

    @Query(
        "SELECT SUBSTR(cl.ts, 1, 4) AS year, COUNT(*) AS count " +
            "FROM entries e " +
            "CROSS JOIN consumption_log cl ON cl.entryId = e.id " +
            "WHERE e.kind IN $DIARY_NON_SONG_KIND_IN AND $DIARY_ACTIVE_ENTRY_WHERE " +
            "AND cl.ts GLOB '[0-9][0-9][0-9][0-9]*' " +
            "GROUP BY year ORDER BY year DESC"
    )
    suspend fun getDiaryYearCountsNonSong(): List<DiaryYearCountRow>

    @Query(
        "SELECT SUBSTR(cl.ts, 1, 4) AS year, COUNT(*) AS count " +
            "FROM entries e " +
            "CROSS JOIN consumption_log cl ON cl.entryId = e.id " +
            "WHERE e.kind = :kind AND $DIARY_ACTIVE_ENTRY_WHERE " +
            "AND cl.ts GLOB '[0-9][0-9][0-9][0-9]*' " +
            "GROUP BY year ORDER BY year DESC"
    )
    suspend fun getDiaryYearCountsForKind(kind: String): List<DiaryYearCountRow>

    @Query(
        "SELECT SUBSTR(cl.ts, 1, 7) AS monthKey, COUNT(*) AS count " +
            "FROM consumption_log cl " +
            "CROSS JOIN entries e ON e.id = cl.entryId " +
            "WHERE $DIARY_VISIBLE_ENTRY_WHERE " +
            "AND cl.ts >= :minTs AND cl.ts < :maxTs " +
            "GROUP BY monthKey ORDER BY monthKey DESC"
    )
    suspend fun getDiaryMonthCounts(minTs: String, maxTs: String): List<DiaryMonthCountRow>

    @Query(
        "SELECT SUBSTR(cl.ts, 1, 7) AS monthKey, COUNT(*) AS count " +
            "FROM consumption_log cl " +
            "CROSS JOIN entries e ON e.id = cl.entryId " +
            "WHERE $DIARY_VISIBLE_ENTRY_WHERE " +
            "AND cl.status = :status " +
            "AND cl.ts >= :minTs AND cl.ts < :maxTs " +
            "GROUP BY monthKey ORDER BY monthKey DESC"
    )
    suspend fun getDiaryMonthCountsByStatus(
        status: String,
        minTs: String,
        maxTs: String,
    ): List<DiaryMonthCountRow>

    @Query(
        "SELECT SUBSTR(cl.ts, 1, 7) AS monthKey, COUNT(*) AS count " +
            "FROM consumption_log cl " +
            "CROSS JOIN entries e ON e.id = cl.entryId " +
            "WHERE $DIARY_VISIBLE_ENTRY_WHERE " +
            "AND +cl.status = 'consumed' " +
            "AND cl.ts >= :minTs AND cl.ts < :maxTs " +
            "GROUP BY monthKey ORDER BY monthKey DESC"
    )
    suspend fun getDiaryMonthCountsConsumed(minTs: String, maxTs: String): List<DiaryMonthCountRow>

    @Query(
        "SELECT SUBSTR(cl.ts, 1, 7) AS monthKey, COUNT(*) AS count " +
            "FROM entries e " +
            "CROSS JOIN consumption_log cl ON cl.entryId = e.id " +
            "WHERE e.kind IN $DIARY_NON_SONG_KIND_IN AND $DIARY_ACTIVE_ENTRY_WHERE " +
            "AND (:status IS NULL OR +cl.status = :status) " +
            "AND cl.ts >= :minTs AND cl.ts < :maxTs " +
            "GROUP BY monthKey ORDER BY monthKey DESC"
    )
    suspend fun getDiaryMonthCountsNonSong(
        status: String?,
        minTs: String,
        maxTs: String,
    ): List<DiaryMonthCountRow>

    @Query(
        "SELECT SUBSTR(cl.ts, 1, 7) AS monthKey, COUNT(*) AS count " +
            "FROM entries e " +
            "CROSS JOIN consumption_log cl ON cl.entryId = e.id " +
            "WHERE e.kind = :kind AND $DIARY_ACTIVE_ENTRY_WHERE " +
            "AND (:status IS NULL OR +cl.status = :status) " +
            "AND cl.ts >= :minTs AND cl.ts < :maxTs " +
            "GROUP BY monthKey ORDER BY monthKey DESC"
    )
    suspend fun getDiaryMonthCountsForKind(
        kind: String,
        status: String?,
        minTs: String,
        maxTs: String,
    ): List<DiaryMonthCountRow>

    @Query(
        "SELECT SUBSTR(cl.ts, 1, 7) AS monthKey, COUNT(*) AS count " +
            "FROM consumption_log cl " +
            "CROSS JOIN entries e ON e.id = cl.entryId " +
            "WHERE e.kind = 'song' AND $DIARY_ACTIVE_ENTRY_WHERE " +
            "AND cl.status = :status " +
            "AND cl.ts >= :minTs AND cl.ts < :maxTs " +
            "GROUP BY monthKey ORDER BY monthKey DESC"
    )
    suspend fun getDiaryMonthSongStatus(
        status: String,
        minTs: String,
        maxTs: String,
    ): List<DiaryMonthCountRow>

    @Query(
        "SELECT e.kind AS kind, COUNT(*) AS count " +
            "FROM entries e " +
            "CROSS JOIN consumption_log cl ON cl.entryId = e.id " +
            "WHERE e.kind IN $DIARY_NON_SONG_KIND_IN AND $DIARY_ACTIVE_ENTRY_WHERE " +
            "AND (:status IS NULL OR +cl.status = :status) " +
            "AND cl.ts >= :minTs AND cl.ts < :maxTs " +
            "GROUP BY e.kind ORDER BY count DESC, e.kind ASC"
    )
    suspend fun getDiaryNonSongKindCounts(
        status: String?,
        minTs: String,
        maxTs: String,
    ): List<KindCountRow>

    @Query(
        "SELECT EXISTS(" +
            "SELECT 1 FROM entries e " +
            "CROSS JOIN consumption_log cl ON cl.entryId = e.id " +
            "WHERE e.kind = 'song' AND $DIARY_ACTIVE_ENTRY_WHERE)"
    )
    suspend fun hasAnyDiarySongLogs(): Boolean

    @Query(
        "SELECT EXISTS(" +
            "SELECT 1 FROM consumption_log cl " +
            "CROSS JOIN entries e ON e.id = cl.entryId " +
            "WHERE $DIARY_VISIBLE_ENTRY_WHERE)"
    )
    suspend fun hasAnyDiaryLogs(): Boolean

    // --- Diary Pages & Search ---

    @Query(
        "$DIARY_LOG_ROW_CROSS_SELECT " +
            "AND cl.ts >= :minTs AND cl.ts < :maxTs " +
            "ORDER BY cl.ts DESC, cl.id DESC LIMIT :limit OFFSET :offset"
    )
    suspend fun getDiaryLogPage(
        minTs: String,
        maxTs: String,
        limit: Int,
        offset: Int,
    ): List<DiaryLogRow>

    @Query(
        "$DIARY_LOG_ROW_CROSS_SELECT " +
            "AND cl.status = :status " +
            "AND cl.ts >= :minTs AND cl.ts < :maxTs " +
            "ORDER BY cl.ts DESC, cl.id DESC LIMIT :limit OFFSET :offset"
    )
    suspend fun getDiaryLogPageByStatus(
        status: String,
        minTs: String,
        maxTs: String,
        limit: Int,
        offset: Int,
    ): List<DiaryLogRow>

    @Query(
        "$DIARY_LOG_ROW_ENTRIES_CROSS_SELECT " +
            "AND e.kind IN $DIARY_NON_SONG_KIND_IN " +
            "AND (:status IS NULL OR +cl.status = :status) " +
            "AND cl.ts >= :minTs AND cl.ts < :maxTs " +
            "ORDER BY cl.ts DESC, cl.id DESC LIMIT :limit OFFSET :offset"
    )
    suspend fun getDiaryLogPageNonSong(
        status: String?,
        minTs: String,
        maxTs: String,
        limit: Int,
        offset: Int,
    ): List<DiaryLogRow>

    @Suppress("LongParameterList")
    @Query(
        "$DIARY_LOG_ROW_ENTRIES_CROSS_SELECT " +
            "AND e.kind = :kind " +
            "AND (:status IS NULL OR +cl.status = :status) " +
            "AND cl.ts >= :minTs AND cl.ts < :maxTs " +
            "ORDER BY cl.ts DESC, cl.id DESC LIMIT :limit OFFSET :offset"
    )
    suspend fun getDiaryLogPageForKind(
        kind: String,
        status: String?,
        minTs: String,
        maxTs: String,
        limit: Int,
        offset: Int,
    ): List<DiaryLogRow>

    @Query(
        "SELECT $DIARY_LOG_ROW_COLUMNS " +
            "FROM consumption_log cl " +
            "CROSS JOIN entries e ON e.id = cl.entryId " +
            "WHERE e.kind = 'song' AND $DIARY_ACTIVE_ENTRY_WHERE " +
            "AND cl.ts >= :minTs AND cl.ts < :maxTs " +
            "ORDER BY cl.ts DESC, cl.id DESC LIMIT :limit OFFSET :offset"
    )
    suspend fun getDiaryLogPageForSong(
        minTs: String,
        maxTs: String,
        limit: Int,
        offset: Int,
    ): List<DiaryLogRow>

    @Query(
        "SELECT $DIARY_LOG_ROW_COLUMNS " +
            "FROM consumption_log cl " +
            "CROSS JOIN entries e ON e.id = cl.entryId " +
            "WHERE e.kind = 'song' AND $DIARY_ACTIVE_ENTRY_WHERE " +
            "AND cl.status = :status " +
            "AND cl.ts >= :minTs AND cl.ts < :maxTs " +
            "ORDER BY cl.ts DESC, cl.id DESC LIMIT :limit OFFSET :offset"
    )
    suspend fun getDiaryLogPageForSongByStatus(
        status: String,
        minTs: String,
        maxTs: String,
        limit: Int,
        offset: Int,
    ): List<DiaryLogRow>

    @Query(
        """
        SELECT $DIARY_LOG_ROW_COLUMNS
        FROM (
            SELECT cl.rowid AS logRowId
            FROM entries_fts
            INNER JOIN entries e ON e.rowid = entries_fts.rowid
            INNER JOIN consumption_log cl ON cl.entryId = e.id
            WHERE entries_fts MATCH :tokenMatchQuery
              AND $DIARY_VISIBLE_ENTRY_WHERE
            UNION
            SELECT cl.rowid AS logRowId
            FROM consumption_log cl
            INNER JOIN entries e ON e.id = cl.entryId
            WHERE cl.notes IS NOT NULL
              AND cl.notes LIKE :likePattern ESCAPE '\'
              AND $DIARY_VISIBLE_ENTRY_WHERE
        ) matched
        INNER JOIN consumption_log cl ON cl.rowid = matched.logRowId
        INNER JOIN entries e ON e.id = cl.entryId
        ORDER BY cl.ts DESC, cl.id DESC
        LIMIT :limit
        """
    )
    suspend fun searchDiaryLogsWithFts(
        tokenMatchQuery: String,
        likePattern: String,
        limit: Int = DEFAULT_EXTRA_SEARCH_LIMIT,
    ): List<DiaryLogRow>

    @Query(
        """
        $DIARY_LOG_ROW_SELECT AND (
            e.title LIKE :likePattern ESCAPE '\'
            OR e.creatorsJson LIKE :likePattern ESCAPE '\'
            OR (cl.notes IS NOT NULL AND cl.notes LIKE :likePattern ESCAPE '\')
        ) ORDER BY cl.ts DESC, cl.id DESC LIMIT :limit
        """
    )
    suspend fun searchDiaryLogsByLike(
        likePattern: String,
        limit: Int = DEFAULT_EXTRA_SEARCH_LIMIT,
    ): List<DiaryLogRow>

    @Query(
        "WITH started_candidates AS (" +
            "SELECT cl.id, cl.entryId, cl.ts, cl.status, cl.notes, cl.createdAt, " +
            "ROW_NUMBER() OVER (" +
            "PARTITION BY cl.entryId " +
            "ORDER BY strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts) DESC, " +
            "strftime('%Y-%m-%dT%H:%M:%fZ', cl.createdAt) DESC, " +
            "cl.id DESC" +
            ") AS rn " +
            "FROM consumption_log cl " +
            "INNER JOIN entries e ON e.id = cl.entryId " +
            "WHERE cl.status = 'started' " +
            "AND $DIARY_VISIBLE_ENTRY_WHERE " +
            ") " +
            "SELECT sc.id AS id, " +
            "sc.entryId AS entryId, " +
            "e.kind AS kind, " +
            "e.title AS title, " +
            "e.creatorsJson AS creatorsJson, " +
            "e.releaseYear AS releaseYear, " +
            "e.url AS url, " +
            "e.thumbnailUrl AS thumbnailUrl, " +
            "sc.ts AS ts, " +
            "sc.status AS status, " +
            "sc.notes AS notes " +
            "FROM started_candidates sc " +
            "INNER JOIN entries e ON e.id = sc.entryId " +
            "WHERE sc.rn = 1 " +
            "AND NOT EXISTS (" +
            "SELECT 1 FROM consumption_log cl_later " +
            "WHERE cl_later.entryId = sc.entryId " +
            "AND cl_later.status IN ('consumed', 'abandoned') " +
            "AND strftime('%Y-%m-%dT%H:%M:%fZ', cl_later.ts) >= " +
            "strftime('%Y-%m-%dT%H:%M:%fZ', sc.ts)" +
            ") " +
            "AND NOT EXISTS (" +
            "SELECT 1 FROM entry_state es " +
            "WHERE es.entryId = sc.entryId " +
            "AND (" +
            "es.inboxState = 'deleted' " +
            "OR (" +
            "(" +
            "es.inboxState = 'dismissed' " +
            "OR (" +
            "COALESCE(es.inboxState, 'none') = 'none' " +
            "AND es.readAt IS NOT NULL " +
            "AND NOT EXISTS (" +
            "SELECT 1 FROM collection_entries ce_w " +
            "LEFT JOIN collection_specs cs_w ON cs_w.collectionId = ce_w.collectionId " +
            "WHERE ce_w.entryId = sc.entryId " +
            "AND (ce_w.collectionId = '$WANT_TO_READ_COLLECTION_ID' " +
            "OR LOWER(COALESCE(cs_w.role, '')) = 'want')" +
            ")" +
            ")" +
            ") " +
            "AND COALESCE(" +
            "strftime('%Y-%m-%dT%H:%M:%fZ', es.interactionUpdatedAt), " +
            "strftime('%Y-%m-%dT%H:%M:%fZ', es.readAt), " +
            "strftime('%Y-%m-%dT%H:%M:%fZ', es.updatedAt)" +
            ") >= strftime('%Y-%m-%dT%H:%M:%fZ', sc.ts)" +
            ")" +
            ")" +
            ") " +
            "ORDER BY strftime('%Y-%m-%dT%H:%M:%fZ', sc.ts) DESC, sc.id DESC " +
            "LIMIT :limit"
    )
    suspend fun getActiveStartedEntries(limit: Int = 100): List<DiaryLogRow>

    @Query(
        "$DIARY_LOG_ROW_SELECT " +
            "AND cl.entryId = :entryId " +
            "ORDER BY cl.ts DESC, cl.id DESC LIMIT :limit OFFSET :offset"
    )
    suspend fun getDiaryLogsForEntry(entryId: String, limit: Int, offset: Int): List<DiaryLogRow>

    @Query(
        "SELECT COUNT(*) FROM consumption_log cl " +
            "INNER JOIN entries e ON e.id = cl.entryId " +
            "WHERE $DIARY_VISIBLE_ENTRY_WHERE AND cl.entryId = :entryId"
    )
    suspend fun countDiaryLogsForEntry(entryId: String): Int

    @Query("SELECT * FROM consumption_log WHERE id IN (:ids)")
    suspend fun getConsumptionLogsByIds(ids: List<String>): List<ConsumptionLogEntity>

    @Query("SELECT * FROM consumption_log WHERE entryId IN (:entryIds) AND status = 'consumed'")
    suspend fun getConsumedLogsForEntries(entryIds: List<String>): List<ConsumptionLogEntity>

    @Query("SELECT * FROM consumption_log WHERE isLocalDirty = 1")
    suspend fun getDirtyConsumptionLogs(): List<ConsumptionLogEntity>

    @Query("SELECT * FROM consumption_log WHERE id = :id LIMIT 1")
    suspend fun getConsumptionLogById(id: String): ConsumptionLogEntity?

    @Query("SELECT * FROM consumption_log WHERE entryId = :entryId ORDER BY ts DESC")
    suspend fun getConsumptionLogsForEntry(entryId: String): List<ConsumptionLogEntity>

    @Query(
        "SELECT COUNT(*) FROM consumption_log " +
            "WHERE entryId = :entryId AND status IN ('consumed', 'abandoned')"
    )
    suspend fun countTerminalLogsForEntry(entryId: String): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertConsumptionLogIgnore(log: ConsumptionLogEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertConsumptionLog(log: ConsumptionLogEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertConsumptionLogsIgnore(logs: List<ConsumptionLogEntity>)

    @Query("UPDATE consumption_log SET isLocalDirty = 0 WHERE id = :id AND hlc = :expectedHlc")
    suspend fun clearLogDirtyIfSameHlc(id: String, expectedHlc: String)

    @Query("DELETE FROM consumption_log WHERE id = :id")
    suspend fun deleteConsumptionLogById(id: String)

    @Query("UPDATE consumption_log SET entryId = :canonicalId WHERE entryId = :dupId")
    suspend fun repointConsumptionLogsToEntry(dupId: String, canonicalId: String)

    // --- Comparisons ---

    @Query("SELECT * FROM comparisons ORDER BY ts ASC, id ASC")
    suspend fun getAllComparisons(): List<ComparisonEntity>

    @Query(
        "SELECT * FROM comparisons " +
            "WHERE scopeCollectionId IS NULL OR scopeCollectionId = '' " +
            "ORDER BY ts ASC, id ASC"
    )
    suspend fun getGlobalComparisons(): List<ComparisonEntity>

    @Query(
        "SELECT * FROM comparisons WHERE scopeCollectionId IN (:scopeIds) ORDER BY ts ASC, id ASC"
    )
    suspend fun getScopedComparisonsIn(scopeIds: List<String>): List<ComparisonEntity>

    // --- Local EP Component Cache ---

    @Query("SELECT * FROM ep_component_cache WHERE digest IN (:digests)")
    suspend fun getEpComponentCacheEntries(digests: List<ByteArray>): List<EpComponentCacheEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEpComponentCacheEntries(entries: List<EpComponentCacheEntity>)

    @Query("UPDATE ep_component_cache SET updatedAt = :updatedAt WHERE digest IN (:digests)")
    suspend fun touchEpComponentCacheEntries(digests: List<ByteArray>, updatedAt: Long)

    @Query("SELECT COUNT(*) FROM ep_component_cache")
    suspend fun countEpComponentCacheEntries(): Int

    @Query(
        "DELETE FROM ep_component_cache WHERE digest IN (" +
            "SELECT digest FROM ep_component_cache ORDER BY updatedAt ASC, digest DESC LIMIT :excess" +
            ")"
    )
    suspend fun pruneOldestEpCacheEntries(excess: Int)

    @Query("SELECT COUNT(*) FROM comparisons") suspend fun countComparisons(): Int

    @Query("SELECT * FROM comparisons WHERE isLocalDirty = 1")
    suspend fun getDirtyComparisons(): List<ComparisonEntity>

    @Query("SELECT * FROM comparisons WHERE isLocalDirty = 1 ORDER BY hlc ASC LIMIT :limit")
    suspend fun getDirtyComparisonsPage(limit: Int): List<ComparisonEntity>

    @Query("SELECT * FROM comparisons WHERE +isLocalDirty = 0 ORDER BY ts DESC LIMIT :limit")
    suspend fun getCleanComparisonsByTsPage(limit: Int): List<ComparisonEntity>

    @Query(
        "SELECT * FROM comparisons " +
            "WHERE scopeCollectionId = :entryId OR orderingJson LIKE :likePattern ESCAPE '\\'"
    )
    suspend fun getComparisonsInvolvingEntry(
        entryId: String,
        likePattern: String,
    ): List<ComparisonEntity>

    @Query("SELECT * FROM comparisons WHERE id = :id LIMIT 1")
    suspend fun getComparisonById(id: String): ComparisonEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertComparisonIgnore(comparison: ComparisonEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertComparisonsIgnore(comparisons: List<ComparisonEntity>)

    @Query("UPDATE comparisons SET isLocalDirty = 0 WHERE id = :id AND hlc = :expectedHlc")
    suspend fun clearComparisonDirtyIfSameHlc(id: String, expectedHlc: String)

    @Query("DELETE FROM comparisons WHERE id = :id") suspend fun deleteComparisonById(id: String)
}
