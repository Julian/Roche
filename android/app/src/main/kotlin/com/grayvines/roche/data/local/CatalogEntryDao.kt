package com.grayvines.roche.data.local

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Transaction
import androidx.room3.Update
import com.grayvines.roche.core.canonicalizeUrlMatchKey
import com.grayvines.roche.core.canonicalizeUrlMatchKeysBatch
import com.grayvines.roche.core.hasDiscussionsInMetadata

@Dao
interface CatalogEntryDao {
    // --- Core Entries (`entries` + FTS-safe upserts) ---

    @Query("SELECT * FROM entries") suspend fun getAllEntries(): List<EntryEntity>

    @Query("SELECT EXISTS(SELECT 1 FROM entries)") suspend fun hasAnyEntries(): Boolean

    @Query("SELECT id FROM entries WHERE id IN (:ids)")
    suspend fun getExistingEntryIdsIn(ids: List<String>): List<String>

    @Query(
        "SELECT e.* FROM entry_state es " +
            "CROSS JOIN entries e ON e.id = es.entryId " +
            "WHERE es.inboxState IN ('unread', 'dismissed', 'none') " +
            "AND e.url IS NOT NULL AND e.url != ''"
    )
    suspend fun getInboxStateEntriesWithUrl(): List<EntryEntity>

    @Query("SELECT * FROM entries WHERE isLocalDirty = 1 ORDER BY updatedAt DESC LIMIT :limit")
    suspend fun getDirtyEntriesPage(limit: Int): List<EntryEntity>

    @Query("SELECT * FROM entries WHERE isLocalDirty = 0 ORDER BY updatedAt DESC LIMIT :limit")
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
            "ORDER BY $ENTRY_ORDER_BY_TITLE_ASC, e.id ASC"
    )
    suspend fun getActiveConsumedEntriesByKind(kind: String): List<EntryEntity>

    @Query(
        "SELECT COUNT(*) FROM entries e " +
            "WHERE e.kind = :kind AND $ACTIVE_ENTRY_WHERE " +
            "AND $CONSUMED_LOG_EXISTS_EXPR"
    )
    suspend fun countConsumedEntriesForKind(kind: String): Int

    // --- Catalog Search & Browse ---

    @Query(
        "SELECT e.* FROM entries_fts " +
            "INNER JOIN entries e ON e.rowid = entries_fts.rowid " +
            "WHERE entries_fts MATCH :tokenMatchQuery " +
            "AND $ACTIVE_ENTRY_WHERE " +
            "AND $NOT_SUBSCRIBED_FEED_WHERE " +
            "AND e.kind IN $CATALOG_SEARCH_KINDS_IN " +
            "ORDER BY CASE WHEN LOWER(e.title) LIKE :prefixPattern ESCAPE '\\' THEN 0 ELSE 1 END, " +
            "$ENTRY_ORDER_BY_TITLE_ASC, e.id ASC LIMIT :limit"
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
            "AND $NOT_SUBSCRIBED_FEED_WHERE " +
            "AND e.kind IN $CATALOG_SEARCH_KINDS_IN"
    )
    suspend fun countCatalogEntriesByFts(tokenMatchQuery: String): Int

    @Query(
        """
        SELECT e.* FROM entries e
        WHERE $ACTIVE_ENTRY_WHERE
          AND $NOT_SUBSCRIBED_FEED_WHERE
          AND e.kind IN $CATALOG_SEARCH_KINDS_IN
          AND (
              e.title LIKE :likePattern ESCAPE '\'
              OR e.creatorsJson LIKE :likePattern ESCAPE '\'
              OR CAST(e.releaseYear AS TEXT) LIKE :likePattern ESCAPE '\'
              OR e.kind LIKE :likePattern ESCAPE '\'
          )
        ORDER BY CASE WHEN LOWER(e.title) LIKE :prefixPattern ESCAPE '\' THEN 0 ELSE 1 END,
                 $ENTRY_ORDER_BY_TITLE_ASC, e.id ASC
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
          AND $NOT_SUBSCRIBED_FEED_WHERE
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
            "AND $NOT_SUBSCRIBED_FEED_WHERE " +
            "AND e.kind IN $CATALOG_SEARCH_KINDS_IN " +
            "AND e.releaseYear = :year " +
            "ORDER BY $ENTRY_ORDER_BY_TITLE_ASC, e.id ASC LIMIT :limit"
    )
    suspend fun searchCatalogEntriesByYear(year: Int, limit: Int): List<EntryEntity>

    @Query(
        "SELECT COUNT(*) FROM entries e " +
            "WHERE $ACTIVE_ENTRY_WHERE " +
            "AND $NOT_SUBSCRIBED_FEED_WHERE " +
            "AND e.kind IN $CATALOG_SEARCH_KINDS_IN " +
            "AND e.releaseYear = :year"
    )
    suspend fun countCatalogEntriesByYear(year: Int): Int

    @Query(
        "SELECT e.* FROM entries e " +
            "WHERE $ACTIVE_ENTRY_WHERE " +
            "AND $NOT_SUBSCRIBED_FEED_WHERE " +
            "AND e.kind IN (:kinds) " +
            "ORDER BY $ENTRY_ORDER_BY_TITLE_ASC, e.id ASC LIMIT :limit"
    )
    suspend fun searchCatalogEntriesByKinds(kinds: List<String>, limit: Int): List<EntryEntity>

    @Query(
        "SELECT COUNT(*) FROM entries e " +
            "WHERE $ACTIVE_ENTRY_WHERE " +
            "AND $NOT_SUBSCRIBED_FEED_WHERE " +
            "AND e.kind IN (:kinds)"
    )
    suspend fun countCatalogEntriesByKinds(kinds: List<String>): Int

    @Query(
        "SELECT e.* FROM entries e " +
            "WHERE $ACTIVE_ENTRY_WHERE " +
            "AND $NOT_SUBSCRIBED_FEED_WHERE " +
            "AND e.kind IN $CATALOG_SEARCH_KINDS_IN " +
            "ORDER BY $ENTRY_ORDER_BY_TITLE_ASC, e.id ASC LIMIT :limit OFFSET :offset"
    )
    suspend fun getBrowseCatalogEntriesPage(limit: Int, offset: Int): List<EntryEntity>

    @Query(
        "SELECT COUNT(*) FROM entries e " +
            "WHERE $ACTIVE_ENTRY_WHERE " +
            "AND $NOT_SUBSCRIBED_FEED_WHERE " +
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

    @Query("SELECT id, url, mergedIntoId FROM entries WHERE id IN (:ids)")
    suspend fun getEntrySyncProjectionsByIds(ids: List<String>): List<EntrySyncProjection>

    @Query("SELECT * FROM entries WHERE id = :id LIMIT 1")
    suspend fun getEntryById(id: String): EntryEntity?

    @Query(EXISTS_OTHER_LIVE_ENTRY_WITH_URL_MATCH_KEY_SQL)
    suspend fun existsOtherLiveEntryWithUrlMatchKey(
        excludeId: String,
        urlMatchKey: String,
        rawUrl: String,
        canonUrl: String,
    ): Boolean

    @Query(EXISTS_OTHER_LIVE_NULL_MATCH_KEY_PODCAST_WITH_URL_SQL)
    suspend fun existsOtherLiveNullMatchKeyPodcastWithUrl(
        excludeId: String,
        rawUrl: String,
        canonUrl: String,
    ): Boolean

    suspend fun existsOtherLiveEntryWithUrl(
        excludeId: String,
        rawUrl: String,
        canonUrl: String,
    ): Boolean {
        val matchKeys =
            listOfNotNull(canonicalizeUrlMatchKey(rawUrl), canonicalizeUrlMatchKey(canonUrl))
                .distinct()
        if (
            matchKeys.any { key ->
                existsOtherLiveEntryWithUrlMatchKey(excludeId, key, rawUrl, canonUrl)
            }
        ) {
            return true
        }
        return existsOtherLiveNullMatchKeyPodcastWithUrl(excludeId, rawUrl, canonUrl)
    }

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
        val normalized =
            entry.copy(
                urlMatchKey = entry.url?.let(::canonicalizeUrlMatchKey),
                hasDiscussions = hasDiscussionsInMetadata(entry.metadataJson),
            )
        if (insertEntryIgnore(normalized) == -1L) {
            updateEntry(normalized)
        }
    }

    @Transaction
    suspend fun upsertEntryPreservingMatchKey(entry: EntryEntity) {
        if (insertEntryIgnore(entry) == -1L) {
            updateEntry(entry)
        }
    }

    @Transaction
    suspend fun upsertEntries(entries: List<EntryEntity>) {
        if (entries.isEmpty()) return
        val unique = entries.associateBy { it.id }.values.toList()
        val nonNullUrls = unique.mapNotNull { it.url }.distinct()
        val keysByUrl =
            if (nonNullUrls.isEmpty()) {
                emptyMap()
            } else {
                val keys = canonicalizeUrlMatchKeysBatch(nonNullUrls)
                nonNullUrls.indices.associate { idx -> nonNullUrls[idx] to keys[idx] }
            }
        val deduped = unique.map { entry ->
            entry.copy(
                urlMatchKey = entry.url?.let { keysByUrl[it] },
                hasDiscussions = hasDiscussionsInMetadata(entry.metadataJson),
            )
        }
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

    @Query("UPDATE entries SET isLocalDirty = 1 WHERE id IN (:ids)")
    suspend fun markEntriesDirty(ids: List<String>)

    // --- Entry Identifiers ---

    @Query("SELECT * FROM entry_identifiers WHERE entryId IN (:entryIds)")
    suspend fun getEntryIdentsByEntryIds(entryIds: List<String>): List<EntryIdentifierEntity>

    @Query(
        "SELECT entryId FROM entry_identifiers " +
            "WHERE scheme = :scheme AND value = :value LIMIT 1"
    )
    suspend fun getEntryIdByIdentifier(scheme: String, value: String): String?

    @Query(
        "SELECT ei.entryId FROM entry_identifiers ei " +
            "INNER JOIN entries e ON e.id = ei.entryId " +
            "LEFT JOIN entry_state es ON es.entryId = e.id " +
            "WHERE ei.scheme = :scheme AND ei.value = :value " +
            "AND COALESCE(e.mergedIntoId, '') = '' " +
            "AND COALESCE(es.inboxState, 'none') != 'deleted' " +
            "LIMIT 1"
    )
    suspend fun findLiveEntryIdByIdentifier(scheme: String, value: String): String?

    @Query(
        "SELECT * FROM entry_identifiers " +
            "WHERE scheme = 'arxiv' " +
            "AND (value = :exact OR value = :base OR LOWER(value) LIKE :versionedLike ESCAPE '\\')"
    )
    suspend fun getArxivIdentifiersMatching(
        exact: String,
        base: String,
        versionedLike: String,
    ): List<EntryIdentifierEntity>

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

    @Query(
        "DELETE FROM entry_identifiers " +
            "WHERE entryId = :entryId AND scheme = :scheme AND value = :value"
    )
    suspend fun deleteEntryIdentifier(entryId: String, scheme: String, value: String)

    @Query(
        "DELETE FROM entry_identifiers " +
            "WHERE entryId = :entryId AND scheme = 'feed_guid' " +
            "AND value >= :prefixInclusive AND value < :prefixExclusive"
    )
    suspend fun deleteFeedGuidsInRange(
        entryId: String,
        prefixInclusive: String,
        prefixExclusive: String,
    ): Int

    @Query("UPDATE entry_identifiers SET entryId = :newEntryId WHERE entryId = :oldEntryId")
    suspend fun repointIdentifiersToEntry(oldEntryId: String, newEntryId: String)

    @Query("DELETE FROM entry_identifiers WHERE entryId = :entryId")
    suspend fun deleteIdentifiersForEntry(entryId: String)
}

data class EntrySyncProjection(
    val id: String,
    val url: String?,
    val mergedIntoId: String?,
)
