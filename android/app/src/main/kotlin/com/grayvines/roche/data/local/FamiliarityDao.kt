package com.grayvines.roche.data.local

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query

data class TableRevisionPair(
    val tableName: String,
    val revision: Long,
)

data class DirectFamiliarityAggRow(
    val entryId: String,
    val playCount: Int,
    val lastConsumedTs: String?,
)

data class EntryTimestampRow(
    val entryId: String,
    val ts: String?,
)

data class AlbumTrackPlayRow(
    val albumId: String,
    val trackId: String,
    val ts: String?,
)

data class AlbumCompletionMetaRow(
    val albumId: String,
    val title: String,
    val metadataJson: String,
    val linkedChildSongCount: Int,
)

@Dao
interface FamiliarityDao {
    @Query(
        "SELECT tableName, revision FROM table_revisions " +
            "WHERE tableName IN ('consumption_log', 'entries', 'collection_entries')"
    )
    suspend fun getFamiliarityTableRevisions(): List<TableRevisionPair>

    @Query("SELECT * FROM entry_familiarity_cache_meta WHERE cacheScope = :scope LIMIT 1")
    suspend fun getFamiliarityMeta(scope: String): EntryFamiliarityCacheMetaEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFamiliarityMeta(meta: EntryFamiliarityCacheMetaEntity)

    @Query("DELETE FROM entry_familiarity_cache WHERE entryKind = :kind")
    suspend fun deleteFamiliarityByKind(kind: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFamiliarityEntries(entries: List<EntryFamiliarityCacheEntity>)

    @Query(
        "SELECT * FROM entry_familiarity_cache " +
            "WHERE entryKind IN (:kinds) AND entryId IN (:ids)"
    )
    suspend fun getFamiliarityByIdsAndKinds(
        ids: List<String>,
        kinds: List<String>,
    ): List<EntryFamiliarityCacheEntity>

    @Query("SELECT * FROM entry_familiarity_cache WHERE entryKind IN (:kinds)")
    suspend fun getFamiliarityByKinds(kinds: List<String>): List<EntryFamiliarityCacheEntity>

    @Query(
        "SELECT fc.entryId FROM entry_familiarity_cache fc " +
            "CROSS JOIN entries e ON e.id = fc.entryId " +
            "WHERE fc.entryKind = :kind " +
            "AND e.kind = :kind " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND (:comparedJson IS NULL OR fc.entryId NOT IN (SELECT value FROM json_each(:comparedJson))) " +
            "AND $LIST_STATUS_FILTER_PREDICATE " +
            "ORDER BY fc.playCount DESC, fc.lastConsumedMs DESC, fc.entryId ASC " +
            "LIMIT :limit"
    )
    suspend fun getTopFamiliarIdsByKind(
        kind: String,
        statusMode: String,
        comparedJson: String?,
        limit: Int,
    ): List<String>

    @Query(
        "SELECT fc.entryId FROM entry_familiarity_cache fc " +
            "CROSS JOIN entries e ON e.id = fc.entryId " +
            "WHERE fc.entryKind = :kind " +
            "AND fc.lastConsumedMs IS NOT NULL " +
            "AND e.kind = :kind " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND (:comparedJson IS NULL OR fc.entryId NOT IN (SELECT value FROM json_each(:comparedJson))) " +
            "AND $LIST_STATUS_FILTER_PREDICATE " +
            "ORDER BY fc.lastConsumedMs DESC, fc.entryId ASC " +
            "LIMIT :limit"
    )
    suspend fun getTopRecentFamiliarIdsByKind(
        kind: String,
        statusMode: String,
        comparedJson: String?,
        limit: Int,
    ): List<String>

    @Query(
        "SELECT fc.entryId FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "CROSS JOIN entry_familiarity_cache fc ON fc.entryId = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND fc.entryKind IN (:kinds) " +
            "AND e.kind = fc.entryKind " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND (:comparedJson IS NULL OR fc.entryId NOT IN (SELECT value FROM json_each(:comparedJson))) " +
            "AND $LIST_STATUS_FILTER_PREDICATE " +
            "ORDER BY fc.playCount DESC, fc.lastConsumedMs DESC, fc.entryId ASC " +
            "LIMIT :limit"
    )
    suspend fun getTopFamiliarIdsInCollection(
        collectionId: String,
        kinds: List<String>,
        statusMode: String,
        comparedJson: String?,
        limit: Int,
    ): List<String>

    @Query(
        "SELECT fc.entryId FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "CROSS JOIN entry_familiarity_cache fc ON fc.entryId = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND fc.entryKind IN (:kinds) " +
            "AND fc.lastConsumedMs IS NOT NULL " +
            "AND e.kind = fc.entryKind " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND (:comparedJson IS NULL OR fc.entryId NOT IN (SELECT value FROM json_each(:comparedJson))) " +
            "AND $LIST_STATUS_FILTER_PREDICATE " +
            "ORDER BY fc.lastConsumedMs DESC, fc.entryId ASC " +
            "LIMIT :limit"
    )
    suspend fun getTopRecentFamiliarIdsInCollection(
        collectionId: String,
        kinds: List<String>,
        statusMode: String,
        comparedJson: String?,
        limit: Int,
    ): List<String>

    @Query(
        "SELECT agg.entryId AS entryId, agg.playCount AS playCount, agg.lastConsumedTs AS lastConsumedTs " +
            "FROM (" +
            "SELECT cl.entryId AS entryId, COUNT(*) AS playCount, " +
            "MAX(strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts)) AS lastConsumedTs " +
            "FROM consumption_log cl " +
            "WHERE cl.status = 'consumed' " +
            "GROUP BY cl.entryId" +
            ") agg " +
            "CROSS JOIN entries e ON e.id = agg.entryId " +
            "WHERE e.kind = 'song' AND $ACTIVE_ENTRY_WHERE"
    )
    suspend fun getDirectSongConsumedAgg(): List<DirectFamiliarityAggRow>

    @Query(
        "SELECT e.id AS entryId, COUNT(*) AS playCount, " +
            "MAX(strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts)) AS lastConsumedTs " +
            "FROM entries e " +
            "CROSS JOIN consumption_log cl ON cl.entryId = e.id " +
            "WHERE e.kind = :kind AND $ACTIVE_ENTRY_WHERE AND cl.status = 'consumed' " +
            "GROUP BY e.id"
    )
    suspend fun getDirectConsumedAggByKind(kind: String): List<DirectFamiliarityAggRow>

    @Query(
        "SELECT e.id AS entryId, strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts) AS ts " +
            "FROM entries e " +
            "CROSS JOIN consumption_log cl ON cl.entryId = e.id " +
            "WHERE e.kind = 'album' AND $ACTIVE_ENTRY_WHERE AND cl.status = 'consumed'"
    )
    suspend fun getDirectAlbumConsumedTimestamps(): List<EntryTimestampRow>

    @Query(
        "SELECT ce.collectionId AS albumId, ce.entryId AS trackId, " +
            "strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts) AS ts " +
            "FROM entries alb " +
            "CROSS JOIN collection_entries ce ON ce.collectionId = alb.id " +
            "CROSS JOIN entries s ON s.id = ce.entryId " +
            "CROSS JOIN consumption_log cl ON cl.entryId = s.id " +
            "WHERE alb.kind = 'album' AND COALESCE(alb.mergedIntoId, '') = '' " +
            "AND s.kind = 'song' AND COALESCE(s.mergedIntoId, '') = '' " +
            "AND cl.status = 'consumed'"
    )
    suspend fun getAlbumChildSongConsumedPlays(): List<AlbumTrackPlayRow>

    @Query(
        "SELECT e.id AS albumId, e.title AS title, e.metadataJson AS metadataJson, " +
            "(SELECT COUNT(*) FROM collection_entries ce " +
            "CROSS JOIN entries s ON s.id = ce.entryId " +
            "WHERE ce.collectionId = e.id AND s.kind = 'song' " +
            "AND COALESCE(s.mergedIntoId, '') = '') AS linkedChildSongCount " +
            "FROM entries e " +
            "WHERE e.id IN (:ids) AND $ACTIVE_ENTRY_WHERE"
    )
    suspend fun getAlbumMetadataForIds(ids: List<String>): List<AlbumCompletionMetaRow>

    @Query(
        "SELECT e.id AS albumId, e.title AS title, e.metadataJson AS metadataJson, " +
            "(SELECT COUNT(*) FROM collection_entries ce " +
            "CROSS JOIN entries s ON s.id = ce.entryId " +
            "WHERE ce.collectionId = e.id AND s.kind = 'song' " +
            "AND COALESCE(s.mergedIntoId, '') = '') AS linkedChildSongCount " +
            "FROM entries e " +
            "WHERE e.id = :albumId AND e.kind = 'album' AND $ACTIVE_ENTRY_WHERE LIMIT 1"
    )
    suspend fun getAlbumMetadataById(albumId: String): AlbumCompletionMetaRow?

    @Query(
        "SELECT strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts) " +
            "FROM consumption_log cl " +
            "WHERE cl.entryId = :entryId AND cl.status = 'consumed'"
    )
    suspend fun getDirectConsumedTimestampsForEntry(entryId: String): List<String?>

    @Query(
        "SELECT ce.collectionId AS albumId, ce.entryId AS trackId, " +
            "strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts) AS ts " +
            "FROM collection_entries ce " +
            "CROSS JOIN entries s ON s.id = ce.entryId " +
            "CROSS JOIN consumption_log cl ON cl.entryId = s.id " +
            "WHERE ce.collectionId = :albumId AND s.kind = 'song' " +
            "AND COALESCE(s.mergedIntoId, '') = '' AND cl.status = 'consumed'"
    )
    suspend fun getChildSongConsumedPlaysForAlbum(albumId: String): List<AlbumTrackPlayRow>
}
