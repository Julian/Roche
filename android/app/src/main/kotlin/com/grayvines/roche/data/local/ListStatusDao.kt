package com.grayvines.roche.data.local

import androidx.room3.Dao
import androidx.room3.Query

@Dao
interface ListStatusDao {
    // --- Entry Status & Overview Helpers ---

    @Query(
        "SELECT EXISTS(SELECT 1 FROM entries e " +
            "WHERE e.id = :entryId AND $ACTIVE_ENTRY_WHERE AND $ENGAGED_ENTRY_EXISTS_EXPR)"
    )
    suspend fun hasEngagedStatusForEntry(entryId: String): Boolean

    @Query(
        "SELECT e.id FROM entries e " +
            "WHERE e.id IN (:ids) AND $ACTIVE_ENTRY_WHERE " +
            "AND $LIST_STATUS_FILTER_PREDICATE"
    )
    suspend fun filterEntryIdsByStatus(
        ids: List<String>,
        statusMode: String,
        comparedJson: String?,
    ): List<String>

    @Query(
        "$ENGAGED_ENTRY_IDS_CTE" +
            "SELECT e.kind AS kind, COUNT(*) AS count " +
            "FROM engaged_ids g " +
            "CROSS JOIN entries e ON e.id = g.id " +
            "WHERE $ACTIVE_ENTRY_WHERE " +
            "GROUP BY e.kind"
    )
    suspend fun getEngagedEntryCountsByKind(comparedJson: String?): List<KindCountRow>

    @Query(
        "SELECT e.id AS id, e.kind AS kind FROM entries e WHERE e.id IN (:ids) AND $ACTIVE_ENTRY_WHERE"
    )
    suspend fun getActiveEntryKindsByIds(ids: List<String>): List<EntryKindRow>

    @Query(
        "SELECT e.id AS id, e.kind AS kind, e.title AS title FROM entries e " +
            "WHERE e.id IN (:ids) AND e.kind = :kind AND $ACTIVE_ENTRY_WHERE"
    )
    suspend fun getActiveKindStubsByIds(
        kind: String,
        ids: List<String>,
    ): List<ComparedMemberStubRow>

    // --- Dynamic Kind List Queries ---

    @Query(
        "SELECT e.id FROM entries e " +
            "WHERE e.kind = :kind AND $ACTIVE_ENTRY_WHERE " +
            "AND $LIST_STATUS_FILTER_PREDICATE " +
            "ORDER BY $ENTRY_ORDER_BY_TITLE_ASC, e.id ASC"
    )
    suspend fun getKindEntryIdsByStatus(
        kind: String,
        statusMode: String,
        comparedJson: String?,
    ): List<String>

    @Query(
        "SELECT e.* FROM entries e " +
            "WHERE e.kind = :kind AND $ACTIVE_ENTRY_WHERE " +
            "AND $LIST_STATUS_FILTER_PREDICATE " +
            "ORDER BY $ENTRY_ORDER_BY_TITLE_ASC, e.id ASC"
    )
    suspend fun getKindEntriesByStatus(
        kind: String,
        statusMode: String,
        comparedJson: String?,
    ): List<EntryEntity>

    @Query(
        "SELECT COUNT(*) FROM entries e " +
            "WHERE e.kind = :kind AND $ACTIVE_ENTRY_WHERE " +
            "AND $LIST_STATUS_FILTER_PREDICATE"
    )
    suspend fun countKindEntriesByStatus(
        kind: String,
        statusMode: String,
        comparedJson: String?,
    ): Int

    @Query(
        "SELECT e.* FROM entries e " +
            "WHERE e.kind = :kind AND $ACTIVE_ENTRY_WHERE " +
            "AND $EXCLUDED_ENTRY_IDS_PREDICATE " +
            "AND $LIST_STATUS_FILTER_PREDICATE " +
            "ORDER BY $ENTRY_ORDER_BY_TITLE_ASC, e.id ASC LIMIT :limit OFFSET :offset"
    )
    suspend fun getKindEntriesPageByStatus(
        kind: String,
        statusMode: String,
        comparedJson: String?,
        excludedJson: String?,
        limit: Int,
        offset: Int,
    ): List<EntryEntity>

    @Query(
        "SELECT COUNT(*) FROM entries e " +
            "WHERE e.kind = :kind AND $ACTIVE_ENTRY_WHERE " +
            "AND $EXCLUDED_ENTRY_IDS_PREDICATE " +
            "AND $TITLE_ID_BEFORE_PREDICATE " +
            "AND $LIST_STATUS_FILTER_PREDICATE"
    )
    suspend fun countKindBeforeByStatus(
        kind: String,
        title: String,
        id: String,
        statusMode: String,
        comparedJson: String?,
        excludedJson: String?,
    ): Int

    @Query(
        "SELECT e.* FROM entries e " +
            "WHERE e.kind = :kind AND $ACTIVE_ENTRY_WHERE " +
            "AND $EXCLUDED_ENTRY_IDS_PREDICATE " +
            "AND $TITLE_ID_BEFORE_PREDICATE " +
            "AND $LIST_STATUS_FILTER_PREDICATE " +
            "ORDER BY $ENTRY_ORDER_BY_TITLE_DESC, e.id DESC LIMIT 1"
    )
    suspend fun getKindPrevByStatus(
        kind: String,
        title: String,
        id: String,
        statusMode: String,
        comparedJson: String?,
        excludedJson: String?,
    ): EntryEntity?

    @Query(
        "SELECT e.* FROM entries e " +
            "WHERE e.kind = :kind AND $ACTIVE_ENTRY_WHERE " +
            "AND $EXCLUDED_ENTRY_IDS_PREDICATE " +
            "AND $TITLE_ID_AFTER_PREDICATE " +
            "AND $LIST_STATUS_FILTER_PREDICATE " +
            "ORDER BY $ENTRY_ORDER_BY_TITLE_ASC, e.id ASC LIMIT 1"
    )
    suspend fun getKindNextByStatus(
        kind: String,
        title: String,
        id: String,
        statusMode: String,
        comparedJson: String?,
        excludedJson: String?,
    ): EntryEntity?

    @Query(
        "SELECT e.* FROM entries e " +
            "WHERE e.kind = :kind AND $ACTIVE_ENTRY_WHERE " +
            "AND $LIST_STATUS_FILTER_PREDICATE " +
            "ORDER BY RANDOM() LIMIT :limit"
    )
    suspend fun getRandomKindEntriesByStatus(
        kind: String,
        statusMode: String,
        comparedJson: String?,
        limit: Int,
    ): List<EntryEntity>

    @Query(
        "SELECT COUNT(*) FROM entries e " +
            "WHERE e.kind = :kind AND $ACTIVE_ENTRY_WHERE " +
            "AND $UNENGAGED_ENTRY_PREDICATE"
    )
    suspend fun countUnengagedKindEntries(kind: String, comparedJson: String?): Int

    @Query(
        "SELECT e.* FROM entries e " +
            "WHERE e.kind = :kind AND $ACTIVE_ENTRY_WHERE " +
            "AND $UNENGAGED_ENTRY_PREDICATE " +
            "ORDER BY $ENTRY_ORDER_BY_TITLE_ASC, e.id ASC LIMIT :limit OFFSET :offset"
    )
    suspend fun getUnengagedKindEntriesPage(
        kind: String,
        comparedJson: String?,
        limit: Int,
        offset: Int,
    ): List<EntryEntity>

    @Query(
        "$ENGAGED_NO_COMPARED_IDS_CTE, " +
            "ranked AS (" +
            "SELECT e.id AS id, e.kind AS kind, e.thumbnailUrl AS thumbnailUrl, " +
            "ROW_NUMBER() OVER (PARTITION BY e.kind ORDER BY e.id ASC) AS rn " +
            "FROM engaged_ids g " +
            "CROSS JOIN entries e ON e.id = g.id " +
            "WHERE $ACTIVE_ENTRY_WHERE " +
            "AND e.thumbnailUrl IS NOT NULL AND e.thumbnailUrl != ''" +
            ") " +
            "SELECT id, kind, thumbnailUrl FROM ranked WHERE rn <= :limitPerKind"
    )
    suspend fun getAllKindsEngagedThumbs(limitPerKind: Int): List<EntryThumbnailRow>

    @Query(
        "WITH consumed_ids(id) AS (" +
            "SELECT DISTINCT entryId FROM consumption_log WHERE status = 'consumed'" +
            "), " +
            "ranked AS (" +
            "SELECT e.id AS id, e.kind AS kind, e.thumbnailUrl AS thumbnailUrl, " +
            "ROW_NUMBER() OVER (PARTITION BY e.kind ORDER BY e.id ASC) AS rn " +
            "FROM consumed_ids c " +
            "CROSS JOIN entries e ON e.id = c.id " +
            "WHERE $ACTIVE_ENTRY_WHERE " +
            "AND e.thumbnailUrl IS NOT NULL AND e.thumbnailUrl != ''" +
            ") " +
            "SELECT id, kind, thumbnailUrl FROM ranked WHERE rn <= :limitPerKind"
    )
    suspend fun getAllKindsConsumedThumbs(limitPerKind: Int): List<EntryThumbnailRow>

    // --- Manual / Generator Collection Queries ---

    @Query(
        "SELECT e.id FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND $LIST_STATUS_FILTER_PREDICATE " +
            "ORDER BY ce.addedAt DESC, ce.entryId DESC"
    )
    suspend fun getColMemberIdsByStatus(
        collectionId: String,
        statusMode: String,
        comparedJson: String?,
    ): List<String>

    @Query(
        "SELECT e.*, ce.addedAt AS addedAt FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND $LIST_STATUS_FILTER_PREDICATE " +
            "ORDER BY ce.addedAt DESC, ce.entryId DESC"
    )
    suspend fun getColEntriesWithAdded(
        collectionId: String,
        statusMode: String,
        comparedJson: String?,
    ): List<EntryWithAddedAt>

    @Query(
        "SELECT e.kind AS kind, COUNT(*) AS count " +
            "FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND $LIST_STATUS_FILTER_PREDICATE " +
            "GROUP BY e.kind ORDER BY count DESC, e.kind ASC"
    )
    suspend fun getColKindCountsByStatus(
        collectionId: String,
        statusMode: String,
        comparedJson: String?,
    ): List<KindCountRow>

    @Query(
        "SELECT COUNT(*) FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND $LIST_STATUS_FILTER_PREDICATE"
    )
    suspend fun countColMembersByStatus(
        collectionId: String,
        statusMode: String,
        comparedJson: String?,
    ): Int

    @Query(
        "SELECT e.id AS id, e.kind AS kind, e.title AS title FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND ce.entryId IN (:ids) " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND $LIST_STATUS_FILTER_PREDICATE"
    )
    suspend fun getColStubsByStatus(
        collectionId: String,
        ids: List<String>,
        statusMode: String,
        comparedJson: String?,
    ): List<ComparedMemberStubRow>

    @Query(
        "SELECT e.* FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND ce.entryId IN (:ids) " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND $LIST_STATUS_FILTER_PREDICATE"
    )
    suspend fun getColMembersByStatus(
        collectionId: String,
        ids: List<String>,
        statusMode: String,
        comparedJson: String?,
    ): List<EntryEntity>

    @Query(
        "SELECT COUNT(*) FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND $COLLECTION_EXCLUDED_ENTRY_IDS_PREDICATE " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND (:kindsJson IS NULL OR e.kind IN (SELECT value FROM json_each(:kindsJson))) " +
            "AND $LIST_STATUS_FILTER_PREDICATE"
    )
    suspend fun countColByKindsStatus(
        collectionId: String,
        statusMode: String,
        comparedJson: String?,
        kindsJson: String?,
        excludedJson: String?,
    ): Int

    @Query(
        "SELECT e.* FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND $COLLECTION_EXCLUDED_ENTRY_IDS_PREDICATE " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND (:kindsJson IS NULL OR e.kind IN (SELECT value FROM json_each(:kindsJson))) " +
            "AND $LIST_STATUS_FILTER_PREDICATE " +
            "ORDER BY $ENTRY_ORDER_BY_TITLE_ASC, e.id ASC LIMIT :limit OFFSET :offset"
    )
    suspend fun getColPageByStatus(
        collectionId: String,
        statusMode: String,
        comparedJson: String?,
        kindsJson: String?,
        excludedJson: String?,
        limit: Int,
        offset: Int,
    ): List<EntryEntity>

    @Query(
        "SELECT COUNT(*) FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND $COLLECTION_EXCLUDED_ENTRY_IDS_PREDICATE " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND $TITLE_ID_BEFORE_PREDICATE " +
            "AND $LIST_STATUS_FILTER_PREDICATE"
    )
    suspend fun countColBeforeByStatus(
        collectionId: String,
        title: String,
        id: String,
        statusMode: String,
        comparedJson: String?,
        excludedJson: String?,
    ): Int

    @Query(
        "SELECT e.* FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND $COLLECTION_EXCLUDED_ENTRY_IDS_PREDICATE " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND $LIST_STATUS_FILTER_PREDICATE " +
            "AND $TITLE_ID_BEFORE_PREDICATE " +
            "ORDER BY $ENTRY_ORDER_BY_TITLE_DESC, e.id DESC LIMIT 1"
    )
    suspend fun getColPrevByStatus(
        collectionId: String,
        title: String,
        id: String,
        statusMode: String,
        comparedJson: String?,
        excludedJson: String?,
    ): EntryEntity?

    @Query(
        "SELECT e.* FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND $COLLECTION_EXCLUDED_ENTRY_IDS_PREDICATE " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND $LIST_STATUS_FILTER_PREDICATE " +
            "AND $TITLE_ID_AFTER_PREDICATE " +
            "ORDER BY $ENTRY_ORDER_BY_TITLE_ASC, e.id ASC LIMIT 1"
    )
    suspend fun getColNextByStatus(
        collectionId: String,
        title: String,
        id: String,
        statusMode: String,
        comparedJson: String?,
        excludedJson: String?,
    ): EntryEntity?

    @Query(
        "SELECT e.* FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND $LIST_STATUS_FILTER_PREDICATE " +
            "ORDER BY RANDOM() LIMIT :limit"
    )
    suspend fun getRandomColByStatus(
        collectionId: String,
        statusMode: String,
        comparedJson: String?,
        limit: Int,
    ): List<EntryEntity>

    @Query(
        "SELECT COUNT(*) FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND (:kindsJson IS NULL OR e.kind IN (SELECT value FROM json_each(:kindsJson))) " +
            "AND $UNENGAGED_ENTRY_PREDICATE"
    )
    suspend fun countUnengagedCol(
        collectionId: String,
        comparedJson: String?,
        kindsJson: String?,
    ): Int

    @Query(
        "SELECT e.* FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND (:kindsJson IS NULL OR e.kind IN (SELECT value FROM json_each(:kindsJson))) " +
            "AND $UNENGAGED_ENTRY_PREDICATE " +
            "ORDER BY $ENTRY_ORDER_BY_TITLE_ASC, e.id ASC LIMIT :limit OFFSET :offset"
    )
    suspend fun getUnengagedColPage(
        collectionId: String,
        comparedJson: String?,
        kindsJson: String?,
        limit: Int,
        offset: Int,
    ): List<EntryEntity>

    @Query(
        "SELECT e.id AS id, e.kind AS kind, e.thumbnailUrl AS thumbnailUrl " +
            "FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND e.thumbnailUrl IS NOT NULL AND e.thumbnailUrl != '' " +
            "AND $ENGAGED_ENTRY_EXISTS_EXPR " +
            "ORDER BY ce.entryId ASC LIMIT :limit"
    )
    suspend fun getColEngagedThumbs(
        collectionId: String,
        limit: Int,
    ): List<EntryThumbnailRow>
}
