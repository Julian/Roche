@file:Suppress("TooManyFunctions", "StringLiteralDuplication")

package com.grayvines.roche.data.local

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query

@Dao
interface FeedDao {
    // --- Feeds (`feed_sources` + `entries` + `collection_specs`) ---

    @Query("SELECT * FROM feed_sources") suspend fun getAllFeedSources(): List<FeedSourceEntity>

    @Query("SELECT * FROM feed_sources WHERE isLocalDirty = 1")
    suspend fun getDirtyFeedSources(): List<FeedSourceEntity>

    @Query("SELECT * FROM feed_sources WHERE collectionId = :id LIMIT 1")
    suspend fun getFeedSourceById(id: String): FeedSourceEntity?

    @Query("SELECT * FROM feed_sources WHERE LOWER(feedUrl) = LOWER(:url) LIMIT 1")
    suspend fun getFeedSourceByUrl(url: String): FeedSourceEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFeedSource(source: FeedSourceEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFeedSources(sources: List<FeedSourceEntity>)

    @Query("DELETE FROM feed_sources WHERE collectionId = :id")
    suspend fun deleteFeedSourceById(id: String)

    @Query(
        "UPDATE feed_sources SET isLocalDirty = 0 WHERE collectionId = :id AND hlc = :expectedHlc"
    )
    suspend fun clearFeedSourceDirtyIfSameHlc(id: String, expectedHlc: String)

    @Query(FEED_ROW_SELECT) suspend fun getAllFeeds(): List<FeedRow>

    @Query("$FEED_ROW_SELECT AND fs.collectionId = :id LIMIT 1")
    suspend fun getFeedById(id: String): FeedRow?

    @Query("$FEED_ROW_SELECT AND LOWER(fs.feedUrl) = LOWER(:url) LIMIT 1")
    suspend fun getFeedByUrl(url: String): FeedRow?

    @Query("UPDATE feed_sources SET autoDownloadEpisodes = :enabled WHERE collectionId = :feedId")
    suspend fun updateFeedAutoDownload(feedId: String, enabled: Boolean)

    @Query("UPDATE feed_sources SET customPlaybackSpeed = :speed WHERE collectionId = :feedId")
    suspend fun updateFeedPlaybackSpeed(feedId: String, speed: Float?)

    @Query(
        "UPDATE feed_sources SET includeShorts = :includeShorts, hlc = :hlc, " +
            "isLocalDirty = :isLocalDirty WHERE collectionId = :feedId"
    )
    suspend fun updateFeedIncludeShorts(
        feedId: String,
        includeShorts: Boolean,
        hlc: String,
        isLocalDirty: Boolean,
    )

    @Query(
        "UPDATE feed_sources SET fetchFullContent = :fetchFullContent, hlc = :hlc, " +
            "isLocalDirty = :isLocalDirty WHERE collectionId = :feedId"
    )
    suspend fun updateFeedFetchFullContent(
        feedId: String,
        fetchFullContent: Boolean,
        hlc: String,
        isLocalDirty: Boolean,
    )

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
            "ORDER BY e.title COLLATE NOCASE ASC, e.title ASC"
    )
    suspend fun getTagNamesForItem(itemId: String): List<String>

    @Query(
        "SELECT ce.entryId AS itemId, e.title AS name FROM collection_entries ce " +
            "INNER JOIN collection_specs cs ON cs.collectionId = ce.collectionId " +
            "INNER JOIN entries e ON e.id = cs.collectionId " +
            "WHERE ce.entryId IN (:itemIds) AND cs.role = 'tag' AND e.mergedIntoId IS NULL " +
            "ORDER BY ce.entryId ASC, e.title COLLATE NOCASE ASC, e.title ASC"
    )
    suspend fun getTagNamesForItems(itemIds: List<String>): List<ItemTagNameRow>
}
