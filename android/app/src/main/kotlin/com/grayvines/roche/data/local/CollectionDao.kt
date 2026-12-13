@file:Suppress("TooManyFunctions", "StringLiteralDuplication")

package com.grayvines.roche.data.local

import androidx.room3.Dao
import androidx.room3.Embedded
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Transaction
import androidx.room3.Update
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID

private const val CONSUMED_FILTER_PREDICATE = "(:consumedOnly = 0 OR $CONSUMED_LOG_EXISTS_EXPR)"

@Dao
interface CollectionDao {
    // --- Collection Specs ---

    @Query("SELECT * FROM collection_specs")
    suspend fun getAllCollectionSpecs(): List<CollectionSpecEntity>

    @Query("SELECT * FROM collection_specs WHERE collectionId = :id LIMIT 1")
    suspend fun getCollectionSpecById(id: String): CollectionSpecEntity?

    @Query("SELECT * FROM collection_specs WHERE LOWER(slug) = LOWER(:slug) LIMIT 1")
    suspend fun getCollectionSpecBySlug(slug: String): CollectionSpecEntity?

    @Query(
        "SELECT collectionId FROM collection_specs " +
            "WHERE (slug = :slug OR LOWER(slug) = LOWER(:slug)) " +
            "AND collectionId != :excludeId LIMIT 1"
    )
    suspend fun findOtherCollectionIdBySlug(slug: String, excludeId: String): String?

    @Query(
        "SELECT e.id FROM collection_specs cs " +
            "CROSS JOIN entries e ON e.id = cs.collectionId " +
            "WHERE e.mergedIntoId IS NULL AND cs.role IN ('list', 'want', 'system') " +
            "AND (e.title LIKE :likePattern ESCAPE '\\' " +
            "OR COALESCE(cs.slug, '') LIKE :likePattern ESCAPE '\\') " +
            "ORDER BY e.title COLLATE NOCASE ASC LIMIT :limit"
    )
    suspend fun searchCollectionIdsByTitle(
        likePattern: String,
        limit: Int = DEFAULT_EXTRA_SEARCH_LIMIT,
    ): List<String>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertCollectionSpecIgnore(spec: CollectionSpecEntity): Long

    @Update suspend fun updateCollectionSpec(spec: CollectionSpecEntity)

    @Transaction
    suspend fun upsertCollectionSpec(spec: CollectionSpecEntity) {
        val cleanSlug = spec.slug?.trim()?.takeIf { it.isNotEmpty() }
        val cleanRule = spec.ruleJson?.trim()?.takeIf { it.isNotEmpty() }
        val hasConflictingOwner =
            cleanSlug != null && findOtherCollectionIdBySlug(cleanSlug, spec.collectionId) != null
        val safeSlug = if (hasConflictingOwner) null else cleanSlug
        val safeSpec = spec.copy(slug = safeSlug, ruleJson = cleanRule)
        if (insertCollectionSpecIgnore(safeSpec) == -1L) {
            updateCollectionSpec(safeSpec)
        }
    }

    @Transaction
    suspend fun upsertCollectionSpecs(specs: List<CollectionSpecEntity>) {
        for (spec in specs) {
            upsertCollectionSpec(spec)
        }
    }

    @Query("DELETE FROM collection_specs WHERE collectionId = :collectionId")
    suspend fun deleteCollectionSpec(collectionId: String)

    @Query(
        "DELETE FROM collection_specs " +
            "WHERE collectionId = :dupId AND ruleJson IS NULL AND role IN ('list', 'want')"
    )
    suspend fun deleteManualCollectionSpec(dupId: String)

    // --- Collection Entries ---

    @Query(
        "SELECT COUNT(*) FROM collection_entries " +
            "WHERE collectionId = :collectionId AND entryId = :entryId"
    )
    suspend fun hasCollectionMembership(collectionId: String, entryId: String): Int

    @Query("UPDATE collection_entries SET isLocalDirty = 1 WHERE entryId IN (:ids)")
    suspend fun markMembershipsDirtyForEntries(ids: List<String>)

    @Query("SELECT * FROM collection_entries")
    suspend fun getAllCollectionEntries(): List<CollectionEntryEntity>

    @Query("SELECT * FROM collection_entries WHERE isLocalDirty = 1")
    suspend fun getDirtyCollectionEntries(): List<CollectionEntryEntity>

    @Query("SELECT * FROM collection_entries WHERE isLocalDirty = 1 ORDER BY hlc ASC LIMIT :limit")
    suspend fun getDirtyMembershipsPage(limit: Int): List<CollectionEntryEntity>

    @Query(
        "SELECT * FROM collection_entries " +
            "WHERE entryId IN (:entryIds) AND +isLocalDirty = 0 LIMIT :limit"
    )
    suspend fun getCleanMembershipsForEntries(
        entryIds: List<String>,
        limit: Int,
    ): List<CollectionEntryEntity>

    @Query("SELECT * FROM collection_entries WHERE collectionId IN (:collectionIds)")
    suspend fun getMembershipsByColIds(collectionIds: List<String>): List<CollectionEntryEntity>

    @Query("SELECT * FROM collection_entries WHERE entryId IN (:entryIds)")
    suspend fun getMembershipsByEntryIds(entryIds: List<String>): List<CollectionEntryEntity>

    @Query("SELECT DISTINCT collectionId FROM collection_entries")
    suspend fun getDistinctCollectionParents(): List<String>

    @Query(
        "SELECT * FROM collection_entries WHERE collectionId = :entryId " +
            "UNION " +
            "SELECT * FROM collection_entries WHERE entryId = :entryId"
    )
    suspend fun getMembershipsInvolvingEntry(entryId: String): List<CollectionEntryEntity>

    @Query(
        "SELECT * FROM collection_entries WHERE collectionId = :collectionId " +
            "ORDER BY COALESCE(position, 1e12) ASC, addedAt ASC, entryId ASC"
    )
    suspend fun getCollectionMemberships(collectionId: String): List<CollectionEntryEntity>

    @Query(
        "SELECT * FROM collection_entries " +
            "WHERE collectionId = :collectionId AND entryId = :entryId LIMIT 1"
    )
    suspend fun getCollectionEntry(collectionId: String, entryId: String): CollectionEntryEntity?

    @Query("SELECT * FROM collection_entries WHERE entryId = :entryId")
    suspend fun getCollectionEntriesForEntry(entryId: String): List<CollectionEntryEntity>

    @Query(
        "SELECT ce.collectionId AS collectionId, " +
            "COUNT(*) AS totalCount, " +
            "SUM(CASE WHEN EXISTS (" +
            "SELECT 1 FROM consumption_log cl " +
            "WHERE cl.entryId = ce.entryId AND cl.status = 'consumed'" +
            ") THEN 1 ELSE 0 END) AS consumedCount, " +
            "SUM(CASE WHEN NOT EXISTS (" +
            "SELECT 1 FROM consumption_log cl " +
            "WHERE cl.entryId = ce.entryId AND cl.status = 'consumed'" +
            ") AND EXISTS (" +
            "SELECT 1 FROM consumption_log cl2 " +
            "WHERE cl2.entryId = ce.entryId AND cl2.status = 'abandoned'" +
            ") THEN 1 ELSE 0 END) AS abandonedCount " +
            "FROM collection_specs cs " +
            "CROSS JOIN collection_entries ce ON ce.collectionId = cs.collectionId " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE cs.role NOT IN ('feed', 'tag') " +
            "AND (cs.ruleJson IS NULL OR TRIM(cs.ruleJson) = '') " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "GROUP BY ce.collectionId"
    )
    suspend fun getManualCollectionAggregates(): List<CollectionAggregateRow>

    @Query(
        "SELECT ce.collectionId AS collectionId, " +
            "ce.entryId AS entryId, " +
            "e.url AS entryUrl, " +
            "ce.isLocalDirty AS isMembershipDirty, " +
            "c.isLocalDirty AS isCollectionDirty " +
            "FROM collection_entries ce " +
            "INNER JOIN collection_specs cs ON cs.collectionId = ce.collectionId " +
            "INNER JOIN entries c ON c.id = ce.collectionId " +
            "INNER JOIN entries e ON e.id = ce.entryId " +
            "WHERE cs.role IN ('list', 'want') " +
            "AND (cs.ruleJson IS NULL OR TRIM(cs.ruleJson) = '') " +
            "AND (c.mergedIntoId IS NULL OR c.mergedIntoId = '') " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "ORDER BY ce.collectionId COLLATE BINARY ASC, ce.entryId COLLATE BINARY ASC"
    )
    suspend fun getSyncManualMemberships(): List<SyncCollectionMembershipDigestRow>

    @Query(
        "SELECT e.* FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND $CONSUMED_FILTER_PREDICATE " +
            "ORDER BY LOWER(e.title) ASC, e.id ASC"
    )
    suspend fun getActiveEntriesForCollection(
        collectionId: String,
        consumedOnly: Boolean = false,
    ): List<EntryEntity>

    @Query(
        "SELECT e.*, ce.addedAt AS addedAt FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND $CONSUMED_FILTER_PREDICATE " +
            "ORDER BY ce.addedAt DESC, ce.entryId DESC"
    )
    suspend fun getActiveEntriesWithAddedAt(
        collectionId: String,
        consumedOnly: Boolean = false,
    ): List<EntryWithAddedAt>

    @Query(
        "SELECT e.*, ce.addedAt AS addedAt FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND (:kindsJson IS NULL OR e.kind IN (SELECT value FROM json_each(:kindsJson))) " +
            "AND $CONSUMED_FILTER_PREDICATE " +
            "ORDER BY ce.addedAt DESC, ce.entryId DESC LIMIT :limit OFFSET :offset"
    )
    suspend fun getEntriesPageByAddedAt(
        collectionId: String,
        limit: Int,
        offset: Int = 0,
        consumedOnly: Boolean = false,
        kindsJson: String? = null,
    ): List<EntryWithAddedAt>

    // --- Parameterized Manual / Generator Collection Queries ---

    @Query(
        "SELECT e.kind AS kind, COUNT(*) AS count " +
            "FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND $CONSUMED_FILTER_PREDICATE " +
            "GROUP BY e.kind ORDER BY count DESC, e.kind ASC"
    )
    suspend fun getCollectionKindCounts(
        collectionId: String,
        consumedOnly: Boolean,
    ): List<KindCountRow>

    @Query(
        "SELECT COUNT(*) FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND $CONSUMED_FILTER_PREDICATE"
    )
    suspend fun countManualCollectionMembers(
        collectionId: String,
        consumedOnly: Boolean,
    ): Int

    @Query(
        "SELECT e.id AS id, e.kind AS kind, e.title AS title FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND ce.entryId IN (:ids) " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND $CONSUMED_FILTER_PREDICATE"
    )
    suspend fun getCollectionMemberStubsIn(
        collectionId: String,
        ids: List<String>,
        consumedOnly: Boolean,
    ): List<ComparedMemberStubRow>

    @Query(
        "SELECT e.* FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND ce.entryId IN (:ids) " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND $CONSUMED_FILTER_PREDICATE"
    )
    suspend fun getCollectionMembersIn(
        collectionId: String,
        ids: List<String>,
        consumedOnly: Boolean,
    ): List<EntryEntity>

    @Query(
        "SELECT COUNT(*) FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND $COLLECTION_EXCLUDED_ENTRY_IDS_PREDICATE " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND e.kind IN (SELECT value FROM json_each(:kindsJson)) " +
            "AND $CONSUMED_FILTER_PREDICATE"
    )
    suspend fun countCollectionEntriesByKinds(
        collectionId: String,
        consumedOnly: Boolean,
        kindsJson: String,
        excludedJson: String?,
    ): Int

    @Suppress("LongParameterList")
    @Query(
        "SELECT e.* FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND $COLLECTION_EXCLUDED_ENTRY_IDS_PREDICATE " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND (:kindsJson IS NULL OR e.kind IN (SELECT value FROM json_each(:kindsJson))) " +
            "AND $CONSUMED_FILTER_PREDICATE " +
            "ORDER BY LOWER(e.title) ASC, e.id ASC LIMIT :limit OFFSET :offset"
    )
    suspend fun getCollectionEntriesPage(
        collectionId: String,
        consumedOnly: Boolean,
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
            "AND $CONSUMED_FILTER_PREDICATE"
    )
    suspend fun countCollectionEntriesBefore(
        collectionId: String,
        title: String,
        id: String,
        consumedOnly: Boolean,
        excludedJson: String? = null,
    ): Int

    @Query(
        "SELECT e.* FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND $COLLECTION_EXCLUDED_ENTRY_IDS_PREDICATE " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND $CONSUMED_FILTER_PREDICATE " +
            "AND $TITLE_ID_BEFORE_PREDICATE " +
            "ORDER BY LOWER(e.title) DESC, e.id DESC LIMIT 1"
    )
    suspend fun getCollectionEntryPrev(
        collectionId: String,
        title: String,
        id: String,
        consumedOnly: Boolean,
        excludedJson: String?,
    ): EntryEntity?

    @Query(
        "SELECT e.* FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND $COLLECTION_EXCLUDED_ENTRY_IDS_PREDICATE " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND $CONSUMED_FILTER_PREDICATE " +
            "AND $TITLE_ID_AFTER_PREDICATE " +
            "ORDER BY LOWER(e.title) ASC, e.id ASC LIMIT 1"
    )
    suspend fun getCollectionEntryNext(
        collectionId: String,
        title: String,
        id: String,
        consumedOnly: Boolean,
        excludedJson: String?,
    ): EntryEntity?

    @Query(
        "SELECT e.* FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND $CONSUMED_FILTER_PREDICATE " +
            "ORDER BY RANDOM() LIMIT :limit"
    )
    suspend fun getRandomCollectionEntries(
        collectionId: String,
        limit: Int,
        consumedOnly: Boolean,
    ): List<EntryEntity>

    @Query(
        "SELECT e.id AS id, e.kind AS kind, e.thumbnailUrl AS thumbnailUrl " +
            "FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND e.thumbnailUrl IS NOT NULL AND e.thumbnailUrl != '' " +
            "AND $CONSUMED_FILTER_PREDICATE " +
            "ORDER BY ce.entryId ASC LIMIT :limit"
    )
    suspend fun getCollectionThumbPreviews(
        collectionId: String,
        limit: Int,
        consumedOnly: Boolean,
    ): List<EntryThumbnailRow>

    // --- System & Membership Helpers ---

    @Query(
        "SELECT ce.entryId FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = '$STARRED_COLLECTION_ID' " +
            "AND $ACTIVE_ENTRY_WHERE"
    )
    suspend fun getAllStarredEntryIds(): List<String>

    @Query(
        "SELECT DISTINCT ce.entryId FROM (" +
            "SELECT collectionId FROM collection_specs WHERE LOWER(role) = 'want' " +
            "UNION SELECT '$WANT_TO_READ_COLLECTION_ID'" +
            ") wc " +
            "CROSS JOIN collection_entries ce ON ce.collectionId = wc.collectionId " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE $ACTIVE_ENTRY_WHERE"
    )
    suspend fun getAllWantEntryIds(): List<String>

    @Query(
        "SELECT ce.entryId FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND $ACTIVE_ENTRY_WHERE"
    )
    suspend fun getActiveCollectionEntryIds(collectionId: String): List<String>

    @Query(
        "SELECT DISTINCT ce.entryId FROM collection_entries ce " +
            "LEFT JOIN collection_specs cs ON cs.collectionId = ce.collectionId " +
            "WHERE ce.entryId IN (:entryIds) " +
            "AND (ce.collectionId = '$WANT_TO_READ_COLLECTION_ID' " +
            "OR LOWER(COALESCE(cs.role, '')) = 'want')"
    )
    suspend fun getWantEntryIdsIn(entryIds: List<String>): List<String>

    @Query(
        "SELECT entryId FROM collection_entries " +
            "WHERE collectionId = '$STARRED_COLLECTION_ID' AND entryId IN (:entryIds)"
    )
    suspend fun getStarredEntryIdsIn(entryIds: List<String>): List<String>

    @Query("SELECT COUNT(*) FROM collection_entries WHERE collectionId = :collectionId")
    suspend fun countCollectionEntries(collectionId: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCollectionEntry(entry: CollectionEntryEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCollectionEntries(entries: List<CollectionEntryEntity>)

    @Query(
        "DELETE FROM collection_entries " +
            "WHERE collectionId = :collectionId AND entryId = :entryId"
    )
    suspend fun deleteCollectionEntry(collectionId: String, entryId: String)

    @Query("DELETE FROM collection_entries WHERE entryId = :dupId OR collectionId = :dupId")
    suspend fun deleteMergedDupMemberships(dupId: String)

    @Query(
        "UPDATE collection_entries SET isLocalDirty = 0 " +
            "WHERE collectionId = :collectionId AND entryId = :entryId AND hlc = :expectedHlc"
    )
    suspend fun clearMemberDirtyIfSameHlc(
        collectionId: String,
        entryId: String,
        expectedHlc: String,
    )

    @Query(
        "WITH RECURSIVE descendants(id, depth) AS (" +
            "SELECT :childId, 0 " +
            "UNION " +
            "SELECT ce.entryId, d.depth + 1 " +
            "FROM collection_entries ce " +
            "INNER JOIN descendants d ON ce.collectionId = d.id " +
            "WHERE d.depth < 64" +
            ") " +
            "SELECT CASE WHEN EXISTS (" +
            "SELECT 1 FROM descendants WHERE id = :parentId OR depth >= 64" +
            ") THEN 1 ELSE 0 END"
    )
    suspend fun hasCollectionCycleRaw(parentId: String, childId: String): Int

    @Query(
        "SELECT ce.entryId FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "WHERE ce.collectionId = :collectionId " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND NOT EXISTS (" +
            "SELECT 1 FROM consumption_log cl " +
            "WHERE cl.entryId = ce.entryId AND cl.status IN ('consumed', 'abandoned')" +
            ") ORDER BY ce.entryId ASC"
    )
    suspend fun getEligibleDrawEntryIds(collectionId: String): List<String>

    // --- Collection Generators ---

    @Query("SELECT * FROM collection_generators")
    suspend fun getAllCollectionGenerators(): List<CollectionGeneratorEntity>

    @Query("SELECT * FROM collection_generators WHERE isLocalDirty = 1")
    suspend fun getDirtyCollectionGenerators(): List<CollectionGeneratorEntity>

    @Query("SELECT * FROM collection_generators WHERE collectionId = :collectionId LIMIT 1")
    suspend fun getCollectionGenerator(collectionId: String): CollectionGeneratorEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCollectionGenerator(generator: CollectionGeneratorEntity)

    @Query("DELETE FROM collection_generators WHERE collectionId = :collectionId")
    suspend fun deleteCollectionGenerator(collectionId: String)

    @Query(
        "UPDATE collection_generators SET isLocalDirty = 0 " +
            "WHERE collectionId = :collectionId AND hlc = :expectedHlc"
    )
    suspend fun clearGeneratorDirtyIfSameHlc(collectionId: String, expectedHlc: String)
}

data class EntryWithAddedAt(
    @Embedded val entry: EntryEntity,
    val addedAt: String,
)
