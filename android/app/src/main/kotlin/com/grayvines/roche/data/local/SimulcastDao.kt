@file:Suppress("StringLiteralDuplication")

package com.grayvines.roche.data.local

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query

data class FeedLinkViewRow(
    val feedAId: String,
    val feedATitle: String,
    val feedAType: String,
    val feedBId: String,
    val feedBTitle: String,
    val feedBType: String,
    val status: String,
    val origin: String,
    val staticVideoFeedId: String?,
    val updatedAt: String,
)

data class LinkedSiblingEdgeRow(
    val siblingId: String,
    val linkOrigin: String,
    val linkConfidence: Double?,
)

data class EntrySimulcastProjectionRow(
    val entryId: String,
    val linkedCount: Int,
    val hasLinkedAudio: Boolean,
    val hasLinkedVideo: Boolean,
    val hasLinkedPodcast: Boolean,
    val hasLinkedArticle: Boolean,
    val hasLinkedPaper: Boolean,
    val hasLinkedConsumed: Boolean,
    val hasLinkedDismissed: Boolean,
    val isShadowedInGlobalInbox: Boolean,
)

data class LinkCandidateRow(
    val entryId: String,
    val title: String,
    val url: String?,
    val feedId: String?,
    val feedTitle: String?,
    val feedType: String?,
    val entryKind: String,
    val contentType: String,
    val publishedAt: String?,
    val duration: String?,
)

data class CrossFeedEntryLinkCountRow(
    val feedAId: String,
    val feedBId: String,
    val linkCount: Int,
)

private const val OBSERVED_CROSS_FEED_LINKS_QUERY =
    "SELECT CASE WHEN feedA < feedB THEN feedA ELSE feedB END AS feedAId, " +
        "CASE WHEN feedA < feedB THEN feedB ELSE feedA END AS feedBId, " +
        "COUNT(*) AS linkCount FROM (" +
        "SELECT " +
        "(SELECT ce_a.collectionId FROM collection_entries ce_a " +
        "INNER JOIN feed_sources fs_a ON fs_a.collectionId = ce_a.collectionId " +
        "INNER JOIN entries fe_a ON fe_a.id = fs_a.collectionId AND fe_a.mergedIntoId IS NULL " +
        "WHERE ce_a.entryId = el.entry_a_id " +
        "ORDER BY ce_a.addedAt ASC, ce_a.collectionId ASC LIMIT 1) AS feedA, " +
        "(SELECT ce_b.collectionId FROM collection_entries ce_b " +
        "INNER JOIN feed_sources fs_b ON fs_b.collectionId = ce_b.collectionId " +
        "INNER JOIN entries fe_b ON fe_b.id = fs_b.collectionId AND fe_b.mergedIntoId IS NULL " +
        "WHERE ce_b.entryId = el.entry_b_id " +
        "ORDER BY ce_b.addedAt ASC, ce_b.collectionId ASC LIMIT 1) AS feedB " +
        "FROM entry_links el " +
        "INNER JOIN entries ea ON ea.id = el.entry_a_id " +
        "LEFT JOIN entry_state esa ON esa.entryId = ea.id " +
        "INNER JOIN entries eb ON eb.id = el.entry_b_id " +
        "LEFT JOIN entry_state esb ON esb.entryId = eb.id " +
        "WHERE el.status = 'linked' " +
        "AND ea.mergedIntoId IS NULL AND COALESCE(esa.inboxState, 'none') != 'deleted' " +
        "AND eb.mergedIntoId IS NULL AND COALESCE(esb.inboxState, 'none') != 'deleted'" +
        ") WHERE feedA IS NOT NULL AND feedB IS NOT NULL AND feedA != feedB " +
        "GROUP BY feedAId, feedBId"

private const val FEED_LINK_VIEW_SELECT =
    "SELECT fl.feed_a_id AS feedAId, " +
        "COALESCE(NULLIF(TRIM(fs_a.feedTitle), ''), NULLIF(TRIM(e_a.title), ''), fs_a.feedUrl) " +
        "AS feedATitle, " +
        "fs_a.sourceType AS feedAType, " +
        "fl.feed_b_id AS feedBId, " +
        "COALESCE(NULLIF(TRIM(fs_b.feedTitle), ''), NULLIF(TRIM(e_b.title), ''), fs_b.feedUrl) " +
        "AS feedBTitle, " +
        "fs_b.sourceType AS feedBType, " +
        "fl.status AS status, " +
        "fl.origin AS origin, " +
        "fl.static_video_feed_id AS staticVideoFeedId, " +
        "fl.updated_at AS updatedAt " +
        "FROM feed_links fl " +
        "INNER JOIN feed_sources fs_a ON fs_a.collectionId = fl.feed_a_id " +
        "INNER JOIN entries e_a ON e_a.id = fl.feed_a_id " +
        "INNER JOIN feed_sources fs_b ON fs_b.collectionId = fl.feed_b_id " +
        "INNER JOIN entries e_b ON e_b.id = fl.feed_b_id "

private const val ENTRY_SRC_SIMULCAST_RANK_SQL =
    "CASE e_src.kind " +
        "WHEN 'podcast_episode' THEN 0 " +
        "WHEN 'article' THEN 1 " +
        "WHEN 'paper' THEN 2 " +
        "WHEN 'video' THEN 3 " +
        "ELSE 4 END"

private const val ENTRY_SIMULCAST_PROJECTION_COLUMNS =
    "SELECT pairs.srcId AS entryId, " +
        "COUNT(DISTINCT e_sib.id) AS linkedCount, " +
        "MAX(CASE WHEN $ENTRY_SIB_HAS_AUDIO_EXPR THEN 1 ELSE 0 END) AS hasLinkedAudio, " +
        "MAX(CASE WHEN $ENTRY_SIB_HAS_VIDEO_EXPR THEN 1 ELSE 0 END) AS hasLinkedVideo, " +
        "MAX(CASE WHEN $ENTRY_SIB_HAS_PODCAST_EXPR THEN 1 ELSE 0 END) AS hasLinkedPodcast, " +
        "MAX(CASE WHEN $ENTRY_SIB_HAS_ARTICLE_EXPR THEN 1 ELSE 0 END) AS hasLinkedArticle, " +
        "MAX(CASE WHEN $ENTRY_SIB_HAS_PAPER_EXPR THEN 1 ELSE 0 END) AS hasLinkedPaper, " +
        "MAX(CASE WHEN EXISTS (" +
        "SELECT 1 FROM consumption_log cl_s " +
        "WHERE cl_s.entryId = e_sib.id AND cl_s.status = 'consumed'" +
        ") THEN 1 ELSE 0 END) AS hasLinkedConsumed, " +
        "MAX(CASE WHEN COALESCE(es_sib.inboxState, 'none') = 'dismissed' " +
        "THEN 1 ELSE 0 END) AS hasLinkedDismissed, " +
        "MAX(CASE WHEN $ENTRY_SIB_IS_FEED_INBOX_EMISSION_SQL " +
        "AND ($ENTRY_SIB_SIMULCAST_RANK_SQL < $ENTRY_SRC_SIMULCAST_RANK_SQL " +
        "OR ($ENTRY_SIB_SIMULCAST_RANK_SQL = $ENTRY_SRC_SIMULCAST_RANK_SQL " +
        "AND e_sib.id < e_src.id)) " +
        "THEN 1 ELSE 0 END) AS isShadowedInGlobalInbox "

private const val ENTRY_SIMULCAST_PROJECTION_TAIL =
    "INNER JOIN entries e_src ON e_src.id = pairs.srcId " +
        "INNER JOIN entries e_sib ON e_sib.id = pairs.sibId AND e_sib.mergedIntoId IS NULL " +
        "LEFT JOIN entry_content ec_sib ON ec_sib.entryId = e_sib.id " +
        "LEFT JOIN entry_state es_sib ON es_sib.entryId = e_sib.id " +
        "WHERE COALESCE(es_sib.inboxState, 'none') != 'deleted' " +
        "GROUP BY pairs.srcId"

private const val LINK_CANDIDATE_QUERY =
    "SELECT e.id AS entryId, " +
        "e.title AS title, " +
        "e.url AS url, " +
        "fs_p.collectionId AS feedId, " +
        "COALESCE(NULLIF(TRIM(fs_p.feedTitle), ''), NULLIF(TRIM(fe_p.title), ''), " +
        "fs_p.feedUrl, ec.fallbackFeedTitle) AS feedTitle, " +
        "fs_p.sourceType AS feedType, " +
        "e.kind AS entryKind, " +
        "$CONTENT_TYPE_EXPR AS contentType, " +
        "e.publishedAt AS publishedAt, " +
        "ec.duration AS duration " +
        "FROM entries e " +
        "LEFT JOIN entry_state es ON es.entryId = e.id " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "LEFT JOIN feed_sources fs_p ON fs_p.collectionId = (" +
        "SELECT ce_f.collectionId FROM collection_entries ce_f " +
        "INNER JOIN feed_sources fs_f ON fs_f.collectionId = ce_f.collectionId " +
        "WHERE ce_f.entryId = e.id " +
        "ORDER BY ce_f.addedAt ASC, ce_f.collectionId ASC LIMIT 1" +
        ") " +
        "LEFT JOIN entries fe_p ON fe_p.id = fs_p.collectionId " +
        "WHERE $IS_LIVE_ITEM_WHERE " +
        "AND e.kind IN ('article', 'paper', 'video', 'podcast_episode') " +
        "AND e.id != :entryId " +
        "AND NOT EXISTS (SELECT 1 FROM entry_links el_a " +
        "WHERE el_a.entry_a_id = :entryId AND el_a.entry_b_id = e.id AND el_a.status = 'linked') " +
        "AND NOT EXISTS (SELECT 1 FROM entry_links el_b " +
        "WHERE el_b.entry_b_id = :entryId AND el_b.entry_a_id = e.id AND el_b.status = 'linked') " +
        "AND (:likePattern IS NULL " +
        """OR e.title LIKE :likePattern ESCAPE '\' """ +
        "OR COALESCE(fs_p.feedTitle, fe_p.title, ec.fallbackFeedTitle, '') " +
        """LIKE :likePattern ESCAPE '\' """ +
        """OR COALESCE(e.url, '') LIKE :likePattern ESCAPE '\') """ +
        "ORDER BY " +
        "CASE WHEN :sourceFeedId IS NOT NULL " +
        "AND (fs_p.collectionId IS NULL OR fs_p.collectionId != :sourceFeedId) THEN 0 " +
        "WHEN :sourceFeedId IS NULL THEN 0 ELSE 1 END ASC, " +
        "CASE WHEN e.kind != :sourceKind THEN 0 ELSE 1 END ASC, " +
        "COALESCE(e.publishedAt, e.createdAt) DESC, e.id DESC " +
        "LIMIT :limit"

@Dao
interface SimulcastDao {
    // --- `feed_links` ---

    @Query("SELECT * FROM feed_links") suspend fun getAllFeedLinks(): List<FeedLinkEntity>

    @Query("SELECT * FROM feed_links WHERE is_local_dirty = 1")
    suspend fun getDirtyFeedLinks(): List<FeedLinkEntity>

    @Query("SELECT * FROM feed_links WHERE feed_a_id = :feedAId AND feed_b_id = :feedBId LIMIT 1")
    suspend fun getFeedLink(feedAId: String, feedBId: String): FeedLinkEntity?

    @Query(
        "SELECT * FROM feed_links " +
            "WHERE feed_a_id = :feedId OR feed_b_id = :feedId OR static_video_feed_id = :feedId"
    )
    suspend fun getFeedLinksInvolvingFeed(feedId: String): List<FeedLinkEntity>

    @Query(
        "${FEED_LINK_VIEW_SELECT}WHERE fl.status = 'linked' " +
            "AND e_a.mergedIntoId IS NULL AND e_b.mergedIntoId IS NULL " +
            "ORDER BY LOWER(feedATitle) ASC, LOWER(feedBTitle) ASC, " +
            "fl.feed_a_id ASC, fl.feed_b_id ASC"
    )
    suspend fun listActiveFeedLinkViews(): List<FeedLinkViewRow>

    @Query(
        "${FEED_LINK_VIEW_SELECT}WHERE fl.feed_a_id = :feedAId AND fl.feed_b_id = :feedBId LIMIT 1"
    )
    suspend fun getFeedLinkView(feedAId: String, feedBId: String): FeedLinkViewRow?

    @Query(
        "SELECT EXISTS(" +
            "SELECT 1 FROM feed_links " +
            "WHERE status = 'linked' " +
            "AND static_video_feed_id = :feedId " +
            "AND (feed_a_id IN (:peerFeedIds) OR feed_b_id IN (:peerFeedIds)) LIMIT 1)"
    )
    suspend fun isFeedMarkedStaticVideoForPeers(
        feedId: String,
        peerFeedIds: List<String>,
    ): Boolean

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFeedLink(link: FeedLinkEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFeedLinks(links: List<FeedLinkEntity>)

    @Query(
        "DELETE FROM feed_links " +
            "WHERE feed_a_id = :feedId OR feed_b_id = :feedId OR static_video_feed_id = :feedId"
    )
    suspend fun deleteFeedLinksInvolvingFeed(feedId: String)

    @Query(
        "UPDATE feed_links SET is_local_dirty = 0 " +
            "WHERE is_local_dirty = 1 AND feed_a_id = :feedAId AND feed_b_id = :feedBId " +
            "AND hlc = :expectedHlc"
    )
    suspend fun markFeedLinksClean(feedAId: String, feedBId: String, expectedHlc: String)

    @Query(
        "UPDATE feed_links SET is_local_dirty = 0 " +
            "WHERE is_local_dirty = 1 " +
            "AND (feed_a_id || char(31) || feed_b_id || char(31) || hlc) IN (:compositeKeys)"
    )
    suspend fun markFeedLinksCleanByCompositeKeys(compositeKeys: List<String>)

    @Query(
        "UPDATE feed_links SET is_local_dirty = 1 " +
            "WHERE is_local_dirty = 0 AND (feed_a_id || char(31) || feed_b_id) IN (:pairKeys)"
    )
    suspend fun markFeedLinksDirtyByPairKeys(pairKeys: List<String>)

    @Query(
        "UPDATE feed_links SET is_local_dirty = 1 " +
            "WHERE is_local_dirty = 0 AND feed_a_id = :feedAId AND feed_b_id = :feedBId"
    )
    suspend fun markFeedLinkDirty(feedAId: String, feedBId: String)

    @Query(
        "UPDATE feed_links SET is_local_dirty = 1 " +
            "WHERE is_local_dirty = 0 AND (feed_a_id IN (:feedIds) OR feed_b_id IN (:feedIds))"
    )
    suspend fun markFeedLinksDirtyForFeeds(feedIds: List<String>)

    // --- `entry_links` ---

    @Query("SELECT * FROM entry_links") suspend fun getAllEntryLinks(): List<EntryLinkEntity>

    @Query("SELECT * FROM entry_links WHERE is_local_dirty = 1")
    suspend fun getDirtyEntryLinks(): List<EntryLinkEntity>

    @Query(
        "SELECT * FROM entry_links " +
            "WHERE entry_a_id = :entryAId AND entry_b_id = :entryBId LIMIT 1"
    )
    suspend fun getEntryLink(entryAId: String, entryBId: String): EntryLinkEntity?

    @Query("SELECT * FROM entry_links WHERE entry_a_id = :entryId OR entry_b_id = :entryId")
    suspend fun getEntryLinksInvolvingEntry(entryId: String): List<EntryLinkEntity>

    @Query(
        "SELECT * FROM entry_links " +
            "WHERE (entry_a_id = :entryId OR entry_b_id = :entryId) AND status = 'linked' " +
            "ORDER BY entry_a_id ASC, entry_b_id ASC"
    )
    suspend fun getActiveEntryLinksInvolvingEntry(entryId: String): List<EntryLinkEntity>

    @Query(
        "SELECT siblingId FROM (" +
            "SELECT el.entry_b_id AS siblingId FROM entry_links el " +
            "INNER JOIN entries e ON e.id = el.entry_b_id " +
            "LEFT JOIN entry_state es ON es.entryId = e.id " +
            "WHERE el.entry_a_id = :entryId AND el.status = 'linked' " +
            "AND e.mergedIntoId IS NULL AND COALESCE(es.inboxState, 'none') != 'deleted' " +
            "UNION " +
            "SELECT el.entry_a_id AS siblingId FROM entry_links el " +
            "INNER JOIN entries e ON e.id = el.entry_a_id " +
            "LEFT JOIN entry_state es ON es.entryId = e.id " +
            "WHERE el.entry_b_id = :entryId AND el.status = 'linked' " +
            "AND e.mergedIntoId IS NULL AND COALESCE(es.inboxState, 'none') != 'deleted'" +
            ") ORDER BY siblingId ASC"
    )
    suspend fun getLinkedSiblingIdsForEntry(entryId: String): List<String>

    @Query(
        "SELECT el.* FROM entry_links el " +
            "INNER JOIN entries ea ON ea.id = el.entry_a_id " +
            "LEFT JOIN entry_state esa ON esa.entryId = ea.id " +
            "INNER JOIN entries eb ON eb.id = el.entry_b_id " +
            "LEFT JOIN entry_state esb ON esb.entryId = eb.id " +
            "WHERE el.status = 'linked' " +
            "AND (el.entry_a_id IN (:entryIds) OR el.entry_b_id IN (:entryIds)) " +
            "AND ea.mergedIntoId IS NULL AND COALESCE(esa.inboxState, 'none') != 'deleted' " +
            "AND eb.mergedIntoId IS NULL AND COALESCE(esb.inboxState, 'none') != 'deleted' " +
            "ORDER BY el.entry_a_id ASC, el.entry_b_id ASC"
    )
    suspend fun getActiveLiveEntryLinksForEntries(entryIds: List<String>): List<EntryLinkEntity>

    @Query(
        "SELECT pairs.sibId AS siblingId, pairs.origin AS linkOrigin, " +
            "pairs.confidence AS linkConfidence FROM (" +
            "SELECT el.entry_b_id AS sibId, el.origin AS origin, el.confidence AS confidence " +
            "FROM entry_links el WHERE el.entry_a_id = :entryId AND el.status = 'linked' " +
            "UNION ALL " +
            "SELECT el.entry_a_id AS sibId, el.origin AS origin, el.confidence AS confidence " +
            "FROM entry_links el WHERE el.entry_b_id = :entryId AND el.status = 'linked'" +
            ") pairs " +
            "INNER JOIN entries e ON e.id = pairs.sibId " +
            "LEFT JOIN entry_state es ON es.entryId = e.id " +
            "WHERE e.mergedIntoId IS NULL AND COALESCE(es.inboxState, 'none') != 'deleted' " +
            "ORDER BY CASE e.kind " +
            "WHEN 'podcast_episode' THEN 0 WHEN 'article' THEN 1 " +
            "WHEN 'paper' THEN 2 WHEN 'video' THEN 3 ELSE 4 END ASC, e.id ASC"
    )
    suspend fun getLinkedSiblingsForEntry(entryId: String): List<LinkedSiblingEdgeRow>

    @Query(
        "$ENTRY_SIMULCAST_PROJECTION_COLUMNS FROM (" +
            "SELECT el.entry_a_id AS srcId, el.entry_b_id AS sibId FROM entry_links el " +
            "WHERE el.entry_a_id IN (:entryIds) AND el.status = 'linked' " +
            "UNION ALL " +
            "SELECT el.entry_b_id AS srcId, el.entry_a_id AS sibId FROM entry_links el " +
            "WHERE el.entry_b_id IN (:entryIds) AND el.status = 'linked'" +
            ") pairs $ENTRY_SIMULCAST_PROJECTION_TAIL"
    )
    suspend fun getEntrySimulcastProjections(
        entryIds: List<String>
    ): List<EntrySimulcastProjectionRow>

    @Query(
        "$ENTRY_SIMULCAST_PROJECTION_COLUMNS FROM (" +
            "SELECT el.entry_a_id AS srcId, el.entry_b_id AS sibId FROM entry_links el " +
            "WHERE el.status = 'linked' " +
            "UNION ALL " +
            "SELECT el.entry_b_id AS srcId, el.entry_a_id AS sibId FROM entry_links el " +
            "WHERE el.status = 'linked'" +
            ") pairs $ENTRY_SIMULCAST_PROJECTION_TAIL"
    )
    suspend fun getAllEntrySimulcastProjections(): List<EntrySimulcastProjectionRow>

    @Query(OBSERVED_CROSS_FEED_LINKS_QUERY)
    suspend fun countObservedCrossFeedEntryLinks(): List<CrossFeedEntryLinkCountRow>

    @Query(LINK_CANDIDATE_QUERY)
    suspend fun searchLinkCandidates(
        entryId: String,
        sourceFeedId: String?,
        sourceKind: String,
        likePattern: String?,
        limit: Int,
    ): List<LinkCandidateRow>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEntryLink(link: EntryLinkEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEntryLinks(links: List<EntryLinkEntity>)

    @Query("DELETE FROM entry_links WHERE entry_a_id = :entryId OR entry_b_id = :entryId")
    suspend fun deleteEntryLinksInvolvingEntry(entryId: String)

    @Query(
        "UPDATE entry_links SET is_local_dirty = 0 " +
            "WHERE is_local_dirty = 1 AND entry_a_id = :entryAId AND entry_b_id = :entryBId " +
            "AND hlc = :expectedHlc"
    )
    suspend fun markEntryLinksClean(entryAId: String, entryBId: String, expectedHlc: String)

    @Query(
        "UPDATE entry_links SET is_local_dirty = 0 " +
            "WHERE is_local_dirty = 1 " +
            "AND (entry_a_id || char(31) || entry_b_id || char(31) || hlc) IN (:compositeKeys)"
    )
    suspend fun markEntryLinksCleanByCompositeKeys(compositeKeys: List<String>)

    @Query(
        "UPDATE entry_links SET is_local_dirty = 1 " +
            "WHERE is_local_dirty = 0 AND (entry_a_id || char(31) || entry_b_id) IN (:pairKeys)"
    )
    suspend fun markEntryLinksDirtyByPairKeys(pairKeys: List<String>)

    @Query(
        "UPDATE entry_links SET is_local_dirty = 1 " +
            "WHERE is_local_dirty = 0 AND entry_a_id = :entryAId AND entry_b_id = :entryBId"
    )
    suspend fun markEntryLinkDirty(entryAId: String, entryBId: String)

    @Query(
        "UPDATE entry_links SET is_local_dirty = 1 " +
            "WHERE is_local_dirty = 0 " +
            "AND (entry_a_id IN (:entryIds) OR entry_b_id IN (:entryIds))"
    )
    suspend fun markEntryLinksDirtyForEntries(entryIds: List<String>)
}
