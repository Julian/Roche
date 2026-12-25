package com.grayvines.roche.data.local

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Transaction
import androidx.room3.Update

@Dao
interface FeedDao {
    // --- Feeds (`feed_sources` + `entries` + `collection_specs`) ---

    @Query("SELECT * FROM feed_sources") suspend fun getAllFeedSources(): List<FeedSourceEntity>

    @Query("SELECT * FROM feed_sources WHERE isLocalDirty = 1")
    suspend fun getDirtyFeedSources(): List<FeedSourceEntity>

    @Query("SELECT * FROM feed_sources WHERE collectionId = :id LIMIT 1")
    suspend fun getFeedSourceById(id: String): FeedSourceEntity?

    @Query("SELECT * FROM feed_sources WHERE collectionId IN (:ids)")
    suspend fun getFeedSourcesByIds(ids: List<String>): List<FeedSourceEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertFeedSourceIgnore(source: FeedSourceEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertFeedSourcesIgnore(sources: List<FeedSourceEntity>): List<Long>

    @Update suspend fun updateFeedSource(source: FeedSourceEntity)

    @Update suspend fun updateFeedSources(sources: List<FeedSourceEntity>)

    /**
     * FK-safe upsert (`INSERT OR IGNORE` + `UPDATE`) so updating a `feed_sources` row never fires
     * SQLite's `ON DELETE CASCADE` on child `feed_links` rows.
     */
    @Transaction
    suspend fun upsertFeedSource(source: FeedSourceEntity) {
        if (insertFeedSourceIgnore(source) == -1L) {
            updateFeedSource(source)
        }
    }

    @Transaction
    suspend fun upsertFeedSources(sources: List<FeedSourceEntity>) {
        if (sources.isEmpty()) return
        val deduped = sources.associateBy { it.collectionId }.values.toList()
        val rowIds = insertFeedSourcesIgnore(deduped)
        val existing = deduped.filterIndexed { index, _ -> rowIds[index] == -1L }
        if (existing.isNotEmpty()) {
            updateFeedSources(existing)
        }
    }

    @Query("DELETE FROM feed_sources WHERE collectionId = :id")
    suspend fun deleteFeedSourceById(id: String)

    @Query(
        "UPDATE feed_sources SET isLocalDirty = 0 " +
            "WHERE isLocalDirty = 1 AND collectionId IN (:ids)"
    )
    suspend fun clearFeedSourcesDirtyByIds(ids: List<String>)

    @Query(FEED_ROW_SELECT) suspend fun getAllFeeds(): List<FeedRow>

    @Query("$FEED_ROW_SELECT AND fs.collectionId = :id LIMIT 1")
    suspend fun getFeedById(id: String): FeedRow?

    @Query("$FEED_ROW_SELECT AND fs.collectionId IN (:ids)")
    suspend fun getFeedsByIds(ids: List<String>): List<FeedRow>

    @Query(
        "SELECT EXISTS(SELECT 1 FROM feed_sources fs " +
            "INNER JOIN entries e ON e.id = fs.collectionId " +
            "WHERE fs.collectionId = :id AND e.mergedIntoId IS NULL LIMIT 1)"
    )
    suspend fun feedExists(id: String): Boolean

    @Query(
        "SELECT fs.collectionId FROM feed_sources fs " +
            "INNER JOIN entries e ON e.id = fs.collectionId " +
            "WHERE e.mergedIntoId IS NULL"
    )
    suspend fun getAllSubscribedFeedIds(): List<String>

    @Query(FEED_STATS_SQL) suspend fun getFeedStats(): List<FeedStatsRow>

    @Query(FEED_STATS_BY_IDS_SQL)
    suspend fun getFeedStatsByIds(feedIds: List<String>): List<FeedStatsRow>

    @Query(
        "SELECT ce.entryId AS entryId, " +
            "COALESCE(NULLIF(TRIM(fs.feedTitle), ''), NULLIF(TRIM(fe.title), '')) AS feedTitle, " +
            "fs.feedUrl AS feedUrl " +
            "FROM collection_entries ce " +
            "INNER JOIN feed_sources fs ON fs.collectionId = ce.collectionId " +
            "INNER JOIN entries fe ON fe.id = fs.collectionId " +
            "WHERE ce.entryId IN (:entryIds) AND fe.mergedIntoId IS NULL " +
            "ORDER BY ce.entryId ASC, ce.addedAt ASC, ce.collectionId ASC"
    )
    suspend fun getPrimaryFeedTitlesForEntries(entryIds: List<String>): List<EntryFeedTitleRow>

    @Query(TAG_UNREAD_COUNTS_SQL) suspend fun getTagUnreadCounts(): List<IdUnreadCountRow>

    // --- Tags (`collection_specs.role = 'tag'`) ---

    @Query(
        "SELECT e.id AS id, e.title AS name, cs.color AS color " +
            "FROM collection_specs cs " +
            "INNER JOIN entries e ON e.id = cs.collectionId " +
            "WHERE cs.role = 'tag' AND e.mergedIntoId IS NULL"
    )
    suspend fun getAllTags(): List<TagRow>

    @Query(
        "SELECT e.id AS id, e.title AS name, cs.color AS color " +
            "FROM collection_specs cs " +
            "INNER JOIN entries e ON e.id = cs.collectionId " +
            "WHERE cs.role = 'tag' AND e.mergedIntoId IS NULL " +
            "AND LOWER(e.title) = LOWER(:name) LIMIT 1"
    )
    suspend fun getTagByName(name: String): TagRow?

    @Query(
        "SELECT ce.entryId AS itemId, ce.collectionId AS tagId " +
            "FROM collection_entries ce " +
            "INNER JOIN collection_specs cs ON cs.collectionId = ce.collectionId " +
            "INNER JOIN entries e ON e.id = cs.collectionId " +
            "WHERE cs.role = 'tag' AND e.mergedIntoId IS NULL"
    )
    suspend fun getAllItemTags(): List<ItemTagRow>

    @Query(
        "SELECT e.title FROM collection_entries ce " +
            "INNER JOIN collection_specs cs ON cs.collectionId = ce.collectionId " +
            "INNER JOIN entries e ON e.id = cs.collectionId " +
            "WHERE ce.entryId = :itemId AND cs.role = 'tag' AND e.mergedIntoId IS NULL " +
            "ORDER BY $ENTRY_ORDER_BY_TITLE_ASC, e.title ASC"
    )
    suspend fun getTagNamesForItem(itemId: String): List<String>

    @Query(
        "SELECT ce.entryId AS itemId, e.title AS name FROM collection_entries ce " +
            "INNER JOIN collection_specs cs ON cs.collectionId = ce.collectionId " +
            "INNER JOIN entries e ON e.id = cs.collectionId " +
            "WHERE ce.entryId IN (:itemIds) AND cs.role = 'tag' AND e.mergedIntoId IS NULL " +
            "ORDER BY ce.entryId ASC, $ENTRY_ORDER_BY_TITLE_ASC, e.title ASC"
    )
    suspend fun getTagNamesForItems(itemIds: List<String>): List<ItemTagNameRow>
}
