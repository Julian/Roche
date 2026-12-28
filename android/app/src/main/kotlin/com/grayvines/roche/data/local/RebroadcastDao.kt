@file:Suppress("StringLiteralDuplication")

package com.grayvines.roche.data.local

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query

data class EntryRebroadcastProjectionRow(
    val entryId: String,
    val isRebroadcast: Boolean,
    val isUpdatedRebroadcast: Boolean,
    val rebroadcastEditionCount: Int,
    val isConsumedByRebroadcast: Boolean,
    val isDismissedByRebroadcast: Boolean,
    val isShadowedByNewerRebroadcast: Boolean,
    val carryOverProgress: Double? = null,
)

data class SimulcastOnlyHandledStateRow(
    val entryId: String,
    val isSimulcastConsumed: Boolean,
    val isSimulcastDismissed: Boolean,
)

private const val REBROADCAST_LIVE_ENTRY_JOIN =
    "INNER JOIN entries e_p ON e_p.id = p.peerId AND e_p.mergedIntoId IS NULL " +
        "LEFT JOIN entry_state es_p ON es_p.entryId = e_p.id "

private const val REBROADCAST_PEER_CONSUMED_EXPR =
    "(EXISTS (SELECT 1 FROM consumption_log cl_p " +
        "WHERE cl_p.entryId = e_p.id AND cl_p.status = 'consumed') " +
        "OR EXISTS (SELECT 1 FROM entry_links el_pa " +
        "INNER JOIN entries e_ps ON e_ps.id = el_pa.entry_b_id " +
        "LEFT JOIN entry_state es_ps ON es_ps.entryId = e_ps.id " +
        "WHERE el_pa.entry_a_id = e_p.id AND el_pa.status = 'linked' " +
        "AND e_ps.mergedIntoId IS NULL AND COALESCE(es_ps.inboxState, 'none') != 'deleted' " +
        "AND EXISTS (SELECT 1 FROM consumption_log cl_ps " +
        "WHERE cl_ps.entryId = e_ps.id AND cl_ps.status = 'consumed')) " +
        "OR EXISTS (SELECT 1 FROM entry_links el_pb " +
        "INNER JOIN entries e_ps ON e_ps.id = el_pb.entry_a_id " +
        "LEFT JOIN entry_state es_ps ON es_ps.entryId = e_ps.id " +
        "WHERE el_pb.entry_b_id = e_p.id AND el_pb.status = 'linked' " +
        "AND e_ps.mergedIntoId IS NULL AND COALESCE(es_ps.inboxState, 'none') != 'deleted' " +
        "AND EXISTS (SELECT 1 FROM consumption_log cl_ps " +
        "WHERE cl_ps.entryId = e_ps.id AND cl_ps.status = 'consumed')))"

private const val REBROADCAST_PEER_DISMISSED_EXPR =
    "(COALESCE(es_p.inboxState, 'none') = 'dismissed' " +
        "OR EXISTS (SELECT 1 FROM entry_links el_da " +
        "INNER JOIN entries e_ps ON e_ps.id = el_da.entry_b_id " +
        "LEFT JOIN entry_state es_ps ON es_ps.entryId = e_ps.id " +
        "WHERE el_da.entry_a_id = e_p.id AND el_da.status = 'linked' " +
        "AND e_ps.mergedIntoId IS NULL AND COALESCE(es_ps.inboxState, 'none') = 'dismissed') " +
        "OR EXISTS (SELECT 1 FROM entry_links el_db " +
        "INNER JOIN entries e_ps ON e_ps.id = el_db.entry_a_id " +
        "LEFT JOIN entry_state es_ps ON es_ps.entryId = e_ps.id " +
        "WHERE el_db.entry_b_id = e_p.id AND el_db.status = 'linked' " +
        "AND e_ps.mergedIntoId IS NULL AND COALESCE(es_ps.inboxState, 'none') = 'dismissed'))"

private const val ENTRY_REBROADCAST_PROJECTION_QUERY =
    "SELECT src.entryId AS entryId, " +
        "MAX(src.isReb) AS isRebroadcast, " +
        "MAX(src.isUpd) AS isUpdatedRebroadcast, " +
        "CASE WHEN COUNT(DISTINCT src.peerId) > 0 THEN COUNT(DISTINCT src.peerId) + 1 ELSE 0 END " +
        "AS rebroadcastEditionCount, " +
        "MAX(src.consumedByPeer) AS isConsumedByRebroadcast, " +
        "MAX(src.dismissedByPeer) AS isDismissedByRebroadcast, " +
        "MAX(src.shadowedByNewer) AS isShadowedByNewerRebroadcast, " +
        "(SELECT rp.progress FROM (" +
        "SELECT COALESCE(es_rp1.progress, 0.0) AS progress, " +
        "strftime('%Y-%m-%dT%H:%M:%fZ', NULLIF(TRIM(es_rp1.interactionUpdatedAt), '')) AS ts, " +
        "e_rp1.id AS id FROM rebroadcast_links rl_rp1 " +
        "INNER JOIN entries e_rp1 ON e_rp1.id = rl_rp1.rebroadcast_entry_id " +
        "INNER JOIN entry_state es_rp1 ON es_rp1.entryId = e_rp1.id " +
        "WHERE rl_rp1.original_entry_id = src.entryId AND rl_rp1.status = 'linked' " +
        "AND rl_rp1.has_updates = 0 AND e_rp1.mergedIntoId IS NULL " +
        "AND COALESCE(es_rp1.inboxState, 'none') != 'deleted' " +
        "AND COALESCE(es_rp1.progress, 0.0) > 0.0 AND COALESCE(es_rp1.progress, 0.0) < 1.0 " +
        "UNION ALL " +
        "SELECT COALESCE(es_rp2.progress, 0.0) AS progress, " +
        "strftime('%Y-%m-%dT%H:%M:%fZ', NULLIF(TRIM(es_rp2.interactionUpdatedAt), '')) AS ts, " +
        "e_rp2.id AS id FROM rebroadcast_links rl_rp2 " +
        "INNER JOIN entries e_rp2 ON e_rp2.id = rl_rp2.original_entry_id " +
        "INNER JOIN entry_state es_rp2 ON es_rp2.entryId = e_rp2.id " +
        "WHERE rl_rp2.rebroadcast_entry_id = src.entryId AND rl_rp2.status = 'linked' " +
        "AND rl_rp2.has_updates = 0 AND e_rp2.mergedIntoId IS NULL " +
        "AND COALESCE(es_rp2.inboxState, 'none') != 'deleted' " +
        "AND COALESCE(es_rp2.progress, 0.0) > 0.0 AND COALESCE(es_rp2.progress, 0.0) < 1.0" +
        ") rp " +
        "LEFT JOIN entry_state es_self ON es_self.entryId = src.entryId " +
        "WHERE COALESCE(es_self.progress, 0.0) < 1.0 AND (" +
        "COALESCE(es_self.progress, 0.0) <= 0.0 " +
        "OR ((es_self.interactionUpdatedAt IS NULL OR TRIM(es_self.interactionUpdatedAt) = '') " +
        "AND (rp.ts IS NOT NULL OR rp.progress > COALESCE(es_self.progress, 0.0))) " +
        "OR (es_self.interactionUpdatedAt IS NOT NULL AND TRIM(es_self.interactionUpdatedAt) != '' " +
        "AND rp.ts IS NOT NULL AND (" +
        "rp.ts > strftime('%Y-%m-%dT%H:%M:%fZ', es_self.interactionUpdatedAt) " +
        "OR (rp.ts = strftime('%Y-%m-%dT%H:%M:%fZ', es_self.interactionUpdatedAt) " +
        "AND rp.progress > COALESCE(es_self.progress, 0.0))))) " +
        "ORDER BY rp.ts DESC NULLS LAST, rp.progress DESC, rp.id ASC LIMIT 1) " +
        "AS carryOverProgress " +
        "FROM (" +
        "SELECT p.srcId AS entryId, p.peerId AS peerId, " +
        "CASE WHEN p.dir = 'older_peer' THEN 1 ELSE 0 END AS isReb, " +
        "CASE WHEN p.dir = 'older_peer' AND p.hasUpdates != 0 THEN 1 ELSE 0 END AS isUpd, " +
        "CASE WHEN (p.dir = 'newer_peer' OR (p.dir = 'older_peer' AND p.hasUpdates = 0)) " +
        "AND $REBROADCAST_PEER_CONSUMED_EXPR THEN 1 ELSE 0 END AS consumedByPeer, " +
        "CASE WHEN (p.dir = 'newer_peer' OR (p.dir = 'older_peer' AND p.hasUpdates = 0)) " +
        "AND $REBROADCAST_PEER_DISMISSED_EXPR THEN 1 ELSE 0 END AS dismissedByPeer, " +
        "CASE WHEN p.dir = 'newer_peer' " +
        "AND COALESCE(es_p.inboxState, 'none') IN ('unread', 'dismissed') " +
        "THEN 1 ELSE 0 END AS shadowedByNewer " +
        "FROM (" +
        "SELECT rl.original_entry_id AS srcId, rl.rebroadcast_entry_id AS peerId, " +
        "'newer_peer' AS dir, rl.has_updates AS hasUpdates " +
        "FROM rebroadcast_links rl " +
        "WHERE rl.original_entry_id IN (:entryIds) AND rl.status = 'linked' " +
        "UNION ALL " +
        "SELECT rl.rebroadcast_entry_id AS srcId, rl.original_entry_id AS peerId, " +
        "'older_peer' AS dir, rl.has_updates AS hasUpdates " +
        "FROM rebroadcast_links rl " +
        "WHERE rl.rebroadcast_entry_id IN (:entryIds) AND rl.status = 'linked'" +
        ") p $REBROADCAST_LIVE_ENTRY_JOIN" +
        "WHERE COALESCE(es_p.inboxState, 'none') != 'deleted' " +
        "UNION ALL " +
        "SELECT sp.srcId AS entryId, NULL AS peerId, " +
        "0 AS isReb, 0 AS isUpd, " +
        "CASE WHEN (sp.dir = 'newer_peer' OR (sp.dir = 'older_peer' AND sp.hasUpdates = 0)) " +
        "AND $REBROADCAST_PEER_CONSUMED_EXPR THEN 1 ELSE 0 END AS consumedByPeer, " +
        "CASE WHEN (sp.dir = 'newer_peer' OR (sp.dir = 'older_peer' AND sp.hasUpdates = 0)) " +
        "AND $REBROADCAST_PEER_DISMISSED_EXPR THEN 1 ELSE 0 END AS dismissedByPeer, " +
        "0 AS shadowedByNewer " +
        "FROM (" +
        "SELECT sim.srcId AS srcId, rl.rebroadcast_entry_id AS peerId, " +
        "'newer_peer' AS dir, rl.has_updates AS hasUpdates " +
        "FROM (" +
        "SELECT el.entry_a_id AS srcId, el.entry_b_id AS simId FROM entry_links el " +
        "WHERE el.entry_a_id IN (:entryIds) AND el.status = 'linked' " +
        "UNION ALL " +
        "SELECT el.entry_b_id AS srcId, el.entry_a_id AS simId FROM entry_links el " +
        "WHERE el.entry_b_id IN (:entryIds) AND el.status = 'linked'" +
        ") sim " +
        "INNER JOIN entries e_sim ON e_sim.id = sim.simId AND e_sim.mergedIntoId IS NULL " +
        "LEFT JOIN entry_state es_sim ON es_sim.entryId = e_sim.id " +
        "INNER JOIN rebroadcast_links rl ON rl.original_entry_id = sim.simId AND rl.status = 'linked' " +
        "WHERE COALESCE(es_sim.inboxState, 'none') != 'deleted' " +
        "UNION ALL " +
        "SELECT sim.srcId AS srcId, rl.original_entry_id AS peerId, " +
        "'older_peer' AS dir, rl.has_updates AS hasUpdates " +
        "FROM (" +
        "SELECT el.entry_a_id AS srcId, el.entry_b_id AS simId FROM entry_links el " +
        "WHERE el.entry_a_id IN (:entryIds) AND el.status = 'linked' " +
        "UNION ALL " +
        "SELECT el.entry_b_id AS srcId, el.entry_a_id AS simId FROM entry_links el " +
        "WHERE el.entry_b_id IN (:entryIds) AND el.status = 'linked'" +
        ") sim " +
        "INNER JOIN entries e_sim ON e_sim.id = sim.simId AND e_sim.mergedIntoId IS NULL " +
        "LEFT JOIN entry_state es_sim ON es_sim.entryId = e_sim.id " +
        "INNER JOIN rebroadcast_links rl ON rl.rebroadcast_entry_id = sim.simId " +
        "AND rl.status = 'linked' AND rl.has_updates = 0 " +
        "WHERE COALESCE(es_sim.inboxState, 'none') != 'deleted'" +
        ") sp " +
        "INNER JOIN entries e_p ON e_p.id = sp.peerId AND e_p.mergedIntoId IS NULL " +
        "LEFT JOIN entry_state es_p ON es_p.entryId = e_p.id " +
        "WHERE COALESCE(es_p.inboxState, 'none') != 'deleted' " +
        "UNION ALL " +
        "SELECT rc.entry_id AS entryId, NULL AS peerId, " +
        "1 AS isReb, " +
        "CASE WHEN rc.has_updates != 0 THEN 1 ELSE 0 END AS isUpd, " +
        "0 AS consumedByPeer, 0 AS dismissedByPeer, 0 AS shadowedByNewer " +
        "FROM rebroadcast_cues rc " +
        "WHERE rc.entry_id IN (:entryIds) AND rc.status = 'detected' " +
        "AND NOT EXISTS (SELECT 1 FROM rebroadcast_links rl_cg1 " +
        "INNER JOIN entries e_cg1 ON e_cg1.id = rl_cg1.rebroadcast_entry_id " +
        "LEFT JOIN entry_state es_cg1 ON es_cg1.entryId = e_cg1.id " +
        "WHERE rl_cg1.original_entry_id = rc.entry_id AND rl_cg1.status = 'linked' " +
        "AND e_cg1.mergedIntoId IS NULL AND COALESCE(es_cg1.inboxState, 'none') != 'deleted') " +
        "AND NOT EXISTS (SELECT 1 FROM rebroadcast_links rl_cg2 " +
        "INNER JOIN entries e_cg2 ON e_cg2.id = rl_cg2.original_entry_id " +
        "LEFT JOIN entry_state es_cg2 ON es_cg2.entryId = e_cg2.id " +
        "WHERE rl_cg2.rebroadcast_entry_id = rc.entry_id AND rl_cg2.status = 'linked' " +
        "AND e_cg2.mergedIntoId IS NULL AND COALESCE(es_cg2.inboxState, 'none') != 'deleted')" +
        ") src GROUP BY src.entryId"

private const val SIMULCAST_ONLY_HANDLED_STATE_QUERY =
    "SELECT e_p.id AS entryId, " +
        "CASE WHEN $REBROADCAST_PEER_CONSUMED_EXPR THEN 1 ELSE 0 END AS isSimulcastConsumed, " +
        "CASE WHEN $REBROADCAST_PEER_DISMISSED_EXPR THEN 1 ELSE 0 END AS isSimulcastDismissed " +
        "FROM entries e_p " +
        "LEFT JOIN entry_state es_p ON es_p.entryId = e_p.id " +
        "WHERE e_p.id IN (:entryIds) AND e_p.mergedIntoId IS NULL"

private const val REBROADCAST_CANDIDATE_QUERY =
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
        "ec.duration AS duration, " +
        "e.thumbnailUrl AS thumbnailUrl, " +
        "fe_p.thumbnailUrl AS feedThumbnailUrl, " +
        "fs_p.siteUrl AS feedSiteUrl, " +
        "fs_p.feedUrl AS feedUrl " +
        "FROM entries e " +
        "INNER JOIN collection_entries ce_f ON ce_f.entryId = e.id AND ce_f.collectionId = :feedId " +
        "LEFT JOIN entry_state es ON es.entryId = e.id " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "LEFT JOIN feed_sources fs_p ON fs_p.collectionId = :feedId " +
        "LEFT JOIN entries fe_p ON fe_p.id = :feedId " +
        "WHERE $IS_LIVE_ITEM_WHERE " +
        "AND e.kind IN ('article', 'paper', 'video', 'podcast_episode') " +
        "AND e.id != :entryId " +
        "AND NOT EXISTS (SELECT 1 FROM rebroadcast_links rl_a " +
        "WHERE rl_a.original_entry_id = :entryId AND rl_a.rebroadcast_entry_id = e.id " +
        "AND rl_a.status = 'linked') " +
        "AND NOT EXISTS (SELECT 1 FROM rebroadcast_links rl_b " +
        "WHERE rl_b.rebroadcast_entry_id = :entryId AND rl_b.original_entry_id = e.id " +
        "AND rl_b.status = 'linked') " +
        "AND (:likePattern IS NULL " +
        """OR e.title LIKE :likePattern ESCAPE '\' """ +
        """OR COALESCE(e.summary, '') LIKE :likePattern ESCAPE '\') """ +
        "ORDER BY COALESCE(e.publishedAt, e.createdAt) DESC, e.id DESC " +
        "LIMIT :limit"

@Dao
interface RebroadcastDao {
    // --- `rebroadcast_links` ---

    @Query("SELECT * FROM rebroadcast_links")
    suspend fun getAllRebroadcastLinks(): List<RebroadcastLinkEntity>

    @Query("SELECT * FROM rebroadcast_links WHERE is_local_dirty = 1")
    suspend fun getDirtyRebroadcastLinks(): List<RebroadcastLinkEntity>

    @Query(
        "SELECT * FROM rebroadcast_links " +
            "WHERE original_entry_id = :originalId AND rebroadcast_entry_id = :rebroadcastId LIMIT 1"
    )
    suspend fun getRebroadcastLink(
        originalId: String,
        rebroadcastId: String,
    ): RebroadcastLinkEntity?

    @Query(
        "SELECT * FROM rebroadcast_links " +
            "WHERE original_entry_id = :entryId OR rebroadcast_entry_id = :entryId"
    )
    suspend fun getRebroadcastLinksInvolvingEntry(entryId: String): List<RebroadcastLinkEntity>

    @Query(
        "SELECT rl.* FROM rebroadcast_links rl " +
            "INNER JOIN entries eo ON eo.id = rl.original_entry_id " +
            "LEFT JOIN entry_state eso ON eso.entryId = eo.id " +
            "INNER JOIN entries er ON er.id = rl.rebroadcast_entry_id " +
            "LEFT JOIN entry_state esr ON esr.entryId = er.id " +
            "WHERE rl.status = 'linked' " +
            "AND (rl.original_entry_id IN (:entryIds) OR rl.rebroadcast_entry_id IN (:entryIds)) " +
            "AND eo.mergedIntoId IS NULL AND COALESCE(eso.inboxState, 'none') != 'deleted' " +
            "AND er.mergedIntoId IS NULL AND COALESCE(esr.inboxState, 'none') != 'deleted' " +
            "ORDER BY rl.original_entry_id ASC, rl.rebroadcast_entry_id ASC"
    )
    suspend fun getActiveLiveRebroadcastLinksForEntries(
        entryIds: List<String>
    ): List<RebroadcastLinkEntity>

    @Query(ENTRY_REBROADCAST_PROJECTION_QUERY)
    suspend fun getEntryRebroadcastProjections(
        entryIds: List<String>
    ): List<EntryRebroadcastProjectionRow>

    @Query(SIMULCAST_ONLY_HANDLED_STATE_QUERY)
    suspend fun getSimulcastOnlyHandledStatesByIds(
        entryIds: List<String>
    ): List<SimulcastOnlyHandledStateRow>

    @Query(REBROADCAST_CANDIDATE_QUERY)
    suspend fun searchRebroadcastCandidates(
        entryId: String,
        feedId: String,
        likePattern: String?,
        limit: Int,
    ): List<LinkCandidateRow>

    @Query(
        "SELECT ce1.collectionId FROM collection_entries ce1 " +
            "INNER JOIN collection_entries ce2 ON ce2.collectionId = ce1.collectionId " +
            "INNER JOIN feed_sources fs ON fs.collectionId = ce1.collectionId " +
            "WHERE ce1.entryId = :firstId AND ce2.entryId = :secondId LIMIT 1"
    )
    suspend fun findSharedFeedId(firstId: String, secondId: String): String?

    @Query(
        "SELECT e.id FROM rebroadcast_links rl " +
            "INNER JOIN entries e ON e.id = rl.original_entry_id " +
            "LEFT JOIN entry_state es ON es.entryId = e.id " +
            "WHERE rl.rebroadcast_entry_id = :entryId AND rl.status = 'linked' " +
            "AND e.mergedIntoId IS NULL AND COALESCE(es.inboxState, 'none') != 'deleted' " +
            "UNION " +
            "SELECT e.id FROM rebroadcast_links rl " +
            "INNER JOIN entries e ON e.id = rl.rebroadcast_entry_id " +
            "LEFT JOIN entry_state es ON es.entryId = e.id " +
            "WHERE rl.original_entry_id = :entryId AND rl.status = 'linked' " +
            "AND rl.has_updates = 0 " +
            "AND e.mergedIntoId IS NULL AND COALESCE(es.inboxState, 'none') != 'deleted'"
    )
    suspend fun getDirectSatisfiedRebroadcastIds(entryId: String): List<String>

    @Query(
        "SELECT e.id FROM rebroadcast_links rl " +
            "INNER JOIN entries e ON e.id = rl.rebroadcast_entry_id " +
            "LEFT JOIN entry_state es ON es.entryId = e.id " +
            "WHERE rl.original_entry_id = :entryId AND rl.status = 'linked' " +
            "AND e.mergedIntoId IS NULL AND COALESCE(es.inboxState, 'none') != 'deleted' " +
            "UNION " +
            "SELECT e.id FROM rebroadcast_links rl " +
            "INNER JOIN entries e ON e.id = rl.original_entry_id " +
            "LEFT JOIN entry_state es ON es.entryId = e.id " +
            "WHERE rl.rebroadcast_entry_id = :entryId AND rl.status = 'linked' " +
            "AND rl.has_updates = 0 " +
            "AND e.mergedIntoId IS NULL AND COALESCE(es.inboxState, 'none') != 'deleted'"
    )
    suspend fun getDirectSatisfyingRebroadcastIds(entryId: String): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRebroadcastLink(link: RebroadcastLinkEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRebroadcastLinks(links: List<RebroadcastLinkEntity>)

    @Query(
        "DELETE FROM rebroadcast_links " +
            "WHERE original_entry_id = :entryId OR rebroadcast_entry_id = :entryId"
    )
    suspend fun deleteRebroadcastLinksInvolvingEntry(entryId: String)

    @Query(
        "UPDATE rebroadcast_links SET is_local_dirty = 0 " +
            "WHERE is_local_dirty = 1 " +
            "AND (original_entry_id || char(31) || rebroadcast_entry_id || char(31) || hlc) " +
            "IN (:compositeKeys)"
    )
    suspend fun markRebroadcastLinksCleanByCompositeKeys(compositeKeys: List<String>)

    @Query(
        "UPDATE rebroadcast_links SET is_local_dirty = 1 " +
            "WHERE is_local_dirty = 0 " +
            "AND (original_entry_id || char(31) || rebroadcast_entry_id) IN (:pairKeys)"
    )
    suspend fun markRebroadcastLinksDirtyByPairKeys(pairKeys: List<String>)

    @Query(
        "UPDATE rebroadcast_links SET is_local_dirty = 1 " +
            "WHERE is_local_dirty = 0 " +
            "AND (original_entry_id IN (:entryIds) OR rebroadcast_entry_id IN (:entryIds))"
    )
    suspend fun markRebroadcastLinksDirtyForEntries(entryIds: List<String>)

    // --- `rebroadcast_cues` ---

    @Query("SELECT * FROM rebroadcast_cues")
    suspend fun getAllRebroadcastCues(): List<RebroadcastCueEntity>

    @Query("SELECT * FROM rebroadcast_cues WHERE is_local_dirty = 1")
    suspend fun getDirtyRebroadcastCues(): List<RebroadcastCueEntity>

    @Query("SELECT * FROM rebroadcast_cues WHERE entry_id = :entryId LIMIT 1")
    suspend fun getRebroadcastCue(entryId: String): RebroadcastCueEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRebroadcastCue(cue: RebroadcastCueEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRebroadcastCues(cues: List<RebroadcastCueEntity>)

    @Query("DELETE FROM rebroadcast_cues WHERE entry_id = :entryId")
    suspend fun deleteRebroadcastCue(entryId: String)

    @Query(
        "UPDATE rebroadcast_cues SET is_local_dirty = 0 " +
            "WHERE is_local_dirty = 1 " +
            "AND (entry_id || char(31) || hlc) IN (:compositeKeys)"
    )
    suspend fun markRebroadcastCuesCleanByCompositeKeys(compositeKeys: List<String>)

    @Query(
        "UPDATE rebroadcast_cues SET is_local_dirty = 1 " +
            "WHERE is_local_dirty = 0 AND entry_id IN (:entryIds)"
    )
    suspend fun markRebroadcastCuesDirtyByEntryIds(entryIds: List<String>)
}
