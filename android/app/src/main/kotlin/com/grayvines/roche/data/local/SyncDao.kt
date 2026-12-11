@file:Suppress("TooManyFunctions")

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

    @Transaction suspend fun <T> executeInTransaction(block: suspend () -> T): T = block()
}
