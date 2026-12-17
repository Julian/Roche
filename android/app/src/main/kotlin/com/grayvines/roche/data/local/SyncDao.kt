package com.grayvines.roche.data.local

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface SyncDao {
    // --- Reactive O(1) Table-Revision Observer ---

    @Query(CATALOG_STAMP_SELECT) suspend fun getCatalogStamp(): CatalogStampRow

    @Query(REPOSITORY_STAMP_SELECT) fun observeRepositoryStamp(): Flow<RepositoryStampRow>

    @Query(REPOSITORY_STAMP_SELECT) suspend fun getRepositoryStamp(): RepositoryStampRow

    // --- Tombstones & Local Sync Flags ---

    @Query("SELECT * FROM sync_tombstones") suspend fun getAllTombstones(): List<TombstoneEntity>

    @Query("SELECT * FROM sync_tombstones WHERE isLocalDirty = 1")
    suspend fun getDirtyTombstones(): List<TombstoneEntity>

    @Query(
        "SELECT naturalKey FROM sync_tombstones " +
            "WHERE entityType = :entityType AND isLocalDirty = 1"
    )
    suspend fun getDirtyTombstoneKeysByType(entityType: String): List<String>

    @Query(
        "SELECT * FROM sync_tombstones " +
            "WHERE entityType = :entityType AND naturalKey = :naturalKey LIMIT 1"
    )
    suspend fun getTombstone(entityType: String, naturalKey: String): TombstoneEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTombstone(tombstone: TombstoneEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTombstones(tombstones: List<TombstoneEntity>)

    @Query(
        "DELETE FROM sync_tombstones WHERE entityType = :entityType AND naturalKey = :naturalKey"
    )
    suspend fun deleteTombstone(entityType: String, naturalKey: String)

    @Query(
        "UPDATE sync_tombstones SET isLocalDirty = 0 " +
            "WHERE entityType = :entityType AND naturalKey = :naturalKey AND hlc = :expectedHlc"
    )
    suspend fun clearTombstoneDirtyIfSameHlc(
        entityType: String,
        naturalKey: String,
        expectedHlc: String,
    )

    @Query("SELECT flagValue FROM local_sync_flags WHERE flagKey = :key LIMIT 1")
    suspend fun getLocalSyncFlag(key: String): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertLocalSyncFlag(flag: LocalSyncFlagEntity)

    @Query("DELETE FROM local_sync_flags WHERE flagKey = :key")
    suspend fun deleteLocalSyncFlag(key: String)

    @Query(
        "INSERT INTO local_sync_flags(flagKey, flagValue) VALUES (:key, :value) " +
            "ON CONFLICT(flagKey) DO UPDATE SET flagValue = " +
            "CASE WHEN excluded.flagValue > local_sync_flags.flagValue " +
            "THEN excluded.flagValue ELSE local_sync_flags.flagValue END"
    )
    suspend fun upsertLocalSyncFlagIfGreater(key: String, value: String)

    // --- Catalog History Check ---

    @Query(
        "SELECT CASE WHEN " +
            "EXISTS (SELECT 1 FROM consumption_log WHERE entryId = :entryId) " +
            "OR EXISTS (SELECT 1 FROM comparisons " +
            "WHERE orderingJson LIKE :quotedPattern ESCAPE '\\') " +
            "OR EXISTS (SELECT 1 FROM collection_entries ce " +
            "INNER JOIN collection_specs cs ON cs.collectionId = ce.collectionId " +
            "WHERE ce.entryId = :entryId AND cs.role IN ('list', 'want')) " +
            "OR EXISTS (SELECT 1 FROM collection_generators WHERE currentEntryId = :entryId) " +
            "THEN 1 ELSE 0 END"
    )
    suspend fun hasCatalogHistoryRaw(entryId: String, quotedPattern: String): Int

    @Query(
        "SELECT CASE WHEN EXISTS (" +
            "SELECT 1 FROM comparisons WHERE scopeCollectionId = :entryId" +
            ") THEN 1 ELSE 0 END"
    )
    suspend fun hasComparisonScopeRaw(entryId: String): Int

    // --- Outbound Sync Overflow & Deferred Dirty Marking ---

    @Query("SELECT COUNT(*) FROM entries") suspend fun countAllEntries(): Int

    @Query(
        "SELECT e.id FROM entries e " +
            "WHERE e.id > :afterId " +
            "AND NOT EXISTS (" +
            "SELECT 1 FROM collection_specs cs " +
            "WHERE cs.collectionId = e.id " +
            "AND (cs.role = 'system' OR (cs.ruleJson IS NOT NULL AND TRIM(cs.ruleJson) != ''))" +
            ") " +
            "AND (e.url IS NULL OR LOWER(TRIM(e.url)) NOT LIKE 'localpdf://%') " +
            "ORDER BY e.id ASC LIMIT :limit"
    )
    suspend fun getSyncableEntryIdsAfter(afterId: String, limit: Int): List<String>

    @Query(
        "SELECT collectionId, entryId FROM collection_entries " +
            "WHERE +isLocalDirty = 0 " +
            "AND (collectionId > :afterColId " +
            "OR (collectionId = :afterColId AND entryId > :afterEntryId)) " +
            "ORDER BY collectionId ASC, entryId ASC LIMIT :limit"
    )
    suspend fun getCleanMembershipKeysAfter(
        afterColId: String,
        afterEntryId: String,
        limit: Int,
    ): List<CollectionEntryKeyRow>

    @Query(
        "SELECT id FROM consumption_log " +
            "WHERE +isLocalDirty = 0 AND id > :afterId ORDER BY id ASC LIMIT :limit"
    )
    suspend fun getCleanLogIdsAfter(afterId: String, limit: Int): List<String>

    @Query(
        "SELECT id FROM comparisons " +
            "WHERE +isLocalDirty = 0 AND id > :afterId ORDER BY id ASC LIMIT :limit"
    )
    suspend fun getCleanComparisonIdsAfter(afterId: String, limit: Int): List<String>

    @Query("UPDATE entries SET isLocalDirty = 0 WHERE isLocalDirty = 1 AND id IN (:ids)")
    suspend fun clearEntriesDirtyByIds(ids: List<String>)

    @Query("UPDATE entry_state SET isLocalDirty = 1 WHERE entryId IN (:entryIds)")
    suspend fun markEntryStatesDirtyForEntries(entryIds: List<String>)

    @Query("UPDATE feed_sources SET isLocalDirty = 1 WHERE collectionId IN (:entryIds)")
    suspend fun markFeedSourcesDirtyForEntries(entryIds: List<String>)

    @Query("UPDATE collection_entries SET isLocalDirty = 1 WHERE collectionId IN (:colIds)")
    suspend fun markMembershipsDirtyForCollections(colIds: List<String>)

    @Query("UPDATE consumption_log SET isLocalDirty = 1 WHERE entryId IN (:entryIds)")
    suspend fun markLogsDirtyForEntries(entryIds: List<String>)

    @Query("UPDATE collection_generators SET isLocalDirty = 1 WHERE collectionId IN (:colIds)")
    suspend fun markGeneratorsDirty(colIds: List<String>)

    @Query("UPDATE collection_generators SET isLocalDirty = 1 WHERE currentEntryId IN (:entryIds)")
    suspend fun markGeneratorsDirtyByCurrent(entryIds: List<String>)

    @Query(
        "UPDATE collection_entries SET isLocalDirty = 1 " +
            "WHERE collectionId = :collectionId AND entryId = :entryId"
    )
    suspend fun markCollectionEntryDirty(collectionId: String, entryId: String)

    @Query("UPDATE consumption_log SET isLocalDirty = 1 WHERE id IN (:logIds)")
    suspend fun markConsumptionLogsDirty(logIds: List<String>)

    @Query("UPDATE comparisons SET isLocalDirty = 1 WHERE id IN (:comparisonIds)")
    suspend fun markComparisonsDirty(comparisonIds: List<String>)

    @Query(
        "UPDATE sync_tombstones SET isLocalDirty = 1 " +
            "WHERE entityType = :entityType AND naturalKey = :naturalKey"
    )
    suspend fun markTombstoneDirty(entityType: String, naturalKey: String)

    @Query("UPDATE boards SET isLocalDirty = 1 WHERE id IN (:boardIds)")
    suspend fun markBoardsDirty(boardIds: List<String>)

    @Query("UPDATE boards SET isSnapshotDirty = 1 WHERE id IN (:boardIds)")
    suspend fun markBoardSnapshotsDirty(boardIds: List<String>)

    @Query(
        "UPDATE board_item_states SET isLocalDirty = 1 " +
            "WHERE boardId = :boardId AND externalId = :externalId"
    )
    suspend fun markBoardItemStateDirty(boardId: String, externalId: String)

    @Transaction suspend fun <T> executeInTransaction(block: suspend () -> T): T = block()
}

data class CollectionEntryKeyRow(
    val collectionId: String,
    val entryId: String,
)
