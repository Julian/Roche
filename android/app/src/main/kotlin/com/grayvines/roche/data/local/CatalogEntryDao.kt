@file:Suppress("TooManyFunctions", "StringLiteralDuplication")

package com.grayvines.roche.data.local

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Transaction
import androidx.room3.Update
import com.grayvines.roche.core.canonicalizeUrlMatchKey

@Dao
interface CatalogEntryDao {
    // --- Core Entries (`entries` + FTS-safe upserts) ---

    @Query("SELECT * FROM entries") suspend fun getAllEntries(): List<EntryEntity>

    @Query("SELECT EXISTS(SELECT 1 FROM entries)") suspend fun hasAnyEntries(): Boolean

    @Query("SELECT id FROM entries") suspend fun getAllEntryIds(): List<String>

    @Query("SELECT id FROM entries WHERE id IN (:ids)")
    suspend fun getExistingEntryIdsIn(ids: List<String>): List<String>

    @Query(
        "SELECT e.* FROM entry_state es " +
            "CROSS JOIN entries e ON e.id = es.entryId " +
            "WHERE es.inboxState IN ('unread', 'dismissed', 'none')"
    )
    suspend fun getEntriesWithInboxState(): List<EntryEntity>

    @Query(
        "SELECT e.* FROM entry_state es " +
            "CROSS JOIN entries e ON e.id = es.entryId " +
            "WHERE es.inboxState IN ('unread', 'dismissed', 'none') " +
            "AND e.url IS NOT NULL AND e.url != ''"
    )
    suspend fun getInboxStateEntriesWithUrl(): List<EntryEntity>

    @Query("SELECT * FROM entries WHERE isLocalDirty = 1 ORDER BY updatedAt DESC LIMIT :limit")
    suspend fun getDirtyEntriesPage(limit: Int): List<EntryEntity>

    @Query("SELECT * FROM entries WHERE +isLocalDirty = 0 ORDER BY updatedAt DESC LIMIT :limit")
    suspend fun getCleanEntriesByUpdatedPage(limit: Int): List<EntryEntity>

    @Query("SELECT id, mergedIntoId FROM entries WHERE mergedIntoId > ''")
    suspend fun getMergedEntryRedirects(): List<MergeRedirectRow>

    @Query("SELECT id, title FROM entries WHERE id IN (:ids)")
    suspend fun getEntryTitlesByIds(ids: List<String>): List<EntryTitleRow>

    @Query("SELECT id, kind, thumbnailUrl FROM entries WHERE id IN (:ids)")
    suspend fun getEntryThumbnailsByIds(ids: List<String>): List<EntryThumbnailRow>

    @Query(
        "SELECT * FROM entries " +
            "WHERE kind = 'album' AND (mergedIntoId IS NULL OR mergedIntoId = '') " +
            "AND creatorsJson LIKE :likePattern ESCAPE '\\'"
    )
    suspend fun getActiveAlbumsByCreatorLike(likePattern: String): List<EntryEntity>

    // --- Dynamic Consumed-Kind Queries ---

    @Query(
        "SELECT * FROM entries e " +
            "WHERE e.kind = :kind AND (e.mergedIntoId IS NULL OR e.mergedIntoId = '') " +
            "AND $CONSUMED_LOG_EXISTS_EXPR " +
            "ORDER BY LOWER(e.title) ASC, e.id ASC"
    )
    suspend fun getActiveConsumedEntriesByKind(kind: String): List<EntryEntity>

    @Query(
        "SELECT COUNT(*) FROM entries e " +
            "WHERE e.kind = :kind AND $ACTIVE_ENTRY_WHERE " +
            "AND $CONSUMED_LOG_EXISTS_EXPR"
    )
    suspend fun countConsumedEntriesForKind(kind: String): Int

    @Query(
        "SELECT e.* FROM entries e " +
            "WHERE e.kind = :kind AND $ACTIVE_ENTRY_WHERE " +
            "AND $EXCLUDED_ENTRY_IDS_PREDICATE " +
            "AND $CONSUMED_LOG_EXISTS_EXPR " +
            "ORDER BY LOWER(e.title) ASC, e.id ASC LIMIT :limit OFFSET :offset"
    )
    suspend fun getConsumedKindEntriesPage(
        kind: String,
        excludedJson: String?,
        limit: Int,
        offset: Int,
    ): List<EntryEntity>

    @Query(
        "SELECT COUNT(*) FROM entries e " +
            "WHERE e.kind = :kind AND $ACTIVE_ENTRY_WHERE " +
            "AND $EXCLUDED_ENTRY_IDS_PREDICATE " +
            "AND $TITLE_ID_BEFORE_PREDICATE " +
            "AND $CONSUMED_LOG_EXISTS_EXPR"
    )
    suspend fun countConsumedKindBefore(
        kind: String,
        title: String,
        id: String,
        excludedJson: String? = null,
    ): Int

    @Query(
        "SELECT e.* FROM entries e " +
            "WHERE e.kind = :kind AND $ACTIVE_ENTRY_WHERE " +
            "AND $EXCLUDED_ENTRY_IDS_PREDICATE " +
            "AND $TITLE_ID_BEFORE_PREDICATE " +
            "AND $CONSUMED_LOG_EXISTS_EXPR " +
            "ORDER BY LOWER(e.title) DESC, e.id DESC LIMIT 1"
    )
    suspend fun getConsumedKindPrev(
        kind: String,
        title: String,
        id: String,
        excludedJson: String? = null,
    ): EntryEntity?

    @Query(
        "SELECT e.* FROM entries e " +
            "WHERE e.kind = :kind AND $ACTIVE_ENTRY_WHERE " +
            "AND $EXCLUDED_ENTRY_IDS_PREDICATE " +
            "AND $TITLE_ID_AFTER_PREDICATE " +
            "AND $CONSUMED_LOG_EXISTS_EXPR " +
            "ORDER BY LOWER(e.title) ASC, e.id ASC LIMIT 1"
    )
    suspend fun getConsumedKindNext(
        kind: String,
        title: String,
        id: String,
        excludedJson: String? = null,
    ): EntryEntity?

    @Query(
        "SELECT e.* FROM entries e " +
            "WHERE e.kind = :kind AND $ACTIVE_ENTRY_WHERE " +
            "AND $CONSUMED_LOG_EXISTS_EXPR " +
            "ORDER BY RANDOM() LIMIT :limit"
    )
    suspend fun getRandomConsumedKindEntries(kind: String, limit: Int): List<EntryEntity>

    @Query(
        "SELECT e.id AS id, e.kind AS kind, e.thumbnailUrl AS thumbnailUrl FROM entries e " +
            "WHERE e.kind = :kind AND $ACTIVE_ENTRY_WHERE " +
            "AND e.thumbnailUrl IS NOT NULL AND e.thumbnailUrl != '' " +
            "AND $CONSUMED_LOG_EXISTS_EXPR " +
            "LIMIT :limit"
    )
    suspend fun getDynamicThumbnailPreviews(kind: String, limit: Int): List<EntryThumbnailRow>

    // --- Catalog Search & Browse ---

    @Query(
        "SELECT e.* FROM entries_fts " +
            "INNER JOIN entries e ON e.rowid = entries_fts.rowid " +
            "WHERE entries_fts MATCH :tokenMatchQuery " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND e.kind IN $CATALOG_SEARCH_KINDS_IN " +
            "ORDER BY CASE WHEN LOWER(e.title) LIKE :prefixPattern ESCAPE '\\' THEN 0 ELSE 1 END, " +
            "LOWER(e.title) ASC, e.id ASC LIMIT :limit"
    )
    suspend fun searchCatalogEntriesByFts(
        tokenMatchQuery: String,
        prefixPattern: String,
        limit: Int,
    ): List<EntryEntity>

    @Query(
        "SELECT COUNT(*) FROM entries_fts " +
            "INNER JOIN entries e ON e.rowid = entries_fts.rowid " +
            "WHERE entries_fts MATCH :tokenMatchQuery " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND e.kind IN $CATALOG_SEARCH_KINDS_IN"
    )
    suspend fun countCatalogEntriesByFts(tokenMatchQuery: String): Int

    @Query(
        """
        SELECT e.* FROM entries e
        WHERE $ACTIVE_ENTRY_WHERE
          AND e.kind IN $CATALOG_SEARCH_KINDS_IN
          AND (
              e.title LIKE :likePattern ESCAPE '\'
              OR e.creatorsJson LIKE :likePattern ESCAPE '\'
              OR CAST(e.releaseYear AS TEXT) LIKE :likePattern ESCAPE '\'
              OR e.kind LIKE :likePattern ESCAPE '\'
          )
        ORDER BY CASE WHEN LOWER(e.title) LIKE :prefixPattern ESCAPE '\' THEN 0 ELSE 1 END,
                 LOWER(e.title) ASC, e.id ASC
        LIMIT :limit
        """
    )
    suspend fun searchCatalogEntriesByLike(
        likePattern: String,
        prefixPattern: String,
        limit: Int,
    ): List<EntryEntity>

    @Query(
        """
        SELECT COUNT(*) FROM entries e
        WHERE $ACTIVE_ENTRY_WHERE
          AND e.kind IN $CATALOG_SEARCH_KINDS_IN
          AND (
              e.title LIKE :likePattern ESCAPE '\'
              OR e.creatorsJson LIKE :likePattern ESCAPE '\'
              OR CAST(e.releaseYear AS TEXT) LIKE :likePattern ESCAPE '\'
              OR e.kind LIKE :likePattern ESCAPE '\'
          )
        """
    )
    suspend fun countCatalogEntriesByLike(likePattern: String): Int

    @Query(
        "SELECT e.* FROM entries e " +
            "WHERE $ACTIVE_ENTRY_WHERE " +
            "AND e.kind IN $CATALOG_SEARCH_KINDS_IN " +
            "AND e.releaseYear = :year " +
            "ORDER BY LOWER(e.title) ASC, e.id ASC LIMIT :limit"
    )
    suspend fun searchCatalogEntriesByYear(year: Int, limit: Int): List<EntryEntity>

    @Query(
        "SELECT COUNT(*) FROM entries e " +
            "WHERE $ACTIVE_ENTRY_WHERE " +
            "AND e.kind IN $CATALOG_SEARCH_KINDS_IN " +
            "AND e.releaseYear = :year"
    )
    suspend fun countCatalogEntriesByYear(year: Int): Int

    @Query(
        "SELECT e.* FROM entries e " +
            "WHERE $ACTIVE_ENTRY_WHERE " +
            "AND e.kind IN (:kinds) " +
            "ORDER BY LOWER(e.title) ASC, e.id ASC LIMIT :limit"
    )
    suspend fun searchCatalogEntriesByKinds(kinds: List<String>, limit: Int): List<EntryEntity>

    @Query("SELECT COUNT(*) FROM entries e WHERE $ACTIVE_ENTRY_WHERE AND e.kind IN (:kinds)")
    suspend fun countCatalogEntriesByKinds(kinds: List<String>): Int

    @Query(
        "SELECT e.* FROM entries e " +
            "WHERE $ACTIVE_ENTRY_WHERE " +
            "AND e.kind IN $CATALOG_SEARCH_KINDS_IN " +
            "ORDER BY LOWER(e.title) ASC, e.id ASC LIMIT :limit OFFSET :offset"
    )
    suspend fun getBrowseCatalogEntriesPage(limit: Int, offset: Int): List<EntryEntity>

    @Query(
        "SELECT COUNT(*) FROM entries e " +
            "WHERE $ACTIVE_ENTRY_WHERE " +
            "AND e.kind IN $CATALOG_SEARCH_KINDS_IN"
    )
    suspend fun countBrowseCatalogEntries(): Int

    @Query(
        "SELECT * FROM entries " +
            "WHERE kind = 'artist' AND (mergedIntoId IS NULL OR mergedIntoId = '') " +
            "AND LOWER(title) = LOWER(:title) LIMIT 1"
    )
    suspend fun findActiveArtistByTitle(title: String): EntryEntity?

    @Query(
        "SELECT * FROM entries " +
            "WHERE kind = :kind AND (mergedIntoId IS NULL OR mergedIntoId = '')"
    )
    suspend fun getActiveEntriesByKind(kind: String): List<EntryEntity>

    @Query("SELECT * FROM entries WHERE id IN (:ids)")
    suspend fun getEntriesByIds(ids: List<String>): List<EntryEntity>

    @Query("SELECT * FROM entries WHERE mergedIntoId > ''")
    suspend fun getMergedEntries(): List<EntryEntity>

    @Query("SELECT * FROM entries WHERE id = :id LIMIT 1")
    suspend fun getEntryById(id: String): EntryEntity?

    @Query("SELECT * FROM entries WHERE isLocalDirty = 1")
    suspend fun getDirtyEntries(): List<EntryEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertEntryIgnore(entry: EntryEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertEntriesIgnore(entries: List<EntryEntity>): List<Long>

    @Update suspend fun updateEntry(entry: EntryEntity)

    @Update suspend fun updateEntries(entries: List<EntryEntity>)

    @Query("SELECT * FROM entries WHERE urlMatchKey IN (:matchKeys)")
    suspend fun getEntriesByUrlMatchKeys(matchKeys: List<String>): List<EntryEntity>

    @Transaction
    suspend fun upsertEntry(entry: EntryEntity) {
        val normalized = entry.copy(urlMatchKey = entry.url?.let(::canonicalizeUrlMatchKey))
        if (insertEntryIgnore(normalized) == -1L) {
            updateEntry(normalized)
        }
    }

    @Transaction
    suspend fun upsertEntries(entries: List<EntryEntity>) {
        if (entries.isEmpty()) return
        val deduped =
            entries
                .associateBy { it.id }
                .values
                .map { it.copy(urlMatchKey = it.url?.let(::canonicalizeUrlMatchKey)) }
        val rowIds = insertEntriesIgnore(deduped)
        val existing = deduped.filterIndexed { index, _ -> rowIds[index] == -1L }
        if (existing.isNotEmpty()) {
            updateEntries(existing)
        }
    }

    @Query("DELETE FROM entries WHERE id = :id") suspend fun deleteRawEntryById(id: String)

    @Query(
        "UPDATE entries SET mergedIntoId = :canonId, updatedAt = :updatedAt " +
            "WHERE mergedIntoId = :dupId AND id != :canonId"
    )
    suspend fun repointMergedIntoEntries(dupId: String, canonId: String, updatedAt: String)

    @Query("UPDATE entries SET isLocalDirty = 0 WHERE id = :id AND hlc = :expectedHlc")
    suspend fun clearEntryDirtyIfSameHlc(id: String, expectedHlc: String)

    @Query("UPDATE entries SET isLocalDirty = 1 WHERE id IN (:ids)")
    suspend fun markEntriesDirty(ids: List<String>)

    // --- Entry Identifiers ---

    @Query("SELECT * FROM entry_identifiers")
    suspend fun getAllEntryIdentifiers(): List<EntryIdentifierEntity>

    @Query("SELECT * FROM entry_identifiers WHERE entryId IN (:entryIds)")
    suspend fun getEntryIdentsByEntryIds(entryIds: List<String>): List<EntryIdentifierEntity>

    @Query(
        "SELECT entryId FROM entry_identifiers " +
            "WHERE scheme = :scheme AND value = :value LIMIT 1"
    )
    suspend fun getEntryIdByIdentifier(scheme: String, value: String): String?

    @Query(
        "SELECT * FROM entry_identifiers WHERE entryId = :entryId ORDER BY scheme ASC, value ASC"
    )
    suspend fun getIdentifiersForEntry(entryId: String): List<EntryIdentifierEntity>

    @Query(
        "SELECT * FROM entry_identifiers WHERE entryId IN (:entryIds) " +
            "ORDER BY entryId ASC, scheme ASC, value ASC"
    )
    suspend fun getIdentifiersForEntries(entryIds: List<String>): List<EntryIdentifierEntity>

    @Query("SELECT * FROM entry_identifiers WHERE scheme = :scheme AND value IN (:values)")
    suspend fun getIdentifiersBySchemeValues(
        scheme: String,
        values: List<String>,
    ): List<EntryIdentifierEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertEntryIdentifierIgnore(identifier: EntryIdentifierEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertEntryIdentifiersIgnore(identifiers: List<EntryIdentifierEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEntryIdentifier(identifier: EntryIdentifierEntity)

    @Query("DELETE FROM entry_identifiers WHERE scheme = :scheme AND entryId = :entryId")
    suspend fun deleteEntryIdentifiersByScheme(scheme: String, entryId: String)

    @Query("UPDATE entry_identifiers SET entryId = :newEntryId WHERE entryId = :oldEntryId")
    suspend fun repointIdentifiersToEntry(oldEntryId: String, newEntryId: String)

    @Query("DELETE FROM entry_identifiers WHERE entryId = :entryId")
    suspend fun deleteIdentifiersForEntry(entryId: String)
}
