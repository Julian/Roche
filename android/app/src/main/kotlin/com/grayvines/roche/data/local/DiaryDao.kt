package com.grayvines.roche.data.local

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.RawQuery
import androidx.room3.RoomRawQuery

@Dao
interface DiaryDao {
    // --- Consumption Log Queries & Aggregations ---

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

    @Query(RECENT_CONSUMED_IDS_BY_KIND_SQL)
    suspend fun getRecentConsumedEntryIdsByKind(kind: String, limit: Int): List<String>

    @Query(RECENT_CONSUMED_IDS_BY_KINDS_SQL)
    suspend fun getRecentConsumedEntryIdsByKinds(kinds: List<String>, limit: Int): List<String>

    @Query(RECENT_CONSUMED_IDS_IN_COLLECTION_SQL)
    suspend fun getRecentConsumedEntryIdsInCollection(
        collectionId: String,
        limit: Int,
    ): List<String>

    @Query(RECENT_CONSUMED_IDS_BOUNDED_SQL)
    suspend fun getRecentConsumedEntryIdsBounded(scanWindow: Int): List<String>

    @Query(RECENT_CONSUMED_IDS_BOUNDED_BY_KIND_SQL)
    suspend fun getRecentConsumedEntryIdsBoundedByKind(kind: String, scanWindow: Int): List<String>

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
        "SELECT COALESCE(SUM(d.cnt), 0) " +
            "FROM (SELECT entryId, COUNT(*) AS cnt FROM consumption_log GROUP BY entryId) d " +
            "CROSS JOIN entries e ON e.id = d.entryId " +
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
            "FROM (SELECT DISTINCT entryId FROM consumption_log) d " +
            "CROSS JOIN entries e ON e.id = d.entryId " +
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
        "SELECT SUBSTR(cl.ts, 1, 4) AS year, COUNT(*) AS count " +
            "FROM (SELECT DISTINCT entryId FROM consumption_log) d " +
            "CROSS JOIN entries e ON e.id = d.entryId " +
            "CROSS JOIN consumption_log cl ON cl.entryId = e.id " +
            "WHERE e.kind = :kind AND $DIARY_ACTIVE_ENTRY_WHERE " +
            "AND cl.ts GLOB '[0-9][0-9][0-9][0-9]*' " +
            "GROUP BY year ORDER BY year DESC"
    )
    suspend fun getDiaryYearCountsForLoggedKind(kind: String): List<DiaryYearCountRow>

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

    @Query(DIARY_MONTH_NON_SONG_ALL_SQL)
    suspend fun getDiaryMonthCountsNonSongAll(
        minTs: String,
        maxTs: String,
    ): List<DiaryMonthCountRow>

    @Query(DIARY_MONTH_NON_SONG_BY_STATUS_SQL)
    suspend fun getDiaryMonthCountsNonSongByStatus(
        status: String,
        minTs: String,
        maxTs: String,
    ): List<DiaryMonthCountRow>

    suspend fun getDiaryMonthCountsNonSong(
        status: String?,
        minTs: String,
        maxTs: String,
    ): List<DiaryMonthCountRow> =
        if (status == null) {
            getDiaryMonthCountsNonSongAll(minTs, maxTs)
        } else {
            getDiaryMonthCountsNonSongByStatus(status, minTs, maxTs)
        }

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

    @Query(DIARY_MONTH_LOGGED_KIND_ALL_SQL)
    suspend fun getDiaryMonthCountsForLoggedKindAll(
        kind: String,
        minTs: String,
        maxTs: String,
    ): List<DiaryMonthCountRow>

    @Query(DIARY_MONTH_LOGGED_KIND_BY_STATUS_SQL)
    suspend fun getDiaryMonthCountsForLoggedKindByStatus(
        kind: String,
        status: String,
        minTs: String,
        maxTs: String,
    ): List<DiaryMonthCountRow>

    suspend fun getDiaryMonthCountsForLoggedKind(
        kind: String,
        status: String?,
        minTs: String,
        maxTs: String,
    ): List<DiaryMonthCountRow> =
        if (status == null) {
            getDiaryMonthCountsForLoggedKindAll(kind, minTs, maxTs)
        } else {
            getDiaryMonthCountsForLoggedKindByStatus(kind, status, minTs, maxTs)
        }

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

    @Query(DIARY_NON_SONG_KIND_COUNTS_ALL_SQL)
    suspend fun getDiaryNonSongKindCountsAll(minTs: String, maxTs: String): List<KindCountRow>

    @Query(DIARY_NON_SONG_KIND_COUNTS_BY_STATUS_SQL)
    suspend fun getDiaryNonSongKindCountsByStatus(
        status: String,
        minTs: String,
        maxTs: String,
    ): List<KindCountRow>

    suspend fun getDiaryNonSongKindCounts(
        status: String?,
        minTs: String,
        maxTs: String,
    ): List<KindCountRow> =
        if (status == null) {
            getDiaryNonSongKindCountsAll(minTs, maxTs)
        } else {
            getDiaryNonSongKindCountsByStatus(status, minTs, maxTs)
        }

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

    @Query(DIARY_LOG_PAGE_NON_SONG_ALL_SQL)
    suspend fun getDiaryLogPageNonSongAll(
        minTs: String,
        maxTs: String,
        limit: Int,
        offset: Int,
    ): List<DiaryLogRow>

    @Query(DIARY_LOG_PAGE_NON_SONG_BY_STATUS_SQL)
    suspend fun getDiaryLogPageNonSongByStatus(
        status: String,
        minTs: String,
        maxTs: String,
        limit: Int,
        offset: Int,
    ): List<DiaryLogRow>

    suspend fun getDiaryLogPageNonSong(
        status: String?,
        minTs: String,
        maxTs: String,
        limit: Int,
        offset: Int,
    ): List<DiaryLogRow> =
        if (status == null) {
            getDiaryLogPageNonSongAll(minTs, maxTs, limit, offset)
        } else {
            getDiaryLogPageNonSongByStatus(status, minTs, maxTs, limit, offset)
        }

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

    @Query(DIARY_LOG_PAGE_LOGGED_KIND_ALL_SQL)
    suspend fun getDiaryLogPageForLoggedKindAll(
        kind: String,
        minTs: String,
        maxTs: String,
        limit: Int,
        offset: Int,
    ): List<DiaryLogRow>

    @Query(DIARY_LOG_PAGE_LOGGED_KIND_BY_STATUS_SQL)
    suspend fun getDiaryLogPageForLoggedKindByStatus(
        kind: String,
        status: String,
        minTs: String,
        maxTs: String,
        limit: Int,
        offset: Int,
    ): List<DiaryLogRow>

    suspend fun getDiaryLogPageForLoggedKind(
        kind: String,
        status: String?,
        minTs: String,
        maxTs: String,
        limit: Int,
        offset: Int,
    ): List<DiaryLogRow> =
        if (status == null) {
            getDiaryLogPageForLoggedKindAll(kind, minTs, maxTs, limit, offset)
        } else {
            getDiaryLogPageForLoggedKindByStatus(kind, status, minTs, maxTs, limit, offset)
        }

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

    @RawQuery suspend fun searchDiaryLogsRaw(query: RoomRawQuery): List<DiaryLogRow>

    @Query(
        """
        $DIARY_LOG_ROW_SELECT AND (
            e.title LIKE :likePattern ESCAPE '\'
            OR e.creatorsJson LIKE :likePattern ESCAPE '\'
            OR (cl.notes IS NOT NULL AND cl.notes LIKE :likePattern ESCAPE '\')
            OR e.id IN (
                SELECT ce_ft.entryId
                FROM feed_sources fs_ft
                INNER JOIN entries fe_ft ON fe_ft.id = fs_ft.collectionId
                INNER JOIN collection_entries ce_ft ON ce_ft.collectionId = fs_ft.collectionId
                WHERE fe_ft.mergedIntoId IS NULL
                  AND COALESCE(NULLIF(TRIM(fs_ft.feedTitle), ''), NULLIF(TRIM(fe_ft.title), ''))
                      LIKE :likePattern ESCAPE '\'
            )
        ) ORDER BY cl.ts DESC, cl.id DESC LIMIT :limit
        """
    )
    suspend fun searchDiaryLogsByLike(
        likePattern: String,
        limit: Int = DEFAULT_EXTRA_SEARCH_LIMIT,
    ): List<DiaryLogRow>

    @Query(DIARY_ACTIVE_STARTED_ENTRIES_SQL)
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

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertConsumptionLogsIgnoreBatch(logs: List<ConsumptionLogEntity>): List<Long>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertConsumptionLog(log: ConsumptionLogEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertConsumptionLogs(logs: List<ConsumptionLogEntity>)

    @Query("UPDATE consumption_log SET isLocalDirty = 0 WHERE isLocalDirty = 1 AND id IN (:ids)")
    suspend fun clearLogsDirtyByIds(ids: List<String>)

    @Query("DELETE FROM consumption_log WHERE id = :id")
    suspend fun deleteConsumptionLogById(id: String)

    @Query("DELETE FROM consumption_log WHERE id IN (:ids)")
    suspend fun deleteConsumptionLogsByIds(ids: List<String>)

    @Query("UPDATE consumption_log SET entryId = :canonicalId WHERE entryId = :dupId")
    suspend fun repointConsumptionLogsToEntry(dupId: String, canonicalId: String)

    // --- Comparisons ---

    @Query(
        "SELECT * FROM comparisons " +
            "WHERE scopeCollectionId IS NULL OR scopeCollectionId = '' " +
            "ORDER BY COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', ts), ts) ASC, id ASC"
    )
    suspend fun getGlobalComparisons(): List<ComparisonEntity>

    @Query(
        "SELECT * FROM comparisons WHERE scopeCollectionId IN (:scopeIds) " +
            "ORDER BY COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', ts), ts) ASC, id ASC"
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

    @Query("SELECT * FROM comparisons WHERE id IN (:ids)")
    suspend fun getComparisonsByIds(ids: List<String>): List<ComparisonEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertComparisonIgnore(comparison: ComparisonEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertComparisonsIgnore(comparisons: List<ComparisonEntity>)

    @Query("UPDATE comparisons SET isLocalDirty = 0 WHERE isLocalDirty = 1 AND id IN (:ids)")
    suspend fun clearComparisonsDirtyByIds(ids: List<String>)

    @Query("DELETE FROM comparisons WHERE id = :id") suspend fun deleteComparisonById(id: String)
}
