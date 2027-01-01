package com.grayvines.roche.data.local

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.RawQuery
import androidx.room3.RoomRawQuery
import androidx.room3.Transaction
import androidx.room3.Update
import com.grayvines.roche.model.PLAYED_OFFLINE_THRESHOLD

private const val INBOX_SQL_MODE_ALL = "all"
private const val INBOX_SQL_MODE_ARCHIVED = "archived"
private const val INBOX_CORRELATED_FAST_PATH_MAX_LIMIT = 500

@Dao
interface InboxDao {
    // --- Satellite `entry_content` (FTS-safe upserts) ---

    @Query(
        "SELECT entryId, contentType, " +
            "SUBSTR(contentText, 1, 2048) AS contentText, " +
            "SUBSTR(contentHtml, 1, 2048) AS contentHtml, " +
            "audioUrl, videoUrl, duration, thumbnailMediaId, fallbackFeedTitle " +
            "FROM entry_content"
    )
    suspend fun getAllEntryContentPreviews(): List<EntryContentPreviewRow>

    @Query("SELECT * FROM entry_content WHERE entryId IN (:ids)")
    suspend fun getEntryContentsByIds(ids: List<String>): List<EntryContentEntity>

    @Query(
        "SELECT entryId, contentType, " +
            "COALESCE(OCTET_LENGTH(contentHtml), 0) AS contentHtmlBytes, " +
            "audioUrl, videoUrl, duration " +
            "FROM entry_content WHERE entryId IN (:ids)"
    )
    suspend fun getEntryContentSyncMetaByIds(ids: List<String>): List<EntryContentSyncMetaRow>

    @Query(
        "SELECT entryId, SUBSTR(contentHtml, 1, :maxChars) AS contentHtml " +
            "FROM entry_content WHERE entryId IN (:ids) AND contentHtml IS NOT NULL"
    )
    suspend fun getEntryContentHtmlPrefixByIds(
        ids: List<String>,
        maxChars: Int,
    ): List<EntryContentHtmlRow>

    @Query("SELECT * FROM entry_content WHERE entryId = :entryId LIMIT 1")
    suspend fun getEntryContentById(entryId: String): EntryContentEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertEntryContentIgnore(content: EntryContentEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertEntryContentsIgnore(contents: List<EntryContentEntity>): List<Long>

    @Update suspend fun updateEntryContent(content: EntryContentEntity)

    @Update suspend fun updateEntryContents(contents: List<EntryContentEntity>)

    @Transaction
    suspend fun upsertEntryContent(content: EntryContentEntity) {
        if (insertEntryContentIgnore(content) == -1L) {
            updateEntryContent(content)
        }
    }

    @Query("DELETE FROM entry_content WHERE entryId = :entryId")
    suspend fun deleteEntryContentById(entryId: String)

    @Query(
        "UPDATE entry_content SET fallbackFeedTitle = NULL " +
            "WHERE fallbackFeedTitle IS NOT NULL " +
            "AND entryId IN (SELECT entryId FROM collection_entries WHERE collectionId = :feedId)"
    )
    suspend fun clearFallbackFeedTitleForFeed(feedId: String)

    @Query(
        "UPDATE entry_content SET fallbackFeedTitle = NULL " +
            "WHERE fallbackFeedTitle IS NOT NULL " +
            "AND entryId IN (" +
            "SELECT entryId FROM collection_entries WHERE collectionId IN (:feedIds))"
    )
    suspend fun clearFallbackFeedTitleForFeeds(feedIds: List<String>)

    // --- Satellite `entry_state` ---

    @Query("SELECT * FROM entry_state") suspend fun getAllEntryStates(): List<EntryStateEntity>

    @Query("SELECT * FROM entry_state WHERE entryId IN (:ids)")
    suspend fun getEntryStatesByIds(ids: List<String>): List<EntryStateEntity>

    @Query("SELECT * FROM entry_state WHERE isLocalDirty = 1")
    suspend fun getDirtyEntryStates(): List<EntryStateEntity>

    @Query("SELECT * FROM entry_state ORDER BY interactionUpdatedAt DESC LIMIT :limit")
    suspend fun getRecentEntryStatesPage(limit: Int): List<EntryStateEntity>

    @Query("SELECT * FROM entry_state WHERE entryId = :entryId LIMIT 1")
    suspend fun getEntryStateById(entryId: String): EntryStateEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEntryState(state: EntryStateEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertEntryStatesIgnore(states: List<EntryStateEntity>): List<Long>

    @Update suspend fun updateEntryStates(states: List<EntryStateEntity>)

    @Query("DELETE FROM entry_state WHERE entryId = :entryId")
    suspend fun deleteEntryStateById(entryId: String)

    @Query("UPDATE entry_state SET isCachedOffline = :isCachedOffline WHERE entryId = :itemId")
    suspend fun updateItemCachedOffline(itemId: String, isCachedOffline: Boolean)

    @Query("UPDATE entry_state SET isLocalDirty = 0 WHERE entryId = :id AND hlc = :expectedHlc")
    suspend fun clearEntryStateDirtyIfSameHlc(id: String, expectedHlc: String)

    @Query("UPDATE entry_state SET isLocalDirty = 0 WHERE isLocalDirty = 1 AND entryId IN (:ids)")
    suspend fun clearEntryStatesDirtyByIds(ids: List<String>)

    @Query(
        "SELECT e.* FROM entries e " +
            "INNER JOIN entry_state es ON es.entryId = e.id " +
            "WHERE e.id IN (:ids) " +
            "AND es.inboxState IN ('unread', 'dismissed', 'none')"
    )
    suspend fun getInboxStateEntriesByIds(ids: List<String>): List<EntryEntity>

    @Query(
        "SELECT e.* FROM entries e " +
            "INNER JOIN entry_state es ON es.entryId = e.id " +
            "WHERE e.urlMatchKey IN (:matchKeys) " +
            "AND es.inboxState IN ('unread', 'dismissed', 'none')"
    )
    suspend fun getInboxStateEntriesByUrlMatchKeys(matchKeys: List<String>): List<EntryEntity>

    @Query(
        "SELECT e.* FROM entries e " +
            "INNER JOIN entry_state es ON es.entryId = e.id " +
            "WHERE e.urlMatchKey IS NULL " +
            "AND e.url IS NOT NULL AND e.url != '' " +
            "AND es.inboxState IN ('unread', 'dismissed', 'none') " +
            "AND NOT (" +
            "EXISTS (SELECT 1 FROM entry_identifiers ei " +
            "WHERE ei.entryId = e.id AND ei.scheme = 'feed_guid') " +
            "AND NOT EXISTS (SELECT 1 FROM entry_identifiers ei " +
            "WHERE ei.entryId = e.id AND ei.scheme = 'url')" +
            ")"
    )
    suspend fun getInboxStateEntriesWithNullUrlMatchKey(): List<EntryEntity>

    // --- Inbox Projections & Search ---

    @Query(
        "WITH $CTE_DEAD_E, $LIVE_INBOX_IDS_CTE_BODY " +
            "SELECT COUNT(*) FROM live_inbox_ids WHERE id NOT IN (SELECT id FROM _dead_e)"
    )
    suspend fun countItems(): Int

    @Query("$INBOX_SELECT_FULL_PREFIX AND e.id = :id LIMIT 1")
    suspend fun getItemById(id: String): InboxItemRow?

    @Query(LIVE_RAW_PREVIEW_BY_IDS_SQL)
    suspend fun getRawPreviewRowsByIds(ids: List<String>): List<RawInboxPreviewRow>

    @Query(COUNT_VISIBLE_UNREAD_INBOX_SQL) suspend fun countVisibleUnreadInboxItems(): Int

    @Query(VISIBLE_UNREAD_INBOX_IDS_IN_SQL)
    suspend fun getVisibleUnreadInboxIdsIn(ids: List<String>): List<String>

    @Query(VISIBLE_UNREAD_ALL_FORMAT_INBOX_IDS_SQL)
    suspend fun getVisibleUnreadAllFormatInboxIds(limit: Int): List<String>

    @Query(VISIBLE_UNREAD_FORMATTED_CORR_INBOX_IDS_SQL)
    suspend fun getVisibleUnreadFormattedCorrelatedInboxIds(
        formatMode: String,
        limit: Int,
    ): List<String>

    @Query(VISIBLE_UNREAD_INBOX_IDS_SQL)
    suspend fun getVisibleUnreadFormattedInboxIds(
        formatMode: String,
        limit: Int,
    ): List<String>

    suspend fun getVisibleUnreadInboxIds(
        formatMode: String = INBOX_SQL_MODE_ALL,
        limit: Int,
    ): List<String> =
        when {
            formatMode == INBOX_SQL_MODE_ALL -> getVisibleUnreadAllFormatInboxIds(limit)
            limit <= INBOX_CORRELATED_FAST_PATH_MAX_LIMIT ->
                getVisibleUnreadFormattedCorrelatedInboxIds(formatMode, limit)
            else -> getVisibleUnreadFormattedInboxIds(formatMode, limit)
        }

    @Query(VISIBLE_RECENT_ALL_STATUS_ALL_FORMAT_IDS_SQL)
    suspend fun getVisibleRecentAllStatusAllFormatIds(limit: Int): List<String>

    @Query(VISIBLE_ARCHIVED_ALL_FORMAT_INBOX_IDS_SQL)
    suspend fun getVisibleArchivedAllFormatInboxIds(limit: Int): List<String>

    @Query(VISIBLE_RECENT_ALL_FORMAT_INBOX_IDS_SQL)
    suspend fun getVisibleRecentAllFormatInboxIds(
        statusMode: String,
        limit: Int,
    ): List<String>

    @Query(VISIBLE_RECENT_INBOX_IDS_SQL)
    suspend fun getVisibleRecentFormattedInboxIds(
        statusMode: String,
        formatMode: String,
        limit: Int,
    ): List<String>

    suspend fun getVisibleRecentInboxIds(
        statusMode: String = INBOX_SQL_MODE_ALL,
        formatMode: String = INBOX_SQL_MODE_ALL,
        limit: Int,
    ): List<String> =
        when {
            formatMode == INBOX_SQL_MODE_ALL && statusMode == INBOX_SQL_MODE_ALL ->
                getVisibleRecentAllStatusAllFormatIds(limit)
            formatMode == INBOX_SQL_MODE_ALL &&
                statusMode == INBOX_SQL_MODE_ARCHIVED &&
                limit <= INBOX_CORRELATED_FAST_PATH_MAX_LIMIT ->
                getVisibleArchivedAllFormatInboxIds(limit)
            formatMode == INBOX_SQL_MODE_ALL -> getVisibleRecentAllFormatInboxIds(statusMode, limit)
            else -> getVisibleRecentFormattedInboxIds(statusMode, formatMode, limit)
        }

    @Query(VISIBLE_STARRED_ALL_FORMAT_INBOX_IDS_SQL)
    suspend fun getVisibleStarredAllFormatInboxIds(limit: Int): List<String>

    @Query(VISIBLE_STARRED_INBOX_IDS_SQL)
    suspend fun getVisibleStarredFormattedInboxIds(
        formatMode: String,
        limit: Int,
    ): List<String>

    suspend fun getVisibleStarredInboxIds(
        formatMode: String = INBOX_SQL_MODE_ALL,
        limit: Int,
    ): List<String> =
        if (formatMode == INBOX_SQL_MODE_ALL) {
            getVisibleStarredAllFormatInboxIds(limit)
        } else {
            getVisibleStarredFormattedInboxIds(formatMode, limit)
        }

    @Query(VISIBLE_FINISHED_ALL_FORMAT_INBOX_IDS_SQL)
    suspend fun getVisibleFinishedAllFormatInboxIds(limit: Int): List<String>

    @Query(VISIBLE_FINISHED_INBOX_IDS_SQL)
    suspend fun getVisibleFinishedFormattedInboxIds(
        formatMode: String,
        limit: Int,
    ): List<String>

    suspend fun getVisibleFinishedInboxIds(
        formatMode: String = INBOX_SQL_MODE_ALL,
        limit: Int,
    ): List<String> =
        if (formatMode == INBOX_SQL_MODE_ALL) {
            getVisibleFinishedAllFormatInboxIds(limit)
        } else {
            getVisibleFinishedFormattedInboxIds(formatMode, limit)
        }

    @Query(FEED_SCOPED_ALL_FORMAT_INBOX_IDS_SQL)
    suspend fun getFeedScopedAllFormatInboxIds(
        feedId: String,
        statusMode: String,
        limit: Int,
    ): List<String>

    @Query(FEED_SCOPED_FORMATTED_CORR_INBOX_IDS_SQL)
    suspend fun getFeedScopedFormattedCorrelatedInboxIds(
        feedId: String,
        statusMode: String,
        formatMode: String,
        limit: Int,
    ): List<String>

    @Query(FEED_SCOPED_INBOX_IDS_SQL)
    suspend fun getFeedScopedFormattedInboxIds(
        feedId: String,
        statusMode: String,
        formatMode: String,
        limit: Int,
    ): List<String>

    suspend fun getFeedScopedInboxIds(
        feedId: String,
        statusMode: String = INBOX_SQL_MODE_ALL,
        formatMode: String = INBOX_SQL_MODE_ALL,
        limit: Int,
    ): List<String> =
        when {
            formatMode == INBOX_SQL_MODE_ALL ->
                getFeedScopedAllFormatInboxIds(feedId, statusMode, limit)
            limit <= INBOX_CORRELATED_FAST_PATH_MAX_LIMIT ->
                getFeedScopedFormattedCorrelatedInboxIds(feedId, statusMode, formatMode, limit)
            else -> getFeedScopedFormattedInboxIds(feedId, statusMode, formatMode, limit)
        }

    @Query(TAG_SCOPED_ALL_FORMAT_INBOX_IDS_SQL)
    suspend fun getTagScopedAllFormatInboxIds(
        tagName: String,
        statusMode: String,
        limit: Int,
    ): List<String>

    @Query(TAG_SCOPED_FORMATTED_CORR_INBOX_IDS_SQL)
    suspend fun getTagScopedFormattedCorrelatedInboxIds(
        tagName: String,
        statusMode: String,
        formatMode: String,
        limit: Int,
    ): List<String>

    @Query(TAG_SCOPED_INBOX_IDS_SQL)
    suspend fun getTagScopedFormattedInboxIds(
        tagName: String,
        statusMode: String,
        formatMode: String,
        limit: Int,
    ): List<String>

    suspend fun getTagScopedInboxIds(
        tagName: String,
        statusMode: String = INBOX_SQL_MODE_ALL,
        formatMode: String = INBOX_SQL_MODE_ALL,
        limit: Int,
    ): List<String> =
        when {
            formatMode == INBOX_SQL_MODE_ALL ->
                getTagScopedAllFormatInboxIds(tagName, statusMode, limit)
            limit <= INBOX_CORRELATED_FAST_PATH_MAX_LIMIT ->
                getTagScopedFormattedCorrelatedInboxIds(tagName, statusMode, formatMode, limit)
            else -> getTagScopedFormattedInboxIds(tagName, statusMode, formatMode, limit)
        }

    @Query(
        "SELECT EXISTS(SELECT 1 FROM entry_state es " +
            "CROSS JOIN entries e ON e.id = es.entryId " +
            "WHERE +e.mergedIntoId IS NULL AND $VISIBLE_IN_FEED_INBOX_WHERE LIMIT 1)"
    )
    suspend fun hasAnyVisibleInboxItem(): Boolean

    @Query(
        "SELECT EXISTS(SELECT 1 FROM collection_entries ce_sc " +
            "CROSS JOIN entries e ON e.id = ce_sc.entryId " +
            "LEFT JOIN entry_state es ON es.entryId = e.id " +
            "WHERE ce_sc.collectionId = :feedId AND $IS_LIVE_ITEM_EXISTS_EC_WHERE " +
            "AND $FEED_ID_SUBQUERY = :feedId LIMIT 1)"
    )
    suspend fun hasAnyFeedScopedInboxItem(feedId: String): Boolean

    @Query(
        "SELECT EXISTS(SELECT 1 FROM collection_specs cs_tg " +
            "CROSS JOIN entries te_tg ON te_tg.id = cs_tg.collectionId " +
            "CROSS JOIN collection_entries ce_tg ON ce_tg.collectionId = cs_tg.collectionId " +
            "CROSS JOIN entries e ON e.id = ce_tg.entryId " +
            "LEFT JOIN entry_state es ON es.entryId = e.id " +
            "WHERE cs_tg.role = 'tag' AND +te_tg.mergedIntoId IS NULL " +
            "AND LOWER(te_tg.title) = LOWER(:tagName) AND $IS_LIVE_ITEM_EXISTS_EC_WHERE LIMIT 1)"
    )
    suspend fun hasAnyTagScopedInboxItem(tagName: String): Boolean

    @Query(IN_PROGRESS_READER_ENTRY_IDS_SQL)
    suspend fun getInProgressReaderEntryIds(limit: Int): List<String>

    @Query(OFFLINE_CACHED_ENTRY_IDS_SQL) suspend fun getOfflineCachedEntryIds(): List<String>

    @Query(COUNT_OFFLINE_CACHED_ENTRIES_SQL) suspend fun countOfflineCachedEntries(): Int

    @Query(STARRED_LIVE_ENTRY_IDS_SQL) suspend fun getStarredLiveEntryIds(): List<String>

    @Query(RECENT_LIVE_INBOX_ENTRY_IDS_SQL)
    suspend fun getRecentLiveInboxEntryIds(limit: Int): List<String>

    @Query("SELECT EXISTS(SELECT 1 $INBOX_FROM_WHERE AND e.id = :id LIMIT 1)")
    suspend fun isLiveInboxEntry(id: String): Boolean

    @Query("SELECT e.id $INBOX_FROM_WHERE AND e.id IN (:ids)")
    suspend fun getLiveInboxEntryIdsIn(ids: List<String>): List<String>

    @Query(
        "SELECT ce.entryId FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "LEFT JOIN entry_state es ON es.entryId = e.id " +
            "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
            "WHERE ce.collectionId = :feedId AND $IS_LIVE_ITEM_WHERE " +
            "AND $FEED_ID_SUBQUERY = :feedId"
    )
    suspend fun getLiveEntryIdsForFeed(feedId: String): List<String>

    @Query(
        "SELECT ce.entryId AS entryId, ce.collectionId AS collectionId, ce.addedAt AS addedAt " +
            "FROM collection_entries ce " +
            "CROSS JOIN feed_sources fs ON fs.collectionId = ce.collectionId " +
            "CROSS JOIN entries fe ON fe.id = fs.collectionId " +
            "WHERE ce.entryId IN (:entryIds) AND +fe.mergedIntoId IS NULL"
    )
    suspend fun getFeedSourceLinksForEntries(entryIds: List<String>): List<FeedEntryLinkRow>

    @Query(LEGACY_FEED_LINKS_FOR_ENTRIES_SQL)
    suspend fun getLegacyFeedLinksForEntries(entryIds: List<String>): List<FeedEntryLinkRow>

    @Query(
        "SELECT entryId AS entryId, MIN(value) AS hackerNewsId " +
            "FROM entry_identifiers " +
            "WHERE entryId IN (:entryIds) AND scheme = 'hacker_news' " +
            "GROUP BY entryId"
    )
    suspend fun getHackerNewsIdsForEntries(entryIds: List<String>): List<EntryHackerNewsIdRow>

    @Query("$INBOX_SELECT_LIST_PREFIX AND e.id IN (:ids)")
    suspend fun getPreviewItemsByIds(ids: List<String>): List<InboxItemRow>

    @Query("$INBOX_SELECT_FULL_PREFIX AND e.id IN (:ids)")
    suspend fun getFullItemsByIds(ids: List<String>): List<InboxItemRow>

    @Query(
        "WITH target_ids(id) AS (" +
            "SELECT ce_m.entryId FROM collection_entries ce_m " +
            "WHERE ce_m.collectionId = :feedId " +
            "UNION " +
            "SELECT ce_u.entryId FROM feed_sources fs_u " +
            "INNER JOIN collection_entries ce_u ON ce_u.collectionId = fs_u.collectionId " +
            "WHERE LOWER(fs_u.feedUrl) = LOWER(:feedUrl)" +
            ") " +
            "$INBOX_FULL_COLUMNS" +
            "FROM target_ids t " +
            "CROSS JOIN entries e ON e.id = t.id " +
            "LEFT JOIN entry_state es ON es.entryId = e.id " +
            "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
            "WHERE $IS_LIVE_ITEM_WHERE"
    )
    suspend fun getItemsForFeed(feedId: String, feedUrl: String): List<InboxItemRow>

    @Query(
        "SELECT e.id AS id, " +
            "$STATUS_EXPR AS status, " +
            "$IS_FAVORITE_EXPR AS isFavorite, " +
            "COALESCE(es.isCachedOffline, 0) AS isCachedOffline, " +
            "$CONTENT_TYPE_EXPR AS contentType, " +
            "es.readAt AS readAt, " +
            "COALESCE(es.progress, 0.0) AS readProgress, " +
            "ec.audioUrl AS audioUrl, " +
            "ec.videoUrl AS videoUrl, " +
            "COALESCE(es.inboxState, 'none') AS inboxState, " +
            "e.kind AS entryKind, " +
            "$IS_FINISHED_EXPR AS isFinished " +
            "$INBOX_FROM_WHERE AND e.id = :id LIMIT 1"
    )
    suspend fun getItemStateById(id: String): ItemStateRow?

    @Query(
        "SELECT e.id AS id, " +
            "$STATUS_EXPR AS status, " +
            "$IS_FAVORITE_EXPR AS isFavorite, " +
            "es.isCachedOffline AS isCachedOffline, " +
            "$CONTENT_TYPE_EXPR AS contentType, " +
            "es.readAt AS readAt, " +
            "es.progress AS readProgress, " +
            "ec.audioUrl AS audioUrl, " +
            "ec.videoUrl AS videoUrl, " +
            "es.inboxState AS inboxState, " +
            "e.kind AS entryKind, " +
            "$IS_FINISHED_EXPR AS isFinished " +
            "FROM entries e " +
            "CROSS JOIN entry_state es ON es.entryId = e.id " +
            "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
            "WHERE e.id IN (:entryIds) " +
            "AND +e.mergedIntoId IS NULL " +
            "AND es.inboxState = 'unread' " +
            "AND NOT $IS_GROUP_DISMISSED_ES_EXPR " +
            "AND NOT $IS_FINISHED_EXPR " +
            "AND NOT $IS_SHADOWED_BY_NEWER_REBROADCAST_EXPR " +
            "AND NOT $IS_PROTECTED_FROM_BATCH_DISMISS_ES_EXPR"
    )
    suspend fun getUnarchivedItemStatesByIds(entryIds: List<String>): List<ItemStateRow>

    @Query(
        "SELECT e.id FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "LEFT JOIN entry_state es ON es.entryId = e.id " +
            "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
            "WHERE ce.collectionId = :feedId " +
            "AND $IS_LIVE_ITEM_WHERE " +
            "AND $FEED_ID_SUBQUERY = :feedId " +
            "AND NOT $IS_ARCHIVED_ES_EXPR " +
            "AND NOT $IS_FINISHED_EXPR " +
            "AND NOT $IS_SHADOWED_BY_NEWER_REBROADCAST_EXPR"
    )
    suspend fun getUnarchivedItemIdsForFeed(feedId: String): List<String>

    @Query("SELECT e.id FROM entries e WHERE e.id IN (:entryIds) AND $IS_FINISHED_EXPR")
    suspend fun getFinishedEntryIdsIn(entryIds: List<String>): List<String>

    @Query(
        "SELECT sub.id FROM (" +
            "SELECT e.id AS id, es.isCachedOffline AS isCachedOffline FROM collection_entries ce " +
            "CROSS JOIN entries e ON e.id = ce.entryId " +
            "CROSS JOIN entry_state es ON es.entryId = e.id " +
            "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
            "WHERE ce.collectionId = :feedId " +
            "AND +e.mergedIntoId IS NULL AND es.inboxState = 'unread' " +
            "AND NOT $IS_GROUP_DISMISSED_ES_EXPR " +
            "AND NOT $IS_FINISHED_EXPR " +
            "AND NOT $IS_SHADOWED_BY_NEWER_REBROADCAST_EXPR " +
            "AND $EFFECTIVE_READ_PROGRESS_EXPR < $PLAYED_OFFLINE_THRESHOLD " +
            "AND (LOWER(COALESCE(ec.contentType, '')) = 'audio' " +
            "OR (ec.audioUrl IS NOT NULL AND ec.audioUrl != '') " +
            "OR (LOWER(COALESCE(e.kind, '')) = 'podcast_episode' " +
            "AND ec.videoUrl IS NOT NULL AND ec.videoUrl != '')) " +
            "ORDER BY COALESCE(e.publishedAt, e.createdAt) DESC, e.createdAt DESC, e.id DESC " +
            "LIMIT :limit" +
            ") sub WHERE sub.isCachedOffline = 0"
    )
    suspend fun getUncachedAudioIdsForFeed(feedId: String, limit: Int): List<String>

    @RawQuery suspend fun searchItemsRaw(query: RoomRawQuery): List<InboxItemRow>

    @Query(
        "SELECT entryId, fallbackFeedTitle FROM entry_content " +
            "WHERE fallbackFeedTitle IS NOT NULL AND TRIM(fallbackFeedTitle) != ''"
    )
    suspend fun getFallbackFeedTitleRows(): List<EntryFallbackFeedTitleRow>

    @Query(
        "SELECT e.id AS entryId, " +
            "snippet(entries_fts, -1, '', '', '…', 14) AS excerpt " +
            "FROM entries_fts " +
            "CROSS JOIN entries e ON e.rowid = entries_fts.rowid " +
            "WHERE +e.mergedIntoId IS NULL AND entries_fts MATCH :tokenMatchQuery " +
            "LIMIT :limit"
    )
    suspend fun searchEntryFtsSnippets(
        tokenMatchQuery: String,
        limit: Int = DEFAULT_FTS_SEARCH_LIMIT,
    ): List<SearchSnippetRow>

    @Query(
        "SELECT ec.entryId AS entryId, " +
            "snippet(entry_content_fts, -1, '', '', '…', 14) AS excerpt " +
            "FROM entry_content_fts " +
            "CROSS JOIN entry_content ec ON ec.rowid = entry_content_fts.rowid " +
            "CROSS JOIN entries e ON e.id = ec.entryId " +
            "WHERE +e.mergedIntoId IS NULL AND entry_content_fts MATCH :tokenMatchQuery " +
            "LIMIT :limit"
    )
    suspend fun searchContentFtsSnippets(
        tokenMatchQuery: String,
        limit: Int = DEFAULT_FTS_SEARCH_LIMIT,
    ): List<SearchSnippetRow>
}

data class EntryContentSyncMetaRow(
    val entryId: String,
    val contentType: String,
    val contentHtmlBytes: Int,
    val audioUrl: String?,
    val videoUrl: String?,
    val duration: String?,
)

data class EntryContentHtmlRow(
    val entryId: String,
    val contentHtml: String?,
)

data class BatchDismissSummaryRow(
    val dismissibleCount: Int = 0,
    val olderThan7DaysCount: Int = 0,
    val olderThan30DaysCount: Int = 0,
    val protectedCount: Int = 0,
    val protectedOlderThan7DaysCount: Int = 0,
    val protectedOlderThan30DaysCount: Int = 0,
)
