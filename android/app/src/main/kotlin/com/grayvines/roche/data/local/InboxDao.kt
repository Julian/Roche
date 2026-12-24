package com.grayvines.roche.data.local

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Transaction
import androidx.room3.Update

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
        "$LIVE_INBOX_IDS_CTE SELECT COUNT(*) " +
            "FROM live_inbox_ids l " +
            "CROSS JOIN entries e ON e.id = l.id " +
            "LEFT JOIN entry_state es ON es.entryId = e.id " +
            "WHERE e.mergedIntoId IS NULL AND COALESCE(es.inboxState, 'none') != 'deleted'"
    )
    suspend fun countItems(): Int

    @Query("$INBOX_SELECT_FULL_PREFIX AND e.id = :id LIMIT 1")
    suspend fun getItemById(id: String): InboxItemRow?

    @Query(LIVE_RAW_PREVIEW_BY_IDS_SQL)
    suspend fun getRawPreviewRowsByIds(ids: List<String>): List<RawInboxPreviewRow>

    @Query(COUNT_VISIBLE_UNREAD_INBOX_SQL) suspend fun countVisibleUnreadInboxItems(): Int

    @Query(VISIBLE_UNREAD_INBOX_IDS_SQL)
    suspend fun getVisibleUnreadInboxIds(
        formatMode: String = "all",
        limit: Int,
    ): List<String>

    @Query(VISIBLE_RECENT_INBOX_IDS_SQL)
    suspend fun getVisibleRecentInboxIds(
        statusMode: String = "all",
        formatMode: String = "all",
        limit: Int,
    ): List<String>

    @Query(VISIBLE_STARRED_INBOX_IDS_SQL)
    suspend fun getVisibleStarredInboxIds(
        formatMode: String = "all",
        limit: Int,
    ): List<String>

    @Query(VISIBLE_FINISHED_INBOX_IDS_SQL)
    suspend fun getVisibleFinishedInboxIds(
        formatMode: String = "all",
        limit: Int,
    ): List<String>

    @Query(FEED_SCOPED_INBOX_IDS_SQL)
    suspend fun getFeedScopedInboxIds(
        feedId: String,
        statusMode: String = "all",
        formatMode: String = "all",
        limit: Int,
    ): List<String>

    @Query(TAG_SCOPED_INBOX_IDS_SQL)
    suspend fun getTagScopedInboxIds(
        tagName: String,
        statusMode: String = "all",
        formatMode: String = "all",
        limit: Int,
    ): List<String>

    @Query(VISIBLE_UNREAD_BATCH_DISMISS_SUMMARY_SQL)
    suspend fun getVisibleUnreadBatchDismissSummary(
        formatMode: String = "all",
        cutoff7dIso: String,
        cutoff30dIso: String,
    ): BatchDismissSummaryRow

    @Query(VISIBLE_STARRED_BATCH_DISMISS_SUMMARY_SQL)
    suspend fun getVisibleStarredBatchDismissSummary(
        formatMode: String = "all",
        cutoff7dIso: String,
        cutoff30dIso: String,
    ): BatchDismissSummaryRow

    @Query(FEED_SCOPED_BATCH_DISMISS_SUMMARY_SQL)
    suspend fun getFeedScopedBatchDismissSummary(
        feedId: String,
        starredOnly: Boolean = false,
        formatMode: String = "all",
        cutoff7dIso: String,
        cutoff30dIso: String,
    ): BatchDismissSummaryRow

    @Query(TAG_SCOPED_BATCH_DISMISS_SUMMARY_SQL)
    suspend fun getTagScopedBatchDismissSummary(
        tagName: String,
        starredOnly: Boolean = false,
        formatMode: String = "all",
        cutoff7dIso: String,
        cutoff30dIso: String,
    ): BatchDismissSummaryRow

    @Query(BATCH_DISMISSIBLE_UNREAD_INBOX_IDS_SQL)
    suspend fun getBatchDismissibleUnreadInboxIds(
        formatMode: String = "all",
        cutoffIso: String? = null,
        limit: Int,
    ): List<String>

    @Query(BATCH_DISMISSIBLE_STARRED_INBOX_IDS_SQL)
    suspend fun getBatchDismissibleStarredInboxIds(
        formatMode: String = "all",
        cutoffIso: String? = null,
        limit: Int,
    ): List<String>

    @Query(FEED_SCOPED_BATCH_DISMISSIBLE_IDS_SQL)
    suspend fun getFeedScopedBatchDismissibleIds(
        feedId: String,
        formatMode: String = "all",
        cutoffIso: String? = null,
        limit: Int,
    ): List<String>

    @Query(TAG_SCOPED_BATCH_DISMISSIBLE_IDS_SQL)
    suspend fun getTagScopedBatchDismissibleIds(
        tagName: String,
        formatMode: String = "all",
        cutoffIso: String? = null,
        limit: Int,
    ): List<String>

    @Query(
        "SELECT EXISTS(SELECT 1 FROM entry_state es " +
            "INNER JOIN entries e ON e.id = es.entryId " +
            "WHERE e.mergedIntoId IS NULL AND $VISIBLE_IN_FEED_INBOX_WHERE LIMIT 1)"
    )
    suspend fun hasAnyVisibleInboxItem(): Boolean

    @Query(
        "SELECT EXISTS(SELECT 1 FROM collection_entries ce_sc " +
            "INNER JOIN entries e ON e.id = ce_sc.entryId " +
            "LEFT JOIN entry_state es ON es.entryId = e.id " +
            "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
            "WHERE ce_sc.collectionId = :feedId AND $IS_LIVE_ITEM_WHERE " +
            "AND $FEED_ID_SUBQUERY = :feedId LIMIT 1)"
    )
    suspend fun hasAnyFeedScopedInboxItem(feedId: String): Boolean

    @Query(
        "SELECT EXISTS(SELECT 1 FROM collection_specs cs_tg " +
            "INNER JOIN entries te_tg ON te_tg.id = cs_tg.collectionId " +
            "INNER JOIN collection_entries ce_tg ON ce_tg.collectionId = cs_tg.collectionId " +
            "INNER JOIN entries e ON e.id = ce_tg.entryId " +
            "LEFT JOIN entry_state es ON es.entryId = e.id " +
            "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
            "WHERE cs_tg.role = 'tag' AND te_tg.mergedIntoId IS NULL " +
            "AND LOWER(te_tg.title) = LOWER(:tagName) AND $IS_LIVE_ITEM_WHERE LIMIT 1)"
    )
    suspend fun hasAnyTagScopedInboxItem(tagName: String): Boolean

    @Query(IN_PROGRESS_READER_ENTRY_IDS_SQL)
    suspend fun getInProgressReaderEntryIds(limit: Int): List<String>

    @Query(OFFLINE_CACHED_ENTRY_IDS_SQL) suspend fun getOfflineCachedEntryIds(): List<String>

    @Query(COUNT_OFFLINE_CACHED_ENTRIES_SQL) suspend fun countOfflineCachedEntries(): Int

    @Query(STARRED_LIVE_ENTRY_IDS_SQL) suspend fun getStarredLiveEntryIds(): List<String>

    @Query(
        "$LIVE_INBOX_IDS_CTE SELECT e.id " +
            "$INBOX_CTE_FROM_WHERE $INBOX_ORDER_BY_DESC LIMIT :limit"
    )
    suspend fun getRecentLiveInboxEntryIds(limit: Int): List<String>

    @Query("SELECT EXISTS(SELECT 1 $INBOX_FROM_WHERE AND e.id = :id LIMIT 1)")
    suspend fun isLiveInboxEntry(id: String): Boolean

    @Query("SELECT e.id $INBOX_FROM_WHERE AND e.id IN (:ids)")
    suspend fun getLiveInboxEntryIdsIn(ids: List<String>): List<String>

    @Query(
        "SELECT ce.entryId FROM collection_entries ce " +
            "INNER JOIN entries e ON e.id = ce.entryId " +
            "LEFT JOIN entry_state es ON es.entryId = e.id " +
            "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
            "WHERE ce.collectionId = :feedId AND $IS_LIVE_ITEM_WHERE " +
            "AND $FEED_ID_SUBQUERY = :feedId"
    )
    suspend fun getLiveEntryIdsForFeed(feedId: String): List<String>

    @Query(
        "SELECT ce.entryId AS entryId, ce.collectionId AS collectionId, ce.addedAt AS addedAt " +
            "FROM collection_entries ce " +
            "INNER JOIN feed_sources fs ON fs.collectionId = ce.collectionId " +
            "INNER JOIN entries fe ON fe.id = fs.collectionId " +
            "WHERE ce.entryId IN (:entryIds) AND fe.mergedIntoId IS NULL"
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
        "$INBOX_SELECT_FULL_PREFIX AND (" +
            "EXISTS (SELECT 1 FROM collection_entries ce_m " +
            "WHERE ce_m.entryId = e.id AND ce_m.collectionId = :feedId) " +
            "OR EXISTS (SELECT 1 FROM collection_entries ce_u " +
            "INNER JOIN feed_sources fs_u ON fs_u.collectionId = ce_u.collectionId " +
            "WHERE ce_u.entryId = e.id AND LOWER(fs_u.feedUrl) = LOWER(:feedUrl)))"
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
            "INNER JOIN entry_state es ON es.entryId = e.id " +
            "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
            "WHERE e.id IN (:entryIds) " +
            "AND e.mergedIntoId IS NULL " +
            "AND es.inboxState = 'unread' " +
            "AND NOT $IS_GROUP_DISMISSED_ES_EXPR " +
            "AND NOT $IS_FINISHED_EXPR " +
            "AND NOT $IS_PROTECTED_FROM_BATCH_DISMISS_ES_EXPR"
    )
    suspend fun getUnarchivedItemStatesByIds(entryIds: List<String>): List<ItemStateRow>

    @Query(
        "SELECT e.id FROM collection_entries ce " +
            "INNER JOIN entries e ON e.id = ce.entryId " +
            "LEFT JOIN entry_state es ON es.entryId = e.id " +
            "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
            "WHERE ce.collectionId = :feedId " +
            "AND $IS_LIVE_ITEM_WHERE " +
            "AND $FEED_ID_SUBQUERY = :feedId " +
            "AND NOT $IS_ARCHIVED_ES_EXPR " +
            "AND NOT $IS_FINISHED_EXPR"
    )
    suspend fun getUnarchivedItemIdsForFeed(feedId: String): List<String>

    @Query("SELECT e.id FROM entries e WHERE e.id IN (:entryIds) AND $IS_FINISHED_EXPR")
    suspend fun getFinishedEntryIdsIn(entryIds: List<String>): List<String>

    @Query(
        "SELECT sub.id FROM (" +
            "SELECT e.id AS id, es.isCachedOffline AS isCachedOffline FROM entries e " +
            "INNER JOIN entry_state es ON es.entryId = e.id " +
            "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
            "WHERE e.mergedIntoId IS NULL AND es.inboxState = 'unread' " +
            "AND NOT $IS_GROUP_DISMISSED_ES_EXPR " +
            "AND NOT $IS_FINISHED_EXPR " +
            "AND (es.readAt IS NULL OR es.readAt = '') " +
            "AND (LOWER(COALESCE(ec.contentType, '')) = 'audio' " +
            "OR (ec.audioUrl IS NOT NULL AND ec.audioUrl != '') " +
            "OR (LOWER(COALESCE(e.kind, '')) = 'podcast_episode' " +
            "AND ec.videoUrl IS NOT NULL AND ec.videoUrl != '')) " +
            "AND EXISTS (SELECT 1 FROM collection_entries ce " +
            "WHERE ce.entryId = e.id AND ce.collectionId = :feedId) " +
            "ORDER BY COALESCE(e.publishedAt, e.createdAt) DESC, e.createdAt DESC, e.id DESC " +
            "LIMIT :limit" +
            ") sub WHERE sub.isCachedOffline = 0"
    )
    suspend fun getUncachedAudioIdsForFeed(feedId: String, limit: Int): List<String>

    @Query(
        "$INBOX_SELECT_SEARCH_PREFIX AND (" +
            "e.rowid IN (SELECT rowid FROM entries_fts WHERE entries_fts MATCH :tokenMatchQuery) " +
            "OR e.id IN (SELECT ec2.entryId FROM entry_content ec2 " +
            "INNER JOIN entry_content_fts ON ec2.rowid = entry_content_fts.rowid " +
            "WHERE entry_content_fts MATCH :tokenMatchQuery) " +
            "OR EXISTS (SELECT 1 FROM collection_entries ce_ft " +
            "INNER JOIN feed_sources fs_ft ON fs_ft.collectionId = ce_ft.collectionId " +
            "INNER JOIN entries fe_ft ON fe_ft.id = fs_ft.collectionId " +
            "INNER JOIN entries_fts ON fe_ft.rowid = entries_fts.rowid " +
            "WHERE ce_ft.entryId = e.id AND entries_fts MATCH :tokenMatchQuery) " +
            "OR EXISTS (SELECT 1 FROM collection_entries ce_tg " +
            "INNER JOIN collection_specs cs_tg ON cs_tg.collectionId = ce_tg.collectionId " +
            "INNER JOIN entries te_tg ON te_tg.id = cs_tg.collectionId " +
            "WHERE ce_tg.entryId = e.id AND cs_tg.role = 'tag' AND te_tg.mergedIntoId IS NULL " +
            "AND te_tg.title LIKE :likePattern ESCAPE '\\')" +
            ") ORDER BY COALESCE(e.publishedAt, e.createdAt) DESC LIMIT :limit"
    )
    suspend fun searchSingleTokenFullItems(
        tokenMatchQuery: String,
        likePattern: String,
        limit: Int = DEFAULT_FTS_SEARCH_LIMIT,
    ): List<InboxItemRow>

    @Query(
        "SELECT e.id FROM entries e " +
            "LEFT JOIN entry_state es ON es.entryId = e.id " +
            "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
            "INNER JOIN entries_fts ON e.rowid = entries_fts.rowid " +
            "WHERE $IS_LIVE_ITEM_WHERE " +
            "AND entries_fts MATCH :tokenMatchQuery " +
            "UNION " +
            "SELECT ec.entryId FROM entry_content ec " +
            "LEFT JOIN entry_state es2 ON es2.entryId = ec.entryId " +
            "INNER JOIN entries e2 ON e2.id = ec.entryId " +
            "INNER JOIN entry_content_fts ON ec.rowid = entry_content_fts.rowid " +
            "WHERE e2.mergedIntoId IS NULL " +
            "AND COALESCE(es2.inboxState, 'none') != 'deleted' " +
            "AND entry_content_fts MATCH :tokenMatchQuery " +
            "UNION " +
            "SELECT ce.entryId FROM collection_entries ce " +
            "INNER JOIN entry_state es3 ON es3.entryId = ce.entryId " +
            "INNER JOIN entries e3 ON e3.id = ce.entryId " +
            "INNER JOIN feed_sources fs ON fs.collectionId = ce.collectionId " +
            "INNER JOIN entries fe ON fe.id = fs.collectionId " +
            "INNER JOIN entries_fts ON fe.rowid = entries_fts.rowid " +
            "WHERE e3.mergedIntoId IS NULL AND es3.inboxState IN ('unread', 'dismissed') " +
            "AND entries_fts MATCH :tokenMatchQuery " +
            "LIMIT :limit"
    )
    suspend fun matchItemIdsForFtsToken(
        tokenMatchQuery: String,
        limit: Int = DEFAULT_FTS_TOKEN_ID_LIMIT,
    ): List<String>

    @Query(
        "SELECT DISTINCT ce.entryId FROM collection_entries ce " +
            "INNER JOIN collection_specs cs ON cs.collectionId = ce.collectionId " +
            "INNER JOIN entries te ON te.id = cs.collectionId " +
            "INNER JOIN entries e ON e.id = ce.entryId " +
            "LEFT JOIN entry_state es ON es.entryId = e.id " +
            "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
            "WHERE cs.role = 'tag' AND te.mergedIntoId IS NULL " +
            "AND $IS_LIVE_ITEM_WHERE " +
            "AND te.title LIKE :likePattern ESCAPE '\\' " +
            "LIMIT :limit"
    )
    suspend fun matchItemIdsByTagLike(
        likePattern: String,
        limit: Int = DEFAULT_FTS_TOKEN_ID_LIMIT,
    ): List<String>

    @Query(
        "$INBOX_SELECT_SEARCH_PREFIX AND e.id IN (:ids) " +
            "ORDER BY COALESCE(e.publishedAt, e.createdAt) DESC LIMIT :limit"
    )
    suspend fun getSearchItemsByIdsChunk(
        ids: List<String>,
        limit: Int = DEFAULT_FTS_SEARCH_LIMIT,
    ): List<InboxItemRow>

    @Query(
        "$INBOX_SELECT_SEARCH_PREFIX AND EXISTS (" +
            "SELECT 1 FROM collection_entries ce_tg " +
            "INNER JOIN collection_specs cs_tg ON cs_tg.collectionId = ce_tg.collectionId " +
            "INNER JOIN entries te_tg ON te_tg.id = cs_tg.collectionId " +
            "WHERE ce_tg.entryId = e.id AND cs_tg.role = 'tag' AND te_tg.mergedIntoId IS NULL " +
            "AND te_tg.title LIKE :likePattern ESCAPE '\\'" +
            ") ORDER BY COALESCE(e.publishedAt, e.createdAt) DESC LIMIT :limit"
    )
    suspend fun searchItemsByTagOnly(
        likePattern: String,
        limit: Int = DEFAULT_FTS_SEARCH_LIMIT,
    ): List<InboxItemRow>

    @Query(
        "SELECT e.id AS entryId, " +
            "snippet(entries_fts, -1, '', '', '…', 14) AS excerpt " +
            "FROM entries e " +
            "INNER JOIN entries_fts ON e.rowid = entries_fts.rowid " +
            "WHERE e.mergedIntoId IS NULL AND entries_fts MATCH :tokenMatchQuery " +
            "LIMIT :limit"
    )
    suspend fun searchEntryFtsSnippets(
        tokenMatchQuery: String,
        limit: Int = DEFAULT_FTS_SEARCH_LIMIT,
    ): List<SearchSnippetRow>

    @Query(
        "SELECT ec.entryId AS entryId, " +
            "snippet(entry_content_fts, -1, '', '', '…', 14) AS excerpt " +
            "FROM entry_content ec " +
            "INNER JOIN entries e ON e.id = ec.entryId " +
            "INNER JOIN entry_content_fts ON ec.rowid = entry_content_fts.rowid " +
            "WHERE e.mergedIntoId IS NULL AND entry_content_fts MATCH :tokenMatchQuery " +
            "LIMIT :limit"
    )
    suspend fun searchContentFtsSnippets(
        tokenMatchQuery: String,
        limit: Int = DEFAULT_FTS_SEARCH_LIMIT,
    ): List<SearchSnippetRow>

    @Transaction
    suspend fun searchFullItemsByTokens(
        tokenQueries: List<String>,
        likePattern: String,
        limit: Int = DEFAULT_FTS_SEARCH_LIMIT,
    ): List<InboxItemRow> =
        when (tokenQueries.size) {
            0 -> searchItemsByTagOnly(likePattern, limit)
            1 -> searchSingleTokenFullItems(tokenQueries.single(), likePattern, limit)
            else -> executeMultiTokenSearch(tokenQueries, likePattern, limit)
        }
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
