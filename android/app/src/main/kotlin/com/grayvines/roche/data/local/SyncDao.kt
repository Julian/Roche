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

    @Query(
        "SELECT " +
            "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'entries'), 0) " +
            "AS entriesStamp, " +
            "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'collection_specs'), 0) " +
            "AS specsStamp, " +
            "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'collection_entries'), 0) " +
            "AS membersStamp, " +
            "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'feed_sources'), 0) " +
            "AS feedsStamp, " +
            "EXISTS (" +
            "SELECT 1 FROM sync_tombstones " +
            "WHERE isLocalDirty = 1 AND entityType IN ('collection_entry', 'entry')" +
            ") AS hasDirtyMemberOrEntryTombstone, " +
            "EXISTS (SELECT 1 FROM collection_entries WHERE isLocalDirty = 1) " +
            "AS hasDirtyCollectionEntries, " +
            "EXISTS (SELECT 1 FROM entries WHERE isLocalDirty = 1) " +
            "AS hasDirtyEntries"
    )
    suspend fun getAntiEntropyDigestStamp(): AntiEntropyDigestStampRow

    @Query(
        "SELECT CASE WHEN " +
            "EXISTS (SELECT 1 FROM entries WHERE isLocalDirty = 1) " +
            "OR EXISTS (SELECT 1 FROM entry_state WHERE isLocalDirty = 1) " +
            "OR EXISTS (SELECT 1 FROM feed_sources WHERE isLocalDirty = 1) " +
            "OR EXISTS (SELECT 1 FROM collection_entries WHERE isLocalDirty = 1) " +
            "OR EXISTS (SELECT 1 FROM collection_generators WHERE isLocalDirty = 1) " +
            "OR EXISTS (SELECT 1 FROM consumption_log WHERE isLocalDirty = 1) " +
            "OR EXISTS (SELECT 1 FROM comparisons WHERE isLocalDirty = 1) " +
            "OR EXISTS (SELECT 1 FROM sync_tombstones WHERE isLocalDirty = 1) " +
            "OR EXISTS (SELECT 1 FROM boards WHERE isLocalDirty = 1) " +
            "OR EXISTS (SELECT 1 FROM boards WHERE isSnapshotDirty = 1) " +
            "OR EXISTS (SELECT 1 FROM board_item_states WHERE isLocalDirty = 1) " +
            "OR EXISTS (SELECT 1 FROM feed_links WHERE is_local_dirty = 1) " +
            "OR EXISTS (SELECT 1 FROM entry_links WHERE is_local_dirty = 1) " +
            "OR EXISTS (SELECT 1 FROM rebroadcast_links WHERE is_local_dirty = 1) " +
            "OR EXISTS (SELECT 1 FROM rebroadcast_cues WHERE is_local_dirty = 1) " +
            "THEN 1 ELSE 0 END"
    )
    suspend fun hasAnyLocalDirtyRowsRaw(): Int

    // --- Tombstones & Local Sync Flags ---

    @Query("SELECT * FROM sync_tombstones") suspend fun getAllTombstones(): List<TombstoneEntity>

    @Query("SELECT naturalKey FROM sync_tombstones WHERE entityType = :entityType")
    suspend fun getTombstoneNaturalKeysByType(entityType: String): List<String>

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
        "DELETE FROM sync_tombstones " +
            "WHERE entityType = :entityType AND naturalKey IN (:naturalKeys)"
    )
    suspend fun deleteTombstonesByTypeAndKeys(entityType: String, naturalKeys: List<String>)

    @Query("SELECT flagValue FROM local_sync_flags WHERE flagKey = :key LIMIT 1")
    suspend fun getLocalSyncFlag(key: String): String?

    @Query("SELECT flagKey FROM local_sync_flags WHERE flagKey IN (:keys)")
    suspend fun getPresentLocalSyncFlags(keys: List<String>): List<String>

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

    @Query("SELECT DISTINCT entryId FROM consumption_log WHERE entryId IN (:entryIds)")
    suspend fun getLogEntryIdsIn(entryIds: List<String>): List<String>

    @Query(
        "SELECT DISTINCT ce.entryId FROM collection_entries ce " +
            "INNER JOIN collection_specs cs ON cs.collectionId = ce.collectionId " +
            "WHERE ce.entryId IN (:entryIds) AND cs.role IN ('list', 'want')"
    )
    suspend fun getManualOrWantMemberEntryIdsIn(entryIds: List<String>): List<String>

    @Query(
        "SELECT DISTINCT currentEntryId FROM collection_generators " +
            "WHERE currentEntryId IS NOT NULL AND currentEntryId IN (:entryIds)"
    )
    suspend fun getGeneratorCurrentEntryIdsIn(entryIds: List<String>): List<String>

    @Query("SELECT id, scopeCollectionId, orderingJson FROM comparisons")
    suspend fun getAllComparisonCatalogRefs(): List<ComparisonCatalogRefRow>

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
            "AND (e.url IS NULL OR (" +
            "LOWER(TRIM(e.url)) NOT LIKE 'localpdf://%' " +
            "AND LOWER(TRIM(e.url)) NOT LIKE 'localepub://%'" +
            ")) " +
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

    @Query(
        "SELECT * FROM collection_entries " +
            "WHERE isLocalDirty = 1 AND collectionId = :collectionId AND entryId IN (:entryIds)"
    )
    suspend fun getDirtyMembershipsForCollection(
        collectionId: String,
        entryIds: List<String>,
    ): List<CollectionEntryEntity>

    @Query(
        "SELECT * FROM collection_entries " +
            "WHERE isLocalDirty = 1 AND entryId = :entryId AND collectionId IN (:collectionIds)"
    )
    suspend fun getDirtyMembershipsForEntry(
        entryId: String,
        collectionIds: List<String>,
    ): List<CollectionEntryEntity>

    @Query(
        "SELECT EXISTS(" +
            "SELECT 1 FROM feed_sources WHERE isActive = 1 AND autoDownloadEpisodes = 1" +
            ")"
    )
    suspend fun hasActiveAutoDownloadFeed(): Boolean

    @Query(
        "SELECT EXISTS(" +
            "SELECT 1 FROM feed_sources " +
            "WHERE isActive = 1 AND autoDownloadEpisodes = 1 AND collectionId IN (:collectionIds)" +
            ")"
    )
    suspend fun hasAnyActiveAutoDownloadFeedIn(collectionIds: List<String>): Boolean

    @Query(
        "SELECT EXISTS(" +
            "SELECT 1 FROM entries e " +
            "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
            "WHERE e.id IN (:entryIds) AND (" +
            "LOWER(e.kind) = 'podcast_episode' " +
            "OR LOWER(COALESCE(ec.contentType, '')) = 'audio' " +
            "OR (ec.audioUrl IS NOT NULL AND TRIM(ec.audioUrl) != '')" +
            "))"
    )
    suspend fun hasAnyAudioEntryIn(entryIds: List<String>): Boolean

    @Query(
        "UPDATE collection_entries SET isLocalDirty = 0 " +
            "WHERE isLocalDirty = 1 AND collectionId = :collectionId AND entryId IN (:entryIds)"
    )
    suspend fun clearMembershipsDirtyForCollection(collectionId: String, entryIds: List<String>)

    @Query(
        "UPDATE collection_entries SET isLocalDirty = 0 " +
            "WHERE isLocalDirty = 1 AND entryId = :entryId AND collectionId IN (:collectionIds)"
    )
    suspend fun clearMembershipsDirtyForEntry(entryId: String, collectionIds: List<String>)

    @Query(
        "UPDATE sync_tombstones SET isLocalDirty = 0 " +
            "WHERE isLocalDirty = 1 AND entityType = :entityType AND naturalKey IN (:naturalKeys)"
    )
    suspend fun clearTombstonesDirtyByTypeAndKeys(entityType: String, naturalKeys: List<String>)

    @Query(
        "DELETE FROM collection_entries " +
            "WHERE collectionId = :collectionId AND entryId IN (:entryIds)"
    )
    suspend fun deleteCollectionEntriesForCollection(collectionId: String, entryIds: List<String>)

    @Query(
        "DELETE FROM collection_entries " +
            "WHERE entryId = :entryId AND collectionId IN (:collectionIds)"
    )
    suspend fun deleteCollectionEntriesForEntry(entryId: String, collectionIds: List<String>)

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
            "WHERE isLocalDirty = 0 AND collectionId = :collectionId AND entryId IN (:entryIds)"
    )
    suspend fun markMembershipsDirtyForCollection(collectionId: String, entryIds: List<String>)

    @Query(
        "UPDATE collection_entries SET isLocalDirty = 1 " +
            "WHERE isLocalDirty = 0 AND entryId = :entryId AND collectionId IN (:collectionIds)"
    )
    suspend fun markMembershipsDirtyForEntry(entryId: String, collectionIds: List<String>)

    @Query("UPDATE consumption_log SET isLocalDirty = 1 WHERE id IN (:logIds)")
    suspend fun markConsumptionLogsDirty(logIds: List<String>)

    @Query("UPDATE comparisons SET isLocalDirty = 1 WHERE id IN (:comparisonIds)")
    suspend fun markComparisonsDirty(comparisonIds: List<String>)

    @Query(
        "UPDATE sync_tombstones SET isLocalDirty = 1 " +
            "WHERE isLocalDirty = 0 AND entityType = :entityType AND naturalKey IN (:naturalKeys)"
    )
    suspend fun markTombstonesDirtyByTypeAndKeys(entityType: String, naturalKeys: List<String>)

    @Query("UPDATE boards SET isLocalDirty = 1 WHERE id IN (:boardIds)")
    suspend fun markBoardsDirty(boardIds: List<String>)

    @Query("UPDATE boards SET isSnapshotDirty = 1 WHERE id IN (:boardIds)")
    suspend fun markBoardSnapshotsDirty(boardIds: List<String>)

    @Transaction suspend fun <T> executeInTransaction(block: suspend () -> T): T = block()

    suspend fun <T> executeInReadTransaction(block: suspend () -> T): T =
        executeInTransaction(block)
}

data class CollectionEntryKeyRow(
    val collectionId: String,
    val entryId: String,
)

data class ComparisonCatalogRefRow(
    val id: String,
    val scopeCollectionId: String?,
    val orderingJson: String,
)

data class AntiEntropyDigestStampRow(
    val entriesStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val feedsStamp: Long,
    val hasDirtyMemberOrEntryTombstone: Boolean,
    val hasDirtyCollectionEntries: Boolean = false,
    val hasDirtyEntries: Boolean = false,
) {
    val hasDirtyMembershipInputs: Boolean
        get() = hasDirtyCollectionEntries || hasDirtyEntries
}
